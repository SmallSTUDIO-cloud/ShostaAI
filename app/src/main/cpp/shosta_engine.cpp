// SPDX-License-Identifier: Apache-2.0
//
// Shosta AI - native inference engine implementation (see shosta_engine.h).
//
// Targets llama.cpp pinned at third_party/llama.cpp (see .gitmodules).
// Verified API surface: revision d4adfb478e8f217a971686ed37a8cedd7c9cc7dd
//   - llama_model_load_from_file_ptr(FILE*)   (fd/mmap-based loading)
//   - llama_process(LLAMA_PROCESS_TYPE_DECODE, llama_batch_ext*)
//   - common_chat_templates_* (jinja chat templates from llama-common)
//
#include "shosta_engine.h"

#include "llama.h"
#include "chat.h" // common/chat.h - jinja chat-template engine (llama-common)

#include <cerrno>
#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <mutex>
#include <thread>

#include <unistd.h>
#include <sys/stat.h>
#include <fcntl.h> // posix_fadvise (page-cache prefetch for the mmapped model)

#include <cstdarg>

#ifdef __ANDROID__
#include <android/log.h>
#define SHOSTA_LOGI(...) __android_log_print(ANDROID_LOG_INFO, "ShostaEngine", __VA_ARGS__)
#define SHOSTA_LOGW(...) __android_log_print(ANDROID_LOG_WARN, "ShostaEngine", __VA_ARGS__)
#else
static inline void shosta_log_nonandroid(int prio, const char *fmt, ...) {
    (void)prio;
    va_list ap;
    va_start(ap, fmt);
    vfprintf(stderr, fmt, ap);
    va_end(ap);
    fputc('\n', stderr);
}
#define SHOSTA_LOGI(...) shosta_log_nonandroid(0, __VA_ARGS__)
#define SHOSTA_LOGW(...) shosta_log_nonandroid(1, __VA_ARGS__)
#endif

namespace shosta {
namespace {

// ---------------------------------------------------------------------------
// Logging + llama.cpp internal-log capture
// ---------------------------------------------------------------------------
std::mutex g_log_mutex;
std::string g_log_tail;

void append_log_tail(const std::string &s) {
    std::lock_guard<std::mutex> lk(g_log_mutex);
    g_log_tail += s;
    if (g_log_tail.size() > 8192) {
        g_log_tail.erase(0, g_log_tail.size() - 8192);
    }
}

std::string take_log_tail() {
    std::lock_guard<std::mutex> lk(g_log_mutex);
    std::string s = g_log_tail;
    g_log_tail.clear();
    return s;
}

void llama_log_cb(enum ggml_log_level level, const char *text, void *) {
    const char *t = text ? text : "";
    append_log_tail(t);
#ifdef __ANDROID__
    __android_log_print(
        (level == GGML_LOG_LEVEL_ERROR || level == GGML_LOG_LEVEL_WARN) ? ANDROID_LOG_WARN : ANDROID_LOG_INFO,
        "llama.cpp", "%s", t);
#else
    fprintf(stderr, "%s", t);
#endif
}

int64_t now_us() {
    return std::chrono::duration_cast<std::chrono::microseconds>(
               std::chrono::steady_clock::now().time_since_epoch())
        .count();
}

size_t common_prefix_len(const std::vector<int32_t> &a, const std::vector<int32_t> &b) {
    size_t n = std::min(a.size(), b.size());
    size_t i = 0;
    while (i < n && a[i] == b[i]) i++;
    return i;
}

std::string token_to_piece_str(const llama_vocab *vocab, int32_t token) {
    std::vector<char> buf(128);
    for (int attempt = 0; attempt < 5; attempt++) {
        int32_t n = llama_token_to_piece(vocab, token, buf.data(), (int32_t)buf.size(), 0, true);
        if (n >= 0) return std::string(buf.data(), (size_t)n);
        // Convention: negative return value = -(bytes needed).
        size_t needed = (size_t)(-n);
        if (needed <= buf.size()) return ""; // not a sizing issue -> give up
        buf.resize(std::max(needed * 2, buf.size() * 2));
    }
    return "";
}

} // namespace

// ---------------------------------------------------------------------------
// Engine
// ---------------------------------------------------------------------------

Engine::Engine() = default;
Engine::~Engine() { unload(); }

bool Engine::abort_thunk(void *data) {
    return static_cast<Engine *>(data)->abort_flag_.load(std::memory_order_relaxed);
}

bool Engine::progress_thunk(float progress, void *user_data) {
    auto *self = static_cast<Engine *>(user_data);
    if (self->progress_) self->progress_(progress);
    return true; // keep loading
}

bool Engine::load_model(int model_fd, const EngineParams &params,
                        const std::function<void(float)> &progress,
                        std::string *err) {
    auto fail = [&](const std::string &msg) {
        if (err) *err = msg;
        return false;
    };

    if (model_) return fail("model already loaded");
    if (model_fd < 0) return fail("invalid model file descriptor");

    params_ = params;
    if (params_.n_threads_batch <= 0) {
        // 0.2.0: prefill (compute-heavy prompt processing) uses every core the
        // OS reports, capped at 8; decode stays at the user's n_threads setting
        // (memory-bandwidth bound - extra threads there add overhead, not speed).
        unsigned hc = std::thread::hardware_concurrency();
        int p = static_cast<int>(hc == 0 ? 1 : hc);
        if (p > 8) p = 8;
        params_.n_threads_batch = p;
    }
    progress_ = progress;
    abort_flag_.store(false);
    kv_dirty_ = false;

    static std::once_flag backend_once;
    std::call_once(backend_once, [] { llama_backend_init(); });
    llama_log_set(&llama_log_cb, nullptr);

    const int64_t t0 = now_us();

    // The engine takes its own reference to the descriptor. The caller
    // (Kotlin/SAF) may close its ParcelFileDescriptor right after this call;
    // the dup keeps the underlying file alive for the whole mmap lifetime.
    int dup_fd = dup(model_fd);
    if (dup_fd < 0) return fail(std::string("dup(model fd) failed: ") + strerror(errno));
    FILE *f = fdopen(dup_fd, "rb");
    if (!f) {
        close(dup_fd);
        return fail(std::string("fdopen failed: ") + strerror(errno));
    }

    llama_model_params mp = llama_model_default_params();
    mp.n_gpu_layers = 0; // CPU-only inference (spec: no GPU acceleration assumptions)
    mp.load_mode = LLAMA_LOAD_MODE_MMAP;
    mp.progress_callback = &Engine::progress_thunk;
    mp.progress_callback_user_data = this;

    take_log_tail(); // ensure error details below come from THIS attempt only
    model_ = llama_model_load_from_file_ptr(f, mp);
    const bool used_mmap = (model_ != nullptr);

    if (!model_) {
        // Fallback: some SAF providers hand out descriptors that cannot be
        // mmap'ed (or the data section is not alignment-friendly). Retry with
        // a plain read from the same descriptor - still zero app-private copies.
        SHOSTA_LOGW("mmap load failed; retrying with direct read from the same fd");
        // NB: fflush() on a pure input stream is undefined behaviour in C;
        // fseek(SEEK_SET) alone correctly rewinds a read stream.
        if (fseek(f, 0, SEEK_SET) != 0) {
            std::string tail = take_log_tail();
            fclose(f); // closes dup_fd as well - do NOT close it again
            return fail("failed to rewind model stream.\n" + tail);
        }
        mp.load_mode = LLAMA_LOAD_MODE_NONE;
        model_ = llama_model_load_from_file_ptr(f, mp);
    }

    if (!model_) {
        std::string tail = take_log_tail();
        fclose(f); // closes dup_fd as well - do NOT close it again
        return fail("model load failed (tried memory-mapped load, then direct read).\n"
                    + (tail.empty() ? std::string("no details from llama.cpp") : tail));
    }

    load_mode_used_ = used_mmap
        ? "mmap (zero-copy from shared storage)"
        : "direct read (storage provider did not support mmap)";
    model_fd_ = dup_fd;
    model_file_ = f;

    // E3 item 3: pin the chat-template timestamp for this model session so
    // the rendered prompt (and therefore the KV state) stays stable even if
    // the date rolls over mid-conversation.
    session_now_ = std::chrono::system_clock::now();

    // Prototype 002 (P5-C, memory access patterns): the first prefill of a
    // freshly mmapped model touches every weight page for the first time, so
    // on cold caches the first token waits on a storm of major page faults
    // (storage reads). POSIX_FADV_WILLNEED asks the kernel to start pulling
    // the file into the page cache in the background NOW, overlapping the
    // context allocation and the user's first keystrokes with the I/O.
    // Best-effort: FUSE/sdcardfs providers may ignore it - never fatal.
#if defined(POSIX_FADV_WILLNEED)
    if (posix_fadvise(model_fd_, 0, 0, POSIX_FADV_WILLNEED) == 0) {
        SHOSTA_LOGI("page-cache prefetch hint sent for the model file (POSIX_FADV_WILLNEED)");
    } else {
        SHOSTA_LOGW("posix_fadvise(WILLNEED) failed: %s (best-effort, ignored)", strerror(errno));
    }
#endif

    if (llama_model_has_encoder(model_)) {
        unload();
        return fail("this GGUF contains a vision encoder; Shosta AI prototype 001 is text-only");
    }

    vocab_ = llama_model_get_vocab(model_);

    tmpls_ = common_chat_templates_init(model_, /*chat_template_override=*/"").release();
    if (!tmpls_) {
        unload();
        return fail("failed to initialize the model's chat template");
    }

    llama_context_params cp = llama_context_default_params();
    cp.n_ctx     = (uint32_t)params_.n_ctx;
    cp.n_batch   = (uint32_t)params_.n_batch;
    cp.n_ubatch  = (uint32_t)std::min(params_.n_batch, 512);
    cp.n_threads = params_.n_threads;
    cp.n_threads_batch = params_.n_threads_batch > 0 ? params_.n_threads_batch : params_.n_threads;
    if (params_.kv_cache_q8) {
        cp.type_k = GGML_TYPE_Q8_0;
        cp.type_v = GGML_TYPE_Q8_0;
        SHOSTA_LOGI("KV cache type: q8_0 (K and V) - user-enabled experimental mode");
    }
    cp.abort_callback = &Engine::abort_thunk;
    cp.abort_callback_data = this;

    ctx_ = llama_init_from_model(model_, cp);
    if (!ctx_ && params_.kv_cache_q8) {
        // Never hard-fail an opt-in optimization. If this build/model cannot
        // use a quantized KV cache, reload the context with the default fp16.
        SHOSTA_LOGW("q8_0 KV cache not supported here; falling back to fp16 KV");
        params_.kv_cache_q8 = false;
        cp.type_k = GGML_TYPE_F16;
        cp.type_v = GGML_TYPE_F16;
        ctx_ = llama_init_from_model(model_, cp);
    }
    if (!ctx_) {
        std::string tail = take_log_tail();
        unload();
        return fail("failed to create the inference context (n_ctx=" + std::to_string(params_.n_ctx)
                    + ").\nOn low-RAM devices, use a smaller context (e.g. 2048).\n" + tail);
    }

    mem_ = llama_get_memory(ctx_);
    batch_ = llama_batch_ext_init(ctx_);
    if (!batch_) {
        unload();
        return fail("failed to allocate the decode batch");
    }

    load_seconds_ = (now_us() - t0) / 1e6;
    SHOSTA_LOGI("model loaded in %.2fs (mode: %s, n_ctx=%d, threads=%d/prefill=%d, kv=%s)",
                load_seconds_, load_mode_used_.c_str(), params_.n_ctx,
                params_.n_threads, cp.n_threads_batch,
                params_.kv_cache_q8 ? "q8_0" : "f16");
    log_memory_dump("after load");
    log_gpu_capabilities();
    if (progress_) progress_(1.0f);
    return true;
}

// ---------------------------------------------------------------------------
// Performance-investigation-001 instrumentation.
//
// All of this is observation-only: it never changes inference behaviour,
// thread counts chosen by the user, or the model. The log tag is "ShostaEngine"
// so `adb logcat -s ShostaEngine` yields a machine-readable bench trail.
// ---------------------------------------------------------------------------
void Engine::log_memory_dump(const char *when) const {
    // RssAnon/RssFile split (already parsed by memory_info()): the model is
    // mmap'ed from shared storage, so most of RSS is expected to be
    // file-backed (page cache, evictable) rather than anonymous heap. This
    // distinguishes the two instead of assuming it.
    const MemoryInfo mi = memory_info();
    SHOSTA_LOGI("memdump[%s]: rss=%.1fMB anon=%.1fMB file=%.1fMB peak=%.1fMB vmsize=%.1fMB model=%.1fMB",
                when ? when : "?",
                mi.rss_kb / 1024.0, mi.rss_anon_kb / 1024.0, mi.rss_file_kb / 1024.0,
                mi.peak_kb / 1024.0, mi.vm_size_kb / 1024.0,
                mi.model_file_bytes / 1024.0 / 1024.0);
}

void Engine::log_gpu_capabilities() {
    // READ-ONLY capability probe. We only access() tiny sysfs/vendor paths; no
    // GPU context is created and no computation is dispatched. Purpose: give a
    // future, explicitly-authorized GPU spike build a factual basis instead of
    // assumptions. Shosta AI does NOT enable GPU acceleration.
    SHOSTA_LOGI("%s", gpu_probe_line().c_str());
}

std::string Engine::gpu_probe_line() {
    auto exists = [](const char *p) { return access(p, F_OK) == 0; };
    std::string s = "GPU probe (read-only, no acceleration): ";
    s += exists("/vendor/lib64/adb_vulkan.so") || exists("/vendor/lib/adb_vulkan.so")
            ? "vulkan-hal=present " : "vulkan-hal=absent ";
    s += exists("/vendor/lib64/egl/libGLES_adreno.so") || exists("/vendor/lib/egl/libGLES_adreno.so")
            ? "adreno-gles=present " : "adreno-gles=absent ";
    s += exists("/sys/class/kgsl/kgsl-3d0/gpubusy") ? "kgsl=present" : "kgsl=absent";
    return s;
}

// Plan 004 phase 1: single funnel for EVERY native KV/state reset. Any path
// that clears the KV/recurrent state must go through here so the epoch bumps
// and the reset is attributable in the log (KVTRACE) - silent resets are how
// KV-reuse regressions hide.
void Engine::reset_kv_state(const char *reason) {
    const size_t before = state_tokens_.size();
    if (mem_) llama_memory_clear(mem_, true);
    state_tokens_.clear();
    pending_.clear();
    pending_off_ = 0;
    n_pos_ = 0;
    kv_epoch_++;
    kv_dirty_ = false;
    const char *r = reason ? reason : "?";
    last_reset_reason_ = r;
    const std::string entry = "kv_epoch=" + std::to_string(kv_epoch_) + " reason=" + r + "\n";
    if (reset_log_.size() + entry.size() <= 512) reset_log_ += entry;

    SHOSTA_LOGI("KVTRACE kv-reset: epoch=%lld reason=%s state_tokens_before=%zu",
                (long long)kv_epoch_, r, before);
}

TurnResult Engine::start_turn(const std::vector<Message> &history, std::string *err) {
    TurnResult r = do_start_turn(history, /*allow_trim=*/true, err);
    return r;
}

TurnResult Engine::do_start_turn(const std::vector<Message> &history, bool allow_trim, std::string *err) {
    (void)allow_trim; // retained for ABI stability; the trim path is gone (plan-004 phase 3)
    auto fail = [&](const std::string &msg) {
        if (err) *err = msg;
        turn_active_ = false;
        return TurnResult::ERROR;
    };

    // Plan 004 phase 1: TTFT must include template + tokenize + prefill, so
    // the turn clock starts AT FUNCTION ENTRY - before the chat template is
    // rendered, not after (the old position excluded everything up to the
    // sampler and understated first_token_ms). The per-turn stats reset
    // (directive Phase 7: template_ms/tokenize_ms/kv_epoch were assigned below
    // and then ERASED by a `stats_ = GenerationStats{}` later in this
    // function) is performed HERE, once, at entry.
    const int64_t t_fn_start = now_us();
    t_turn_start_us_ = t_fn_start;
    stats_ = GenerationStats{};
    stats_.last_reset_reason = last_reset_reason_;
    stats_.reset_log = reset_log_;

    if (!ctx_ || !model_ || !tmpls_) return fail("model not loaded");
    if (history.empty()) return fail("empty conversation history");

    // If a previous turn was aborted or hit a fatal decode error, the KV /
    // recurrent state may contain partial data that no longer matches our
    // bookkeeping. Reset before doing anything else.
    if (kv_dirty_) {
        reset_kv_state("kv_dirty_recovery");
    }

    // Render the full history through the model's embedded jinja chat template.
    common_chat_templates_inputs inputs;
    inputs.messages.clear();
    inputs.messages.reserve(history.size());
    for (const auto &m : history) {
        common_chat_msg cm;
        cm.role = m.role;
        cm.content = m.content;
        inputs.messages.push_back(std::move(cm));
    }
    inputs.add_generation_prompt = true;
    inputs.use_jinja = true;
    inputs.enable_thinking = params_.enable_thinking;
    inputs.reasoning_format = COMMON_REASONING_FORMAT_NONE;
    // Pinned at load time - see session_now_ in the header (E3 item 3).
    inputs.now = session_now_;

    const int64_t t_before_template = now_us();
    common_chat_params cp = common_chat_templates_apply(tmpls_, inputs);
    const int64_t t_template_done = now_us();
    stats_.template_ms = (t_template_done - t_before_template) / 1000;
    const std::string prompt = cp.prompt.str();
    if (prompt.empty()) return fail("chat template produced an empty prompt");

    // Tokenize. Special tokens inside the rendered template must be parsed;
    // BOS/EOS must NOT be added automatically - the template controls them.
    int32_t ntok = -llama_tokenize(vocab_, prompt.data(), (int32_t)prompt.size(),
                                   nullptr, 0, /*add_special=*/false, /*parse_special=*/true);
    if (ntok <= 0) return fail("tokenization failed (code " + std::to_string(ntok) + ")");

    std::vector<int32_t> toks((size_t)ntok);
    if (llama_tokenize(vocab_, prompt.data(), (int32_t)prompt.size(),
                       toks.data(), ntok, /*add_special=*/false, /*parse_special=*/true) < 0) {
        return fail("tokenization failed");
    }
    stats_.tokenize_ms = (now_us() - t_template_done) / 1000;

    // Incremental multi-turn: reuse everything already present in the
    // KV/recurrent state and decode only the new token suffix.
    size_t k = common_prefix_len(state_tokens_, toks);
    bool full_reprefill = false;
    if (k != state_tokens_.size() && !state_tokens_.empty()) {
        // The rendered history diverges from the state (typically because
        // assistant text re-tokenized across piece boundaries, so only a
        // token or two at the seam differs). Keep the common prefix [0, k)
        // in the KV/recurrent state and re-decode only the divergent suffix,
        // instead of discarding the whole prompt. Removes [k, inf), the
        // direction every llama_memory implementation supports (recurrent
        // memories cannot remove arbitrary interior ranges). If the memory
        // refuses the partial trim, fall back to a full re-prefill.
        SHOSTA_LOGI("KVTRACE kv-diverge: epoch=%lld diverge_at=%zu rendered=%zu state_before=%zu action=trim-suffix",
                    (long long)kv_epoch_, k, toks.size(), state_tokens_.size());
        if (llama_memory_seq_rm(mem_, /*seq_id=*/0, (llama_pos)k, /*p1=*/-1)) {
            // state_tokens_[k..] and their positions are gone; keep the prefix.
            state_tokens_.resize(k);
            n_pos_ = (int64_t)k;
            full_reprefill = (k == 0);
            SHOSTA_LOGI("KVTRACE kv-trim-suffix: epoch=%lld kept_prefix=%zu", (long long)kv_epoch_, k);
        } else {
            SHOSTA_LOGW("KVTRACE kv-trim-refused: epoch=%lld fallback=full-clear (%d tokens)",
                        (long long)kv_epoch_, (int)toks.size());
            reset_kv_state("kv_trim_refused");
            k = 0;
            full_reprefill = true;
        }
    }

    const int64_t to_prefill = (int64_t)(toks.size() - k);
    stats_.kv_epoch = kv_epoch_;
    SHOSTA_LOGI("KVTRACE turn-start: epoch=%lld history=%zu rendered_tokens=%d new_tokens=%lld reuse=%zu kv_pos=%lld ctx=%d template_ms=%lld tokenize_ms=%lld",
                (long long)kv_epoch_, history.size(), (int)toks.size(), (long long)to_prefill, k,
                (long long)n_pos_, params_.n_ctx, (long long)stats_.template_ms, (long long)stats_.tokenize_ms);
    if (n_pos_ + to_prefill + 8 > (int64_t)params_.n_ctx) {
        // Plan 004 phase 3: the destructive "keep only the latest user message"
        // fallback is REMOVED. Compaction is the Kotlin assembler's job
        // (budget + Layer-C working memory); here we fail loudly with a
        // machine-readable CONTEXT_OVERFLOW code, and the caller compacts and
        // retries ONCE (or reports the real limit to the user).
        SHOSTA_LOGW("KVTRACE context-overflow: epoch=%lld rendered_tokens=%lld n_ctx=%d - returning CONTEXT_OVERFLOW (no silent trim)",
                    (long long)kv_epoch_, (long long)(n_pos_ + to_prefill), params_.n_ctx);
        return fail("CONTEXT_OVERFLOW: prompt needs " + std::to_string(n_pos_ + to_prefill)
                    + " tokens but the " + std::to_string(params_.n_ctx) + "-token context window is full");
    }

    stats_.last_reset_reason = last_reset_reason_;
    stats_.reset_log = reset_log_;
    // refresh: a reset may have happened during this turn's prep (dirty recovery / trim refused)
    pending_ = std::move(toks);
    pending_off_ = k;

    // Fresh sampler chain for this turn.
    if (sampler_) {
        llama_sampler_free(sampler_);
        sampler_ = nullptr;
    }
    auto sp = llama_sampler_chain_default_params();
    sampler_ = llama_sampler_chain_init(sp);
    if (!sampler_) return fail("failed to initialize the sampler");
    if (params_.temp <= 0.0f) {
        llama_sampler_chain_add(sampler_, llama_sampler_init_greedy());
    } else {
        llama_sampler_chain_add(sampler_, llama_sampler_init_top_k(params_.top_k));
        llama_sampler_chain_add(sampler_, llama_sampler_init_top_p(params_.top_p, 1));
        llama_sampler_chain_add(sampler_, llama_sampler_init_temp(params_.temp));
        llama_sampler_chain_add(sampler_, llama_sampler_init_dist((uint32_t)(now_us() & 0x7fffffff)));
    }

    turn_active_ = true;
    just_sampled_ = false;
    just_sampled_tok_ = -1;
    abort_flag_.store(false);
    // NB: stats_ was already reset at function entry (directive Phase 7 fix).
    // Only the fields this turn owns are filled in here; the template/tokenize
    // timings captured above survive.
    stats_.prompt_tokens = (int64_t)toks.size();
    stats_.kv_positions = n_pos_;
    stats_.new_tokens = to_prefill;
    stats_.reused_tokens = (int64_t)k;
    stats_.full_reprefill = full_reprefill;
    // t_turn_start_us_ was pinned at function entry (plan-004 phase 1).
    t_prefill_end_us_ = 0;
    t_first_token_us_ = 0;
    t_prefill_start_us_ = 0;
    prefill_accum_us_ = 0;
    utf8_dec_.reset(); // fresh assistant message: no dangling UTF-8 tail carries over
    return TurnResult::OK;
}

std::u16string Engine::step_once(bool *done, bool *aborted, std::string *err) {
    *done = false;
    *aborted = false;
    if (err) err->clear();

    if (!turn_active_) {
        *done = true;
        if (err) *err = "no active turn";
        return std::u16string();
    }

    // Helper: end the current turn cleanly (frees the sampler; KV state is
    // kept for the next turn unless marked dirty).
    auto finish = [&](bool is_done, bool is_aborted) -> std::u16string {
        *done = is_done;
        *aborted = is_aborted;
        turn_active_ = false;
        just_sampled_ = false;
        just_sampled_tok_ = -1;
        if (sampler_) {
            llama_sampler_free(sampler_);
            sampler_ = nullptr;
        }
        if (t_prefill_end_us_ > 0) {
            stats_.seconds = (now_us() - t_prefill_end_us_) / 1e6;
        }
        stats_.tokens_per_second =
            stats_.seconds > 0.0 ? stats_.tokens_generated / stats_.seconds : 0.0;
        stats_.kv_positions = n_pos_;
        stats_.last_reset_reason = last_reset_reason_;
        stats_.reset_log = reset_log_;
        SHOSTA_LOGI("KVTRACE turn-end: epoch=%lld kv_pos=%lld generated=%d full_reprefill=%d",
                    (long long)kv_epoch_, (long long)n_pos_, stats_.tokens_generated,
                    stats_.full_reprefill ? 1 : 0);
        SHOSTA_LOGI("turn finished: %d tokens in %.2fs (%.2f tok/s) | prompt: new=%lld reuse=%lld prefill=%lldms (%.1f tok/s) rePrefill=%d",
                    stats_.tokens_generated, stats_.seconds, stats_.tokens_per_second,
                    (long long)stats_.new_tokens, (long long)stats_.reused_tokens,
                    (long long)stats_.prefill_ms, stats_.prefill_tps,
                    stats_.full_reprefill ? 1 : 0);
        return std::u16string();
    };

    auto fatal = [&](const std::string &msg) -> std::u16string {
        kv_dirty_ = true;
        if (err) *err = msg;
        *done = true;
        return finish(false, false);
    };

    if (abort_flag_.load(std::memory_order_relaxed)) {
        kv_dirty_ = true;
        return finish(true, true);
    }
    // Output cap reached (debug/testing only - the default is unlimited);
    // end the turn gracefully. EOS, abort and context exhaustion are the
    // normal stopping conditions.
    if (params_.max_new_tokens > 0 && stats_.tokens_generated >= params_.max_new_tokens) {
        return finish(true, false);
    }

    // 1) Decode the token sampled during the previous call (if any).
    if (just_sampled_) {
        if (n_pos_ >= (int64_t)params_.n_ctx) {
            // No KV slot left for this decode. End the turn gracefully; the
            // visible text is kept (it was already returned to the caller).
            SHOSTA_LOGW("context budget reached during generation (%d tokens) - ending turn gracefully", (int)n_pos_);
            stats_.context_exhausted = true;
            return finish(true, false);
        }
        llama_batch_ext_clear(batch_);
        int32_t idx = llama_batch_ext_add_token(batch_, 0, just_sampled_tok_);
        if (idx < 0) return fatal("failed to queue sampled token for decode");
        llama_pos pos = (llama_pos)n_pos_;
        llama_batch_ext_set_pos(batch_, idx, &pos);
        llama_batch_ext_set_output_logits(batch_, idx, true);
        int32_t rc = llama_process(ctx_, LLAMA_PROCESS_TYPE_DECODE, batch_);
        if (rc == 2) {
            kv_dirty_ = true;
            return finish(true, true); // aborted by user
        }
        if (rc != 0) {
            return fatal("decode failed (rc=" + std::to_string(rc) + ")");
        }
        n_pos_++;
        state_tokens_.push_back(just_sampled_tok_);
        just_sampled_ = false;
        just_sampled_tok_ = -1;
    }

    // 2) Prefill any remaining prompt tokens - ONE bounded chunk per call,
    //    so the Kotlin loop stays responsive and aborts land between chunks
    //    even for long prompts.
    if (pending_off_ < pending_.size()) {
        if (abort_flag_.load(std::memory_order_relaxed)) {
            kv_dirty_ = true;
            return finish(true, true);
        }
        int64_t room = (int64_t)params_.n_ctx - 2 - n_pos_;
        if (room <= 0) {
            // Context budget exhausted mid-turn; end gracefully rather than
            // feeding tokens the KV cache cannot hold.
            SHOSTA_LOGW("context budget reached during generation (%d tokens)", (int)n_pos_);
            stats_.context_exhausted = true;
            return finish(true, false);
        }
        int32_t remaining = (int32_t)(pending_.size() - pending_off_);
        int32_t chunk = (int32_t)std::min<int64_t>(
            {(int64_t)remaining, (int64_t)params_.n_batch, room});
        if (chunk <= 0) { stats_.context_exhausted = true; return finish(true, false); }

        llama_batch_ext_clear(batch_);
        for (int32_t i = 0; i < chunk; i++) {
            int32_t idx = llama_batch_ext_add_token(batch_, 0, pending_[(size_t)pending_off_ + i]);
            if (idx < 0) return fatal("prompt batch is full");
            llama_pos pos = (llama_pos)(n_pos_ + i);
            llama_batch_ext_set_pos(batch_, idx, &pos);
        }
        llama_batch_ext_set_output_logits(batch_, chunk - 1, true);

        if (t_prefill_start_us_ == 0) t_prefill_start_us_ = now_us();
        const int64_t t_chunk_us = now_us();
        int32_t rc = llama_process(ctx_, LLAMA_PROCESS_TYPE_DECODE, batch_);
        prefill_accum_us_ += now_us() - t_chunk_us;
        if (rc == 2) {
            kv_dirty_ = true;
            return finish(true, true); // aborted during prefill
        }
        if (rc == 1) {
            return fatal("no KV slot available - context too small; clear the conversation or raise the context size");
        }
        if (rc != 0) {
            return fatal("decode failed (rc=" + std::to_string(rc) + ")");
        }

        for (int32_t i = 0; i < chunk; i++) {
            state_tokens_.push_back(pending_[(size_t)pending_off_ + i]);
        }
        n_pos_ += chunk;
        pending_off_ += (size_t)chunk;

        if (pending_off_ < pending_.size()) {
            return std::u16string(); // more prefill queued; caller will call us again
        }
        t_prefill_end_us_ = now_us();
        stats_.prefill_ms = prefill_accum_us_ / 1000;
        stats_.prefill_tps = prefill_accum_us_ > 0
            ? (double)stats_.new_tokens * 1e6 / (double)prefill_accum_us_ : 0.0;
        SHOSTA_LOGI("prefill done: new=%lld tokens in %lld ms (%.1f tok/s) reuse=%lld kv_pos=%lld",
                    (long long)stats_.new_tokens, (long long)stats_.prefill_ms,
                    stats_.prefill_tps, (long long)stats_.reused_tokens, (long long)n_pos_);
    }

    // 3) Sample exactly one token.
    llama_token tok = llama_sampler_sample(sampler_, ctx_, -1);
    if (tok == LLAMA_TOKEN_NULL) {
        return fatal("sampling produced no token");
    }
    if (llama_vocab_is_eog(vocab_, tok)) {
        return finish(true, false); // natural end of turn
    }

    std::string piece = token_to_piece_str(vocab_, tok);

    stats_.tokens_generated++;
    if (t_first_token_us_ == 0) {
        t_first_token_us_ = now_us();
        stats_.first_token_ms = (t_first_token_us_ - t_turn_start_us_) / 1000;
    }
    if (t_prefill_end_us_ > 0) {
        stats_.seconds = (now_us() - t_prefill_end_us_) / 1e6;
        stats_.tokens_per_second = stats_.seconds > 0 ? stats_.tokens_generated / stats_.seconds : 0.0;
    }
    stats_.kv_positions = n_pos_;

    just_sampled_ = true;
    just_sampled_tok_ = tok;

    // P4 JNI audit fix: token pieces are STANDARD UTF-8 and can split a
    // multi-byte character (emoji, Bengali, ...) across two tokens. Decode
    // through the persistent stream decoder (holds the dangling tail) and
    // hand JNI real UTF-16 - never NewStringUTF() on raw bytes.
    std::u16string out;
    utf8_dec_.append(piece.data(), piece.size(), out);
    return out;
}

std::u16string Engine::generate_next(bool *done, bool *aborted, std::string *err) {
    std::u16string out = step_once(done, aborted, err);
    if (*done || *aborted) {
        // Turn ended: any still-dangling incomplete UTF-8 sequence becomes a
        // visible U+FFFD instead of being silently discarded.
        utf8_dec_.flush(out);
    }
    return out;
}

std::u16string Engine::generate_batch(bool *done, bool *aborted, std::string *err,
                                      int max_tokens, int64_t max_ms) {
    *done = false;
    *aborted = false;
    if (err) err->clear();

    std::u16string out;
    if (!turn_active_) {
        *done = true;
        if (err) *err = "no active turn";
        return out;
    }

    // P5-A batched generation: ONE JNI call produces up to max_tokens steps,
    // bounded also by max_ms of compute. The abort flag is checked between
    // EVERY step (step_once checks it at entry, and the ggml abort callback
    // interrupts llama_process itself), so Stop latency stays bounded by one
    // token - batching never sacrifices cancellation.
    const int64_t t0 = now_us();
    int steps = 0;
    while (true) {
        out += step_once(done, aborted, err);
        steps++;
        if (*done || *aborted) break;
        if (err && !err->empty()) break; // fatal error already ends the turn
        if (max_tokens > 0 && steps >= max_tokens) break;
        if (max_ms > 0 && (now_us() - t0) >= max_ms * 1000) break;
    }

    if (*done || *aborted) {
        utf8_dec_.flush(out);
    }
    return out;
}

void Engine::request_abort() {
    abort_flag_.store(true, std::memory_order_relaxed);
}

bool Engine::set_threads(int n_threads, int n_threads_batch) {
    if (!ctx_) return false;
    auto clamp = [](int v) { return v < 1 ? 1 : (v > 8 ? 8 : v); };
    params_.n_threads = clamp(n_threads);
    params_.n_threads_batch = n_threads_batch > 0 ? clamp(n_threads_batch) : params_.n_threads;
    llama_set_n_threads(ctx_, params_.n_threads, params_.n_threads_batch);
    SHOSTA_LOGI("threads set to %d (decode) / %d (prefill) - effective on the next compute",
                params_.n_threads, params_.n_threads_batch);
    return true;
}

void Engine::clear_context(const char *reason) {
    if (sampler_) {
        llama_sampler_free(sampler_);
        sampler_ = nullptr;
    }
    reset_kv_state(reason ? reason : "user_clear");
    turn_active_ = false;
    just_sampled_ = false;
    just_sampled_tok_ = -1;
    utf8_dec_.reset();
}

void Engine::unload() {
    if (sampler_) { llama_sampler_free(sampler_); sampler_ = nullptr; }
    if (batch_)   { llama_batch_ext_free(batch_);  batch_ = nullptr; }
    if (tmpls_)   { common_chat_templates_free(tmpls_); tmpls_ = nullptr; }
    if (ctx_)     { llama_free(ctx_); ctx_ = nullptr; }
    if (model_)   { llama_model_free(model_); model_ = nullptr; }
    // model_file_ wraps model_fd_ (fdopen(dup())); fclose invalidates the fd.
    if (model_file_) { fclose(model_file_); model_file_ = nullptr; model_fd_ = -1; }
    if (model_fd_ >= 0) { close(model_fd_); model_fd_ = -1; }
    mem_ = nullptr;
    vocab_ = nullptr;
    state_tokens_.clear();
    pending_.clear();
    pending_off_ = 0;
    n_pos_ = 0;
    turn_active_ = false;
    just_sampled_ = false;
    just_sampled_tok_ = -1;
    kv_dirty_ = false;
    last_reset_reason_.clear();
    reset_log_.clear();
    load_seconds_ = 0.0;
    load_mode_used_.clear();
}

MemoryInfo Engine::memory_info() const {
    MemoryInfo mi;
    long page_kb = (long)sysconf(_SC_PAGESIZE) / 1024;
    if (page_kb <= 0) page_kb = 4;
    FILE *f = fopen("/proc/self/status", "r");
    if (f) {
        char line[256];
        while (fgets(line, sizeof(line), f)) {
            if (strncmp(line, "VmRSS:", 6) == 0)       mi.rss_kb     = atoll(line + 6);
            else if (strncmp(line, "VmHWM:", 6) == 0)  mi.peak_kb    = atoll(line + 6);  // BUGFIX(002): was 5 -> atoll() saw ":" and returned 0 ("Peak RSS: 0 B")
            else if (strncmp(line, "VmSize:", 7) == 0) mi.vm_size_kb = atoll(line + 7);
            else if (strncmp(line, "RssAnon:", 8) == 0)      mi.rss_anon_kb = atoll(line + 8);
            else if (strncmp(line, "RssFile:", 8) == 0)      mi.rss_file_kb = atoll(line + 8);
            else if (strncmp(line, "RssShmem:", 9) == 0)     mi.shared_clean_kb = atoll(line + 9);
        }
        fclose(f);
    }
    if (model_fd_ >= 0) {
        struct stat st;
        if (fstat(model_fd_, &st) == 0) mi.model_file_bytes = st.st_size;
    }
    (void)page_kb;
    return mi;
}

int32_t Engine::count_tokens(const std::string &text) const {
    if (!vocab_ || text.empty()) return 0;
    const int32_t n = -llama_tokenize(vocab_, text.data(), (int32_t)text.size(),
                                      nullptr, 0, /*add_special=*/false, /*parse_special=*/true);
    return n > 0 ? n : 0;
}

std::string Engine::system_info() const {
    std::string s;
#if defined(__arm__)
    s += "Native ABI: armeabi-v7a (32-bit ARM)";
#elif defined(__aarch64__)
    s += "Native ABI: arm64-v8a (64-bit ARM)";
#elif defined(__x86_64__)
    s += "Native ABI: x86_64";
#else
    s += "Native ABI: unknown";
#endif
#if defined(__ARM_NEON) || defined(__ARM_NEON__)
    s += "\nNEON: available";
#elif defined(__AVX2__)
    s += "\nAVX2: available";
#else
    s += "\nNEON/SIMD: baseline scalar paths";
#endif
    s += "\nllama.cpp: " + std::string(llama_version());
    long cpus = sysconf(_SC_NPROCESSORS_ONLN);
    s += "\nCPU cores online: " + std::to_string(cpus);
    s += "\nModel load mode: " + (load_mode_used_.empty() ? std::string("(none)") : load_mode_used_);
    if (load_seconds_ > 0) {
        s += "\nLast model load time: " + std::to_string(load_seconds_) + " s";
    }
    if (ctx_) {
        s += "\nThreads (decode/prefill): " + std::to_string(params_.n_threads)
           + " / " + std::to_string(params_.n_threads_batch > 0 ? params_.n_threads_batch : params_.n_threads);
    }
    // Best effort: CPU feature line from /proc/cpuinfo (Android).
    FILE *f = fopen("/proc/cpuinfo", "r");
    if (f) {
        char line[512];
        while (fgets(line, sizeof(line), f)) {
            if (strncmp(line, "Features", 8) == 0 || strncmp(line, "flags", 5) == 0) {
                s += "\nCPU features: " + std::string(line);
                s.pop_back(); // trailing newline
                break;
            }
        }
        fclose(f);
    }
    // GPU capability probe (read-only; no acceleration is enabled).
    s += "\n" + gpu_probe_line();
    return s;
}

} // namespace shosta