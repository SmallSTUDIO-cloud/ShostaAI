// SPDX-License-Identifier: Apache-2.0
//
// Shosta AI - native inference engine.
//
// A thin, allocation-disciplined wrapper around llama.cpp that is designed
// for low-RAM 32-bit ARM devices:
//
//  * The model is loaded from a file descriptor obtained through Android's
//    Storage Access Framework (content:// URI -> ParcelFileDescriptor -> fd).
//    The fd is dup()ed and kept alive for the lifetime of the model, and the
//    model weights are memory-mapped (LLAMA_LOAD_MODE_MMAP) directly from it.
//    No copy of the model is ever made into app-private storage.
//  * Generation is step-based ("generate one token per call") so the Kotlin
//    layer owns the loop, can stream tokens to the UI, and can stop on
//    demand. A ggml abort callback also interrupts long prefills.
//  * Multi-turn chat re-uses the KV/recurrent state: only the token delta
//    between consecutive rendered prompts is decoded. If the context fills
//    up, the conversation is trimmed automatically (last user message only)
//    and the UI is notified.
//
#pragma once

#include <atomic>
#include <chrono>
#include <cstdint>
#include <functional>
#include <string>
#include <vector>

#include "utf8_stream.h" // StreamDecoder: token pieces -> safe UTF-16 (P4 JNI audit)

struct llama_model;
struct llama_context;
struct llama_sampler;
struct llama_batch_ext;
struct llama_vocab;
struct llama_memory_i;
struct common_chat_templates;

namespace shosta {

struct Message {
    std::string role;    // "system" | "user" | "assistant"
    std::string content;
};

struct EngineParams {
    int   n_ctx          = 2048;   // device-adaptive default (MID tier); see DeviceCapabilities
    int   n_threads      = 4;
    int   n_threads_batch = 0;     // prefill threads; 0 = use ALL cores (capped at 8)
    int   n_batch        = 256;    // prefill chunk size (bounded transient RAM)
    int   max_new_tokens = 0;      // <= 0 = unlimited: stop only on EOS, abort or
                                   // context exhaustion. A positive value is a
                                   // debug/testing ceiling, never a shipping default.
    float temp           = 0.7f;
    int   top_k          = 20;
    float top_p          = 0.9f;
    bool  enable_thinking = false; // reasoning mode (slow on old CPUs)
    // 0.2.0: experimental quantized (q8_0) K and V cache. Roughly halves KV
    // memory. OFF by default; never enabled without an explicit user opt-in.
    bool  kv_cache_q8     = false;
};

struct MemoryInfo {
    int64_t rss_kb       = 0;  // resident set size now
    int64_t peak_kb      = 0;  // VmHWM: peak resident set size
    int64_t vm_size_kb   = 0;  // total virtual size (includes the mmap)
    int64_t model_file_bytes = 0;
    // /proc/self/statm breakdown (pages -> bytes done by caller):
    int64_t rss_anon_kb  = 0;  // anonymous (heap/stack) resident - the "real" RAM cost
    int64_t rss_file_kb  = 0;  // file-backed resident (dominated by the model mmap)
    int64_t shared_clean_kb = 0;
};

struct GenerationStats {
    int    tokens_generated = 0;
    // Directive fix: reset-reason observability. kv_epoch (above) is the
    // cumulative reset counter; these identify WHICH reasons fired.
    std::string last_reset_reason;    // most recent reset reason (empty = none since load)
    std::string reset_log;            // bounded newline-separated kv_epoch/reason lines
    double seconds          = 0.0;   // decode wall time (excl. prefill)
    double tokens_per_second = 0.0;
    int64_t first_token_ms  = -1;    // from turn start to first sampled token
    int64_t prompt_tokens   = 0;     // tokens in KV state for this turn
    int64_t kv_positions    = 0;     // current sequence position
    // --- performance-investigation-001 additions (prompt vs generation) ---
    int64_t new_tokens      = 0;     // tokens actually prefilled this turn (rendered - reused)
    int64_t reused_tokens   = 0;     // prefix tokens reused from the existing KV/recurrent state
    int64_t prefill_ms      = 0;     // wall time spent prefilling new_tokens this turn
    double  prefill_tps     = 0.0;   // prompt-processing throughput (new_tokens / prefill_ms)
    bool    full_reprefill  = false; // true when the state diverged and everything was re-prefilled
    bool    context_exhausted = false; // true when the turn ended because the context window filled up
    // --- plan-004 phase-1 instrumentation (send -> first visible char) ---
    int64_t template_ms   = 0;      // chat-template render time (before tokenization)
    int64_t tokenize_ms   = 0;      // tokenization time
    int64_t kv_epoch      = 0;      // increments on EVERY native KV/state reset (see KVTRACE logs)
};

// Result codes for start_turn().
enum class TurnResult : int {
    OK       = 0,
    OK_TRIMMED = 1,   // RESERVED (plan-004): the trim path was removed; never returned
    ERROR    = -1,
};

class Engine {
public:
    Engine();
    ~Engine();

    Engine(const Engine &) = delete;
    Engine &operator=(const Engine &) = delete;

    // Loads the model from `model_fd` (the engine dups it; caller keeps its
    // own reference) and creates the inference context.
    // `progress` (0..1) is invoked on the calling thread during loading.
    bool load_model(int model_fd, const EngineParams &params,
                    const std::function<void(float)> &progress,
                    std::string *err);

    bool is_model_loaded() const { return model_ != nullptr; }
    bool is_context_ready() const { return ctx_ != nullptr; }

    // Renders `history` (which must end with the new user message) through
    // the model's chat template and queues the incremental tokens for
    // prefill. On context overflow returns TurnResult::ERROR with an
    // err string starting "CONTEXT_OVERFLOW" (plan-004: never trims silently;
    // prompt compaction is the assembler's job).
    TurnResult start_turn(const std::vector<Message> &history, std::string *err);

    // Advances generation by one step. On each call it decodes any pending
    // prefill tokens, then samples exactly one new token and returns its
    // text as UTF-16 (safe for any Unicode: Bengali, Arabic, emoji, math
    // symbols - see utf8_stream.h). Sets *done when the turn finished
    // (EOS / cap / abort) and *aborted when the user stopped it. Returns
    // "" when there is no new text (e.g. a prefill chunk was processed).
    std::u16string generate_next(bool *done, bool *aborted, std::string *err);

    // Batched generation (Prototype 002, P5-A): runs up to `max_tokens`
    // decode steps in ONE native call, stopping early after `max_ms`
    // milliseconds of compute. The abort flag is checked between every
    // token, so user cancellation latency stays bounded by a single token
    // step - Stop responsiveness is identical to generate_next(). Returns
    // the concatenated UTF-16 text of all tokens produced. Never blocks
    // the UI thread when called from the IO dispatcher.
    std::u16string generate_batch(bool *done, bool *aborted, std::string *err,
                                  int max_tokens, int64_t max_ms);

    // Thread-safe: may be called from the UI thread while generate_next runs.
    void request_abort();

    // Changes the thread counts used by the NEXT graph compute without
    // reloading the model (llama_set_n_threads is applied on every
    // graph_compute in this llama.cpp revision). n_threads drives decode,
    // n_threads_batch drives prompt prefill. Clamped to [1, 8]; ignored
    // (returns false) when no context is loaded.
    bool set_threads(int n_threads, int n_threads_batch);

    int active_threads() const { return params_.n_threads; }
    int active_threads_batch() const { return params_.n_threads_batch; }

    // Frees KV + recurrent state; next start_turn() re-prefills from scratch.
    void clear_context(const char *reason = "user_clear");

    // Tokenize [text] exactly as the chat template tokenizer would (no
    // special tokens added). Plan 004 layer C: REAL token counts for budget
    // decisions instead of character estimates. Returns 0 on any failure.
    int32_t count_tokens(const std::string &text) const;

    // The REAL n_ctx of the live inference context (what token budgets must
    // respect). 0 when no context is loaded.
    int context_size() const { return ctx_ ? params_.n_ctx : 0; }

    // Releases every native resource (model, context, fds).
    void unload();

    MemoryInfo memory_info() const;
    GenerationStats stats() const { return stats_; }
    std::string system_info() const;
    const std::string &load_mode_used() const { return load_mode_used_; }
    double load_seconds() const { return load_seconds_; }

private:
    bool decode_batch_chunk(std::string *err);   // one llama_process() call
    bool finalize_turn();
    void reset_turn_state();
    TurnResult do_start_turn(const std::vector<Message> &history, bool allow_trim, std::string *err);

    // One generation step: decode the previously-sampled token (if any),
    // process at most one prefill chunk, then sample one new token and
    // return its UTF-16 text. Shared by generate_next() and generate_batch().
    std::u16string step_once(bool *done, bool *aborted, std::string *err);

    llama_model  *model_   = nullptr;
    llama_context *ctx_    = nullptr;
    llama_memory_i *mem_   = nullptr;
    const struct llama_vocab *vocab_ = nullptr;
    common_chat_templates *tmpls_    = nullptr;
    llama_batch_ext *batch_  = nullptr;
    llama_sampler *sampler_  = nullptr;

    int   model_fd_   = -1;   // dup()ed fd, kept alive while mapped
    FILE *model_file_ = nullptr;

    EngineParams params_;
    std::atomic<bool> abort_flag_{false};

    // Chat-template timestamp pinned at model-load time (perf investigation
    // 001, E3 item 3): the rendered prompt embeds the date from inputs.now,
    // so re-fetching now() per turn would trigger a spurious full re-prefill
    // when the date rolls over mid-session. Pinning keeps the prompt stable
    // for the whole session; same-day chats are semantically unchanged.
    std::chrono::system_clock::time_point session_now_ =
        std::chrono::system_clock::now();

    // Incremental UTF-8 decoder for the CURRENT assistant turn: token pieces
    // can split multi-byte characters (emoji, Bengali, ...) at token
    // boundaries, so we keep the dangling tail here until the next piece
    // arrives. Reset per turn. Never silently drops bytes (see utf8_stream.h).
    utf8::StreamDecoder utf8_dec_;

    // KV-state bookkeeping for incremental multi-turn chat
    std::vector<int32_t> state_tokens_;  // tokens already present in the KV/recurrent state (seq 0)
    std::vector<int32_t> pending_;       // tokens queued for prefill
    size_t pending_off_  = 0;
    int64_t n_pos_       = 0;            // sequence position (= state_tokens_.size())
    bool   just_sampled_ = false;        // token sampled last call, awaiting decode
    int32_t just_sampled_tok_ = -1;
    bool   turn_active_  = false;
    // True when KV content may not match state_tokens_ (abort/fatal decode);
    // forces a full state reset on the next start_turn().
    bool   kv_dirty_     = false;

    // stats
    GenerationStats stats_;
    // Plan 004 phase 1: incremented on every native KV/state reset. Logged as
    // part of every KVTRACE line; a change of epoch between turns proves a
    // state reset happened (and on which path) instead of KV reuse.
    int64_t kv_epoch_    = 0;
    void reset_kv_state(const char *reason);   // clear KV + bookkeeping + epoch bump + log
    std::string last_reset_reason_;   // reason of the most recent reset_kv_state() call
    std::string reset_log_;           // bounded history of recent resets (since model load)
    int64_t t_turn_start_us_  = 0;
    int64_t t_prefill_end_us_ = 0;
    int64_t t_first_token_us_ = 0;
    int64_t t_prefill_start_us_ = 0;   // when the first new prefill chunk was processed
    int64_t prefill_accum_us_  = 0;    // summed wall time of prefill chunks this turn
    double  load_seconds_     = 0.0;
    std::string load_mode_used_;

    // progress listener (called on the loading thread)
    std::function<void(float)> progress_;

    // Performance-investigation-001 logging helpers (observation only).
    void log_memory_dump(const char *when) const;
    void log_gpu_capabilities();
    static std::string gpu_probe_line();

    static bool abort_thunk(void *data);
    static bool progress_thunk(float progress, void *user_data);
};

} // namespace shosta