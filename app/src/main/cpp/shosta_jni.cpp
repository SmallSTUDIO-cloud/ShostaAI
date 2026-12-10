// SPDX-License-Identifier: Apache-2.0
//
// Shosta AI - JNI bridge between the Kotlin layer (ai.shosta.app.engine.LlamaEngine)
// and the native inference engine (shosta_engine.cpp).
//
// Threading contract (enforced by the Kotlin layer):
//   * nativeLoadModel / nativeStartTurn / nativeGenerateNext / nativeUnload run
//     on a single Kotlin worker thread - the engine itself is not thread-safe.
//   * nativeAbort may be called from the UI thread at any time (atomic flag +
//     ggml abort callback interrupt an in-flight llama_process()).
//
#include <jni.h>
#include <android/log.h>

#include "shosta_engine.h"
#include "utf8_stream.h" // MUTF-8/UTF-8 conversions + UTF-16 string building (P4 audit)

#include <cstdio>
#include <functional>
#include <memory>
#include <new>
#include <string>
#include <vector>

#define SHOSTA_LOGI(...) __android_log_print(ANDROID_LOG_INFO,  "ShostaJNI", __VA_ARGS__)
#define SHOSTA_LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "ShostaJNI", __VA_ARGS__)

namespace {

JavaVM *g_jvm = nullptr;
jclass g_exc_class = nullptr; // global ref: ai/shosta/app/engine/ShostaEngineException

// ---------------------------------------------------------------------------
// P4 JNI-audit string helpers.
//
// NewStringUTF() takes MODIFIED UTF-8, but llama.cpp speaks standard UTF-8.
// Any 4-byte character (emoji, many CJK extensions, math alphanumeric
// symbols) is invalid MUTF-8 and corrupts or crashes through NewStringUTF.
// All native -> Java strings therefore go through UTF-16 + NewString().
// All Java -> native strings (GetStringUTFChars) are converted MUTF-8 ->
// UTF-8 before they reach the tokenizer. ThrowNew() also takes MUTF-8, so
// error messages are converted too.
// ---------------------------------------------------------------------------
jstring new_jstring_utf16(JNIEnv *env, const std::u16string &s) {
    return env->NewString(reinterpret_cast<const jchar *>(s.data()), (jsize)s.size());
}

jstring new_jstring_utf8(JNIEnv *env, const std::string &s) {
    return new_jstring_utf16(env, shosta::utf8::to_utf16(s.data(), s.size()));
}

void throw_engine(JNIEnv *env, const std::string &msg) {
    SHOSTA_LOGE("%s", msg.c_str());
    // ThrowNew() takes MUTF-8; convert so non-ASCII detail in error messages
    // (e.g. quoted model text) can never corrupt the exception path.
    const std::string mutf8 = shosta::utf8::utf8_to_mutf8(msg);
    if (g_exc_class) {
        env->ThrowNew(g_exc_class, mutf8.c_str());
        return;
    }
    if (env->ExceptionCheck()) env->ExceptionClear();
    jclass cls = env->FindClass("java/lang/IllegalStateException");
    if (cls) env->ThrowNew(cls, mutf8.c_str());
}

shosta::Engine *eng(jlong handle) {
    return reinterpret_cast<shosta::Engine *>(handle);
}

// Listener trampoline: progress callbacks arrive on the thread that called
// nativeLoadModel (already attached to the JVM); attach defensively anyway.
struct ListenerData {
    JavaVM *vm = nullptr;
    jobject listener = nullptr; // global ref
    jmethodID mid = nullptr;    // onProgress(F)V
};

void progress_trampoline(float value, void *ud) {
    auto *d = static_cast<ListenerData *>(ud);
    if (!d || !d->listener || !d->mid) return;
    JNIEnv *env = nullptr;
    bool attached = false;
    if (d->vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) != JNI_OK) {
        // NOTE: the real NDK jni.h C++ JavaVM::AttachCurrentThread takes
        // JNIEnv** (while GetEnv takes void**) - no cast here on purpose.
        if (d->vm->AttachCurrentThread(&env, nullptr) != JNI_OK) return;
        attached = true;
    }
    if (env) {
        env->CallVoidMethod(d->listener, d->mid, static_cast<jfloat>(value));
        if (env->ExceptionCheck()) env->ExceptionClear();
    }
    if (attached) d->vm->DetachCurrentThread();
}

std::vector<shosta::Message> read_history(JNIEnv *env, jobjectArray roles, jobjectArray contents) {
    const jsize n = env->GetArrayLength(roles);
    if (n != env->GetArrayLength(contents)) {
        throw_engine(env, "roles/contents arrays differ in length");
        return {};
    }
    std::vector<shosta::Message> history;
    history.reserve(static_cast<size_t>(n));
    for (jsize i = 0; i < n; i++) {
        // C-style casts on purpose: with the real jni.h these are distinct
        // opaque pointer types.
        jstring jr = (jstring)env->GetObjectArrayElement(roles, i);
        jstring jc = (jstring)env->GetObjectArrayElement(contents, i);
        if (!jr || !jc) {
            if (jr) env->DeleteLocalRef(jr);
            if (jc) env->DeleteLocalRef(jc);
            throw_engine(env, "null role/content in conversation history");
            return {};
        }
        const char *cr = env->GetStringUTFChars(jr, nullptr);
        const jsize rlen = env->GetStringUTFLength(jr);
        const char *cc = env->GetStringUTFChars(jc, nullptr);
        const jsize clen = env->GetStringUTFLength(jc);
        // P4 JNI-audit fix: GetStringUTFChars returns MODIFIED UTF-8 (user-typed
        // emoji arrive as surrogate-pair encodings, which are invalid UTF-8).
        // Convert to standard UTF-8 before the tokenizer sees it, using the
        // exact JNI length (MUTF-8 may contain no raw NULs, but length-exact
        // is always correct).
        history.push_back(shosta::Message{
            cr ? shosta::utf8::mutf8_to_utf8(cr, (size_t)rlen) : std::string(),
            cc ? shosta::utf8::mutf8_to_utf8(cc, (size_t)clen) : std::string()});
        env->ReleaseStringUTFChars(jr, cr);
        env->ReleaseStringUTFChars(jc, cc);
        env->DeleteLocalRef(jr);
        env->DeleteLocalRef(jc);
    }
    return history;
}

} // namespace

extern "C" {

JNIEXPORT jint JNI_OnLoad(JavaVM *vm, void *) {
    g_jvm = vm;
    JNIEnv *env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) != JNI_OK) {
        return JNI_ERR;
    }
    jclass cls = env->FindClass("ai/shosta/app/engine/ShostaEngineException");
    if (cls) {
        g_exc_class = static_cast<jclass>(env->NewGlobalRef(cls));
        env->DeleteLocalRef(cls);
    }
    return JNI_VERSION_1_6;
}

JNIEXPORT jlong JNICALL
Java_ai_shosta_app_engine_LlamaEngine_nativeCreate(JNIEnv *, jobject) {
    auto *e = new (std::nothrow) shosta::Engine();
    if (!e) return 0;
    return reinterpret_cast<jlong>(e);
}

JNIEXPORT void JNICALL
Java_ai_shosta_app_engine_LlamaEngine_nativeDestroy(JNIEnv *, jobject, jlong handle) {
    delete eng(handle);
}

JNIEXPORT jboolean JNICALL
Java_ai_shosta_app_engine_LlamaEngine_nativeIsModelLoaded(JNIEnv *, jobject, jlong handle) {
    return (eng(handle) && eng(handle)->is_model_loaded()) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_ai_shosta_app_engine_LlamaEngine_nativeLoadModel(JNIEnv *env, jobject,
                                                      jlong handle, jint fd,
                                                      jint nCtx, jint nThreads, jint nBatch,
                                                      jfloat temp, jint topK, jfloat topP,
                                                      jboolean thinking, jint maxNewTokens,
                                                      jobject listener) {
    shosta::EngineParams p;
    p.n_ctx           = nCtx;
    p.n_threads       = nThreads;
    p.n_batch         = nBatch;
    p.temp            = temp;
    p.top_k           = topK;
    p.top_p           = topP;
    p.enable_thinking = (thinking == JNI_TRUE);
    // maxNewTokens <= 0 -> unlimited (native side honors the same contract);
    // the engine then stops only on EOS / user abort / context exhaustion.
    p.max_new_tokens  = maxNewTokens;

    ListenerData ld;
    ld.vm = g_jvm;
    if (listener) {
        jclass lcls = env->GetObjectClass(listener);
        ld.mid = env->GetMethodID(lcls, "onProgress", "(F)V");
        env->DeleteLocalRef(lcls);
        if (!ld.mid) {
            throw_engine(env, "load listener is missing onProgress(F)V");
            return;
        }
        ld.listener = env->NewGlobalRef(listener);
    }

    std::function<void(float)> cb;
    if (ld.listener) {
        cb = [&ld](float v) { progress_trampoline(v, &ld); };
    }

    std::string err;
    const bool ok = eng(handle)->load_model(static_cast<int>(fd), p, cb, &err);

    if (ld.listener) {
        env->DeleteGlobalRef(ld.listener);
        ld.listener = nullptr;
    }

    if (!ok) throw_engine(env, err.empty() ? "model load failed" : err);
}

JNIEXPORT jint JNICALL
Java_ai_shosta_app_engine_LlamaEngine_nativeStartTurn(JNIEnv *env, jobject,
                                                      jlong handle,
                                                      jobjectArray roles,
                                                      jobjectArray contents) {
    std::vector<shosta::Message> history = read_history(env, roles, contents);
    if (env->ExceptionCheck()) return -1;

    std::string err;
    const shosta::TurnResult r = eng(handle)->start_turn(history, &err);
    if (r == shosta::TurnResult::ERROR) {
        throw_engine(env, err.empty() ? "start_turn failed" : err);
        return -1;
    }
    return (r == shosta::TurnResult::OK_TRIMMED) ? 1 : 0;
}

JNIEXPORT jstring JNICALL
Java_ai_shosta_app_engine_LlamaEngine_nativeGenerateNext(JNIEnv *env, jobject,
                                                         jlong handle,
                                                         jbooleanArray done_out,
                                                         jbooleanArray aborted_out) {
    bool done = false, aborted = false;
    std::string err;
    std::u16string piece = eng(handle)->generate_next(&done, &aborted, &err);

    const jboolean d = done ? JNI_TRUE : JNI_FALSE;
    const jboolean a = aborted ? JNI_TRUE : JNI_FALSE;
    if (done_out && env->GetArrayLength(done_out) > 0) {
        env->SetBooleanArrayRegion(done_out, 0, 1, &d);
    }
    if (aborted_out && env->GetArrayLength(aborted_out) > 0) {
        env->SetBooleanArrayRegion(aborted_out, 0, 1, &a);
    }

    if (!err.empty()) {
        throw_engine(env, err);
        return nullptr;
    }
    // P4 audit fix: UTF-16 + NewString (NOT NewStringUTF on raw UTF-8 bytes,
    // which corrupts/crashes on any 4-byte character such as emoji).
    return new_jstring_utf16(env, piece);
}

JNIEXPORT jstring JNICALL
Java_ai_shosta_app_engine_LlamaEngine_nativeGenerateBatch(JNIEnv *env, jobject,
                                                          jlong handle,
                                                          jbooleanArray done_out,
                                                          jbooleanArray aborted_out,
                                                          jint max_tokens,
                                                          jlong max_ms) {
    bool done = false, aborted = false;
    std::string err;
    std::u16string text = eng(handle)->generate_batch(&done, &aborted, &err,
                                                      (int)max_tokens, (long long)max_ms);

    const jboolean d = done ? JNI_TRUE : JNI_FALSE;
    const jboolean a = aborted ? JNI_TRUE : JNI_FALSE;
    if (done_out && env->GetArrayLength(done_out) > 0) {
        env->SetBooleanArrayRegion(done_out, 0, 1, &d);
    }
    if (aborted_out && env->GetArrayLength(aborted_out) > 0) {
        env->SetBooleanArrayRegion(aborted_out, 0, 1, &a);
    }

    if (!err.empty()) {
        throw_engine(env, err);
        return nullptr;
    }
    return new_jstring_utf16(env, text);
}

JNIEXPORT void JNICALL
Java_ai_shosta_app_engine_LlamaEngine_nativeAbort(JNIEnv *, jobject, jlong handle) {
    if (eng(handle)) eng(handle)->request_abort();
}

JNIEXPORT jboolean JNICALL
Java_ai_shosta_app_engine_LlamaEngine_nativeSetThreads(JNIEnv *, jobject, jlong handle,
                                                       jint nThreads, jint nThreadsBatch) {
    return (eng(handle) && eng(handle)->set_threads(nThreads, nThreadsBatch)) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_ai_shosta_app_engine_LlamaEngine_nativeClearContext(JNIEnv *, jobject, jlong handle) {
    if (eng(handle)) eng(handle)->clear_context();
}

JNIEXPORT void JNICALL
Java_ai_shosta_app_engine_LlamaEngine_nativeUnload(JNIEnv *, jobject, jlong handle) {
    if (eng(handle)) eng(handle)->unload();
}

JNIEXPORT jstring JNICALL
Java_ai_shosta_app_engine_LlamaEngine_nativeMemoryInfo(JNIEnv *env, jobject, jlong handle) {
    if (!eng(handle)) return new_jstring_utf16(env, std::u16string());
    const shosta::MemoryInfo mi = eng(handle)->memory_info();
    char buf[384];
    snprintf(buf, sizeof(buf),
             "rss_kb=%lld\npeak_kb=%lld\nvm_size_kb=%lld\nmodel_file_bytes=%lld\n"
             "rss_anon_kb=%lld\nrss_file_kb=%lld\nrss_shmem_kb=%lld",
             (long long)mi.rss_kb, (long long)mi.peak_kb,
             (long long)mi.vm_size_kb, (long long)mi.model_file_bytes,
             (long long)mi.rss_anon_kb, (long long)mi.rss_file_kb,
             (long long)mi.shared_clean_kb);
    // ASCII-only content, but route through the safe helper for consistency.
    return new_jstring_utf8(env, buf);
}

JNIEXPORT jstring JNICALL
Java_ai_shosta_app_engine_LlamaEngine_nativeSystemInfo(JNIEnv *env, jobject) {
    shosta::Engine tmp; // system_info() works without a loaded model
    // system_info() reads /proc/cpuinfo; keep the UTF-8-safe path regardless.
    return new_jstring_utf8(env, tmp.system_info());
}

JNIEXPORT jdoubleArray JNICALL
Java_ai_shosta_app_engine_LlamaEngine_nativeStats(JNIEnv *env, jobject, jlong handle) {
    // 12 doubles: [0] tokens [1] seconds [2] tok/s [3] first_token_ms
    //             [4] prompt_tokens [5] kv_positions
    //             [6] new_tokens [7] reused_tokens [8] prefill_ms
    //             [9] prefill_tps [10] full_reprefill(0/1) [11] context_exhausted(0/1)
    jdoubleArray out = env->NewDoubleArray(12);
    if (!out) return nullptr;
    jdouble values[12] = {0, 0, 0, -1, 0, 0, 0, 0, 0, 0, 0, 0};
    if (eng(handle)) {
        const shosta::GenerationStats s = eng(handle)->stats();
        values[0]  = s.tokens_generated;
        values[1]  = s.seconds;
        values[2]  = s.tokens_per_second;
        values[3]  = (double)s.first_token_ms;
        values[4]  = (double)s.prompt_tokens;
        values[5]  = (double)s.kv_positions;
        values[6]  = (double)s.new_tokens;
        values[7]  = (double)s.reused_tokens;
        values[8]  = (double)s.prefill_ms;
        values[9]  = (double)s.prefill_tps;
        values[10] = s.full_reprefill ? 1.0 : 0.0;
        values[11] = s.context_exhausted ? 1.0 : 0.0;
    }
    env->SetDoubleArrayRegion(out, 0, 12, values);
    return out;
}

JNIEXPORT jdouble JNICALL
Java_ai_shosta_app_engine_LlamaEngine_nativeLoadSeconds(JNIEnv *, jobject, jlong handle) {
    return eng(handle) ? eng(handle)->load_seconds() : 0.0;
}

} // extern "C"