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
                                                      jboolean kvCacheQ8,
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
    p.kv_cache_q8     = (kvCacheQ8 == JNI_TRUE);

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
Java_ai_shosta_app_engine_LlamaEngine_nativeClearContext(JNIEnv *env, jobject, jlong handle, jstring jreason) {
    std::string reason = "user_clear";
    if (jreason) {
        const char *r = env->GetStringUTFChars(jreason, nullptr);
        const jsize rlen = env->GetStringUTFLength(jreason);
        if (r) {
            reason = shosta::utf8::mutf8_to_utf8(r, (size_t)rlen);
            env->ReleaseStringUTFChars(jreason, r);
        }
    }
    if (eng(handle)) eng(handle)->clear_context(reason.c_str());
}

JNIEXPORT jint JNICALL
Java_ai_shosta_app_engine_LlamaEngine_nativeContextSize(JNIEnv *, jobject, jlong handle) {
    return eng(handle) ? (jint)eng(handle)->context_size() : 0;
}

JNIEXPORT jint JNICALL
Java_ai_shosta_app_engine_LlamaEngine_nativeCountTokens(JNIEnv *env, jobject, jlong handle, jstring jtext) {
    if (!eng(handle) || !jtext) return 0;
    const char *raw = env->GetStringUTFChars(jtext, nullptr);
    const jsize tlen = env->GetStringUTFLength(jtext);
    if (!raw) return 0;
    // Same MUTF-8 -> UTF-8 conversion as the history path: the tokenizer
    // counts the same bytes the prefill will process.
    const std::string utf8 = shosta::utf8::mutf8_to_utf8(raw, (size_t)tlen);
    env->ReleaseStringUTFChars(jtext, raw);
    return (jint)eng(handle)->count_tokens(utf8);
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
    // 15 doubles: [0] tokens [1] seconds [2] tok/s [3] first_token_ms
    //              [4] prompt_tokens [5] kv_positions
    //              [6] new_tokens [7] reused_tokens [8] prefill_ms
    //              [9] prefill_tps [10] full_reprefill(0/1) [11] context_exhausted(0/1)
    //              [12] template_ms [13] tokenize_ms [14] kv_epoch
    // first_token_ms (plan-004): measured from do_start_turn() ENTRY, i.e.
    // includes chat-template render + tokenization + prefill - the native
    // half of send->first-token. Kotlin adds its own dispatch overhead.
    jdoubleArray out = env->NewDoubleArray(15);
    if (!out) return nullptr;
    jdouble values[15] = {0, 0, 0, -1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0};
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
        values[12] = (double)s.template_ms;
        values[13] = (double)s.tokenize_ms;
        values[14] = (double)s.kv_epoch;
    }
    env->SetDoubleArrayRegion(out, 0, 15, values);
    return out;
}

JNIEXPORT jstring JNICALL
Java_ai_shosta_app_engine_LlamaEngine_nativeResetLog(JNIEnv *env, jobject, jlong handle) {
    // Directive diagnostics: which KV resets have fired since model load, with
    // reasons - answers "KV resets: 2" without logcat/adb.
    std::string out;
    if (eng(handle)) {
        const shosta::GenerationStats s = eng(handle)->stats();
        out = s.reset_log.empty() ? std::string("(no KV resets since model load)") : s.reset_log;
        if (!s.last_reset_reason.empty()) {
            out += "last: " + s.last_reset_reason + "\n";
        }
    } else {
        out = "(model not loaded)";
    }
    return new_jstring_utf8(env, out);
}

JNIEXPORT jdouble JNICALL
Java_ai_shosta_app_engine_LlamaEngine_nativeLoadSeconds(JNIEnv *, jobject, jlong handle) {
    return eng(handle) ? eng(handle)->load_seconds() : 0.0;
}

} // extern "C"
// ===========================================================================
// Emergency native crash capture (Master Optimization 002 diagnostic).
//
// Installs async-signal-safe handlers (SIGSEGV/SIGBUS/SIGILL/SIGFPE/SIGABRT)
// that record the signal, the fault address, the faulting PC and its LR, and
// the library the PC belongs to (from /proc/self/maps) into a file in the
// app's filesDir - so a crash on a device with no adb/logcat leaves an
// on-device, selectable report (shown at the next launch by the diagnostic
// build). Nothing here changes engine behaviour; the process still dies.
// ===========================================================================
#include <fcntl.h>
#include <signal.h>
#include <stdint.h>
#include <string.h>
#include <sys/ucontext.h>
#include <unistd.h>

namespace {

// Set by Java (filesDir path) before the first engine call; read inside the handler.
char g_crash_path[512] = {0};

void raw_append(char *buf, size_t cap, size_t *n, const char *s) {
    while (s && *s && *n < cap - 1) buf[(*n)++] = *s++;
    buf[*n] = '\0';
}

void raw_append_hex(char *buf, size_t cap, size_t *n, uintptr_t v) {
    int digits = 1;
    uintptr_t t = v;
    while (t >>= 4) digits++;
    if (*n + 2 + (size_t)digits >= cap) return;
    buf[(*n)++] = '0';
    buf[(*n)++] = 'x';
    for (int i = digits - 1; i >= 0; i--) {
        int nib = (int)((v >> (i * 4)) & 0xf);
        buf[(*n)++] = (char)(nib < 10 ? '0' + nib : 'a' + nib - 10);
    }
    buf[*n] = '\0';
}

void raw_append_dec(char *buf, size_t cap, size_t *n, int v) {
    char tmp[16];
    int i = 0;
    bool neg = v < 0;
    unsigned uv = neg ? (unsigned)(-v) : (unsigned)v;
    if (uv == 0) tmp[i++] = '0';
    while (uv) { tmp[i++] = (char)('0' + uv % 10); uv /= 10; }
    if (neg) tmp[i++] = '-';
    while (i > 0 && *n < cap - 1) buf[(*n)++] = tmp[--i];
    buf[*n] = '\0';
}

bool parse_hex(const char **pp, uintptr_t *out) {
    uintptr_t v = 0;
    bool any = false;
    while (**pp) {
        char c = **pp;
        int d = -1;
        if (c >= '0' && c <= '9') d = c - '0';
        else if (c >= 'a' && c <= 'f') d = (int)(c - 'a') + 10;
        else if (c >= 'A' && c <= 'F') d = (int)(c - 'A') + 10;
        if (d < 0) break;
        v = (v << 4) | (uintptr_t)d;
        any = true;
        (*pp)++;
    }
    *out = v;
    return any;
}

const char *signal_name(int sig) {
    switch (sig) {
        case SIGSEGV: return "SIGSEGV";
        case SIGBUS:  return "SIGBUS";
        case SIGILL:  return "SIGILL";
        case SIGFPE:  return "SIGFPE";
        case SIGABRT: return "SIGABRT";
        default:      return "SIG?";
    }
}

void crash_handler(int sig, siginfo_t *info, void *uc_v) {
    char buf[8192];
    size_t n = 0;
    buf[0] = '\0';
    const size_t cap = sizeof(buf);

    raw_append(buf, cap, &n, "Shosta AI NATIVE crash (diagnostic build)\nsignal: ");
    raw_append_dec(buf, cap, &n, sig);
    raw_append(buf, cap, &n, " (");
    raw_append(buf, cap, &n, signal_name(sig));
    raw_append(buf, cap, &n, ")\nfault address: ");
    raw_append_hex(buf, cap, &n, (uintptr_t)info->si_addr);

    ucontext_t *uc = (ucontext_t *)uc_v;
    uintptr_t pc = 0, lr = 0;
#if defined(__aarch64__)
    if (uc) {
        pc = (uintptr_t)uc->uc_mcontext.pc;
        lr = (uintptr_t)uc->uc_mcontext.regs[30];
    }
#else
    if (uc) {
        pc = (uintptr_t)uc->uc_mcontext.arm_pc;
        lr = (uintptr_t)uc->uc_mcontext.arm_lr;
    }
#endif
    raw_append(buf, cap, &n, "\npc: ");
    raw_append_hex(buf, cap, &n, pc);
    raw_append(buf, cap, &n, "\nlr: ");
    raw_append_hex(buf, cap, &n, lr);

    // Identify which loaded library contains the faulting PC.
    if (pc) {
        int mfd = open("/proc/self/maps", O_RDONLY);
        if (mfd >= 0) {
            static char maps[64 * 1024];
            ssize_t r = read(mfd, maps, sizeof(maps) - 1);
            close(mfd);
            if (r > 0) {
                maps[r] = '\0';
                for (const char *line = maps; *line; ) {
                    const char *nl = strchr(line, '\n');
                    size_t len = nl ? (size_t)(nl - line) : strlen(line);
                    char linebuf[512];
                    size_t l = len < sizeof(linebuf) - 1 ? len : sizeof(linebuf) - 1;
                    memcpy(linebuf, line, l);
                    linebuf[l] = '\0';
                    const char *p = linebuf;
                    uintptr_t start = 0, end = 0, off = 0;
                    if (parse_hex(&p, &start) && *p == '-') {
                        ++p;
                        if (parse_hex(&p, &end) && pc >= start && pc < end) {
                            while (*p == ' ') ++p;
                            int perms = 0;
                            while (*p && *p != ' ' && perms < 4) { ++p; ++perms; }
                            while (*p == ' ') ++p;
                            parse_hex(&p, &off);
                            raw_append(buf, cap, &n, "\ncrash pc in: ");
                            raw_append(buf, cap, &n, linebuf);
                            raw_append(buf, cap, &n, "\npc file offset: ");
                            raw_append_hex(buf, cap, &n, pc - start + off);
                            break;
                        }
                    }
                    line = nl ? nl + 1 : line + len;
                }
            }
        }
    }
    raw_append(buf, cap, &n, "\n");

    if (g_crash_path[0]) {
        int fd = open(g_crash_path, O_CREAT | O_WRONLY | O_TRUNC, 0644);
        if (fd >= 0) {
            size_t off = 0;
            while (off < n) {
                ssize_t w = write(fd, buf + off, n - off);
                if (w <= 0) break;
                off += (size_t)w;
            }
            close(fd);
        }
    }
    // Also mirror to stderr (visible in logcat when someone can grab it).
    size_t off = 0;
    while (off < n) {
        ssize_t w = write(STDERR_FILENO, buf + off, n - off);
        if (w <= 0) break;
        off += (size_t)w;
    }
    _exit(128 + sig);
}

void install_crash_handlers() {
    static char altstack[64 * 1024];
    stack_t ss;
    ss.ss_sp = altstack;
    ss.ss_size = sizeof(altstack);
    ss.ss_flags = 0;
    sigaltstack(&ss, nullptr);

    struct sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sigemptyset(&sa.sa_mask);
    sa.sa_sigaction = crash_handler;
    sa.sa_flags = SA_SIGINFO | SA_ONSTACK | SA_RESETHAND;
    int sigs[] = {SIGSEGV, SIGBUS, SIGILL, SIGFPE, SIGABRT};
    for (int i = 0; i < 5; i++) {
        sigaction(sigs[i], &sa, nullptr);
    }
}

} // namespace

extern "C" {

JNIEXPORT void JNICALL
Java_ai_shosta_app_engine_LlamaEngine_nativeInitCrashCapture(JNIEnv *env, jobject, jstring jpath) {
    if (jpath) {
        const char *p = env->GetStringUTFChars(jpath, nullptr);
        if (p) {
            strncpy(g_crash_path, p, sizeof(g_crash_path) - 1);
            g_crash_path[sizeof(g_crash_path) - 1] = '\0';
            env->ReleaseStringUTFChars(jpath, p);
        }
    }
    install_crash_handlers();
}

} // extern "C"
