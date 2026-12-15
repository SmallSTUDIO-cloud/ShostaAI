package ai.shosta.app.engine

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Thrown for every native inference failure (load errors, decode errors,
 * invalid state). The message always contains a human-readable cause; when
 * available it includes the tail of llama.cpp's internal log.
 */
class ShostaEngineException(message: String) : Exception(message)

/** Callback interface invoked (on the loading thread) with 0..1 load progress. */
fun interface LoadProgressListener {
    fun onProgress(value: Float)
}

/**
 * Inference parameters. Defaults are adaptive (Master Optimization 002):
 * [nCtx] 2048 is the MID-tier default; [ai.shosta.app.diagnostics.DeviceCapabilities]
 * derives LOW=1024 / MID=2048 / HIGH=4096 at load time when the user has not
 * explicitly set a value. [maxNewTokens] <= 0 (the default) means UNLIMITED
 * generation: the turn ends only when the model emits EOS, the user stops it,
 * the context window is exhausted, or an actual error occurs. Positive values
 * are a debug/testing ceiling and are never applied by default.
 */
data class EngineParams(
    val nCtx: Int = 2048,
    val nThreads: Int = Runtime.getRuntime().availableProcessors().coerceIn(1, 4),
    val nBatch: Int = 256,
    val maxNewTokens: Int = 0,
    val temp: Float = 0.7f,
    val topK: Int = 20,
    val topP: Float = 0.9f,
    val enableThinking: Boolean = false,
    /** Experimental: q8_0 quantized KV cache (K and V). Off unless the user opts in. */
    val kvCacheQ8: Boolean = false,
)

/**
 * One generation step (or batch): the decoded text produced plus terminal
 * flags. [text] is proper UTF-16 (any Unicode: Bengali, Arabic, emoji, math
 * symbols) decoded natively through a persistent streaming decoder, so
 * multi-byte characters split across token boundaries are never corrupted.
 */
data class GenStep(val text: String, val done: Boolean, val aborted: Boolean)

/** Result of starting a conversation turn. */
data class TurnStart(val trimmed: Boolean)

/** Process memory snapshot (parsed from /proc/self/status by the engine). */
data class MemorySnapshot(
    val rssKb: Long,
    val peakKb: Long,
    val vmSizeKb: Long,
    val modelFileBytes: Long,
    /** Anonymous (heap/stack) resident memory - the "real" RAM cost. */
    val rssAnonKb: Long = 0,
    /** File-backed resident memory (dominated by the model mmap; evictable). */
    val rssFileKb: Long = 0,
    val rssShmemKb: Long = 0,
)

/** Measured generation statistics for the most recent turn. */
data class GenStats(
    val tokens: Int,
    val seconds: Double,
    val tokensPerSecond: Double,
    val firstTokenMs: Long,
    val promptTokens: Long,
    val kvPositions: Long,
    /** Tokens actually prefilled this turn (rendered prompt minus reused prefix). */
    val newTokens: Long = 0,
    /** Prefix tokens reused from the existing KV/recurrent state. */
    val reusedTokens: Long = 0,
    /** Wall time spent prefilling [newTokens] this turn. */
    val prefillMs: Long = 0,
    /** Prompt-processing throughput (newTokens / prefillMs). */
    val prefillTokensPerSecond: Double = 0.0,
    /** True when the state diverged from the rendered history and everything was re-prefilled. */
    val fullReprefill: Boolean = false,
    /** True when the turn ended because the context window filled up (partial answer preserved). */
    val contextExhausted: Boolean = false,
    /** Chat-template render time in milliseconds (plan-004: part of true TTFT). */
    val templateMs: Long = 0,
    /** Tokenization time in milliseconds (plan-004: part of true TTFT). */
    val tokenizeMs: Long = 0,
    /** Native KV/state reset counter; a change between turns proves a reset (plan-004). */
    val kvEpoch: Long = 0,
)

/**
 * Facade over the native inference engine (libshosta_ai.so).
 *
 * Threading contract:
 *  - loadModel / startTurn / generateNext / clearContext / unload are
 *    serialized by [mutex] and run on the IO dispatcher (they block).
 *  - abort() is safe from any thread at any time (native atomic flag +
 *    ggml abort callback interrupts an in-flight decode).
 */
object LlamaEngine {

    init {
        System.loadLibrary("shosta_ai")
    }

    private val mutex = Mutex()
    private var handle: Long = 0

    val isInitialized: Boolean get() = handle != 0L
    val isModelLoaded: Boolean get() = handle != 0L && nativeIsModelLoaded(handle)

    private fun ensureInit(): Long {
        if (handle == 0L) {
            handle = nativeCreate()
            if (handle == 0L) throw ShostaEngineException("could not allocate the native engine")
        }
        return handle
    }

    /**
     * Emergency diagnostic (Master Optimization 002): install the native
     * signal handler (SIGSEGV/SIGBUS/SIGILL/SIGFPE/SIGABRT) that writes the
     * crashing signal, fault address, PC/LR and the responsible library to
     * [path] before the process dies. Call as early as possible (it is
     * invoked from Application.onCreate in the diagnostic build); calling it
     * also loads the native library, so failures surface immediately instead
     * of during model load.
     */
    fun initCrashCapture(path: String) {
        nativeInitCrashCapture(path)
    }

    /**
     * Loads the model from an open file descriptor (obtained through the
     * Storage Access Framework). The native side dups() the descriptor and
     * keeps it alive for the whole memory-mapped lifetime - the caller may
     * close its own reference right after this call returns.
     *
     * @throws ShostaEngineException on any load failure
     */
    suspend fun loadModel(fd: Int, params: EngineParams, listener: LoadProgressListener?) =
        mutex.withLock {
            withContext(Dispatchers.IO) {
                val h = ensureInit()
                nativeLoadModel(
                    h, fd,
                    params.nCtx, params.nThreads, params.nBatch,
                    params.temp, params.topK, params.topP,
                    params.enableThinking, params.maxNewTokens,
                    params.kvCacheQ8,
                    listener,
                )
            }
        }

    /**
     * Renders [history] (role, content pairs; must end with the newest user
     * message) through the model's chat template and queues the incremental
     * tokens for prefill. Reuses the KV / recurrent state when possible.
     */
    suspend fun startTurn(history: List<Pair<String, String>>): TurnStart =
        mutex.withLock {
            withContext(Dispatchers.IO) {
                val h = ensureInit()
                val roles = Array(history.size) { history[it].first }
                val contents = Array(history.size) { history[it].second }
                when (val r = nativeStartTurn(h, roles, contents)) {
                    0 -> TurnStart(trimmed = false)
                    1 -> TurnStart(trimmed = true)
                    else -> throw ShostaEngineException("failed to start the conversation turn")
                }
            }
        }

    /**
     * Advances generation by one step (one prefill chunk, or one sampled
     * token). Returns [GenStep.done] when the turn finished (EOS, output cap,
     * abort or context budget) and [GenStep.aborted] when the user stopped it.
     */
    suspend fun generateNext(): GenStep =
        mutex.withLock {
            withContext(Dispatchers.IO) {
                val h = ensureInit()
                val done = booleanArrayOf(false)
                val aborted = booleanArrayOf(false)
                val text = nativeGenerateNext(h, done, aborted) ?: ""
                GenStep(text = text, done = done[0], aborted = aborted[0])
            }
        }

    /**
     * Batched generation (Prototype 002, P5-A): produces up to [maxTokens]
     * decode steps in ONE JNI call, also bounded by [maxMs] milliseconds of
     * compute. The native abort flag is checked between every token, so Stop
     * stays as responsive as the per-token API. Returns the concatenated text
     * of everything produced in the batch ("" while only prefill was done).
     */
    suspend fun generateBatch(maxTokens: Int, maxMs: Long): GenStep =
        mutex.withLock {
            withContext(Dispatchers.IO) {
                val h = ensureInit()
                val done = booleanArrayOf(false)
                val aborted = booleanArrayOf(false)
                val text = nativeGenerateBatch(h, done, aborted, maxTokens, maxMs) ?: ""
                GenStep(text = text, done = done[0], aborted = aborted[0])
            }
        }

    /** Thread-safe from any thread; does not take the mutex. */
    fun abort() {
        val h = handle
        if (h != 0L) nativeAbort(h)
    }

    /**
     * Changes the decode/prefill thread counts without reloading the model.
     * Effective from the next graph compute. Used by the performance probe
     * (scripts/perf/inference-probe.sh) to sweep thread counts live.
     */
    suspend fun setThreads(nThreads: Int, nThreadsBatch: Int = nThreads): Boolean =
        mutex.withLock {
            withContext(Dispatchers.IO) {
                val h = handle
                h != 0L && nativeSetThreads(h, nThreads, nThreadsBatch)
            }
        }

    @Volatile
    var lastResetReason: String? = null
        private set

    /** [reason] lands in the native KVTRACE log (plan-004: resets are never silent). */
    suspend fun clearContext(reason: String = "user_clear") = mutex.withLock {
        lastResetReason = reason
        withContext(Dispatchers.IO) {
            if (handle != 0L) nativeClearContext(handle, reason)
        }
    }

    suspend fun unload() = mutex.withLock {
        withContext(Dispatchers.IO) {
            if (handle != 0L) {
                nativeUnload(handle)
            }
        }
    }

    fun memorySnapshot(): MemorySnapshot? {
        val h = handle
        if (h == 0L) return null
        val raw = nativeMemoryInfo(h)
        val map = raw.lines()
            .mapNotNull { line ->
                val idx = line.indexOf('=')
                if (idx <= 0) null else line.substring(0, idx).trim() to line.substring(idx + 1).trim().toLongOrNull()
            }
            .toMap()
        return MemorySnapshot(
            rssKb = map["rss_kb"] ?: 0L,
            peakKb = map["peak_kb"] ?: 0L,
            vmSizeKb = map["vm_size_kb"] ?: 0L,
            modelFileBytes = map["model_file_bytes"] ?: 0L,
            rssAnonKb = map["rss_anon_kb"] ?: 0L,
            rssFileKb = map["rss_file_kb"] ?: 0L,
            rssShmemKb = map["rss_shmem_kb"] ?: 0L,
        )
    }

    /** Device/ABI/engine information for the settings screen and test reports. */
    fun systemInfo(): String = nativeSystemInfo()

    /** Which KV resets have fired since model load, with reasons (diagnostics). */
    fun lastResetLog(): String {
        val h = handle
        return if (h == 0L) "(model not loaded)" else runCatching { nativeResetLog(h) }.getOrDefault("unavailable")
    }

    fun stats(): GenStats {
        val h = handle
        if (h == 0L) return GenStats(0, 0.0, 0.0, -1, 0, 0)
        val v = nativeStats(h)
        return GenStats(
            tokens = v[0].toInt(),
            seconds = v[1],
            tokensPerSecond = v[2],
            firstTokenMs = v[3].toLong(),
            promptTokens = v[4].toLong(),
            kvPositions = v[5].toLong(),
            newTokens = if (v.size > 6) v[6].toLong() else 0,
            reusedTokens = if (v.size > 7) v[7].toLong() else 0,
            prefillMs = if (v.size > 8) v[8].toLong() else 0,
            prefillTokensPerSecond = if (v.size > 9) v[9] else 0.0,
            fullReprefill = v.size > 10 && v[10] >= 0.5,
            contextExhausted = v.size > 11 && v[11] >= 0.5,
            templateMs = if (v.size > 12) v[12].toLong() else 0,
            tokenizeMs = if (v.size > 13) v[13].toLong() else 0,
            kvEpoch = if (v.size > 14) v[14].toLong() else 0,
        )
    }

    /**
     * Plan 004 layer C: REAL n_ctx of the live inference context (0 when not
     * loaded). Budget decisions must use this, never a cached UI setting.
     */
    fun contextSize(): Int {
        val h = handle
        return if (h == 0L) 0 else runCatching { nativeContextSize(h) }.getOrDefault(0)
    }

    /** Plan 004 layer C: exact token count of [text] under the model tokenizer (0 on failure). */
    fun countTokens(text: String): Int {
        val h = handle
        if (h == 0L || text.isEmpty()) return 0
        return runCatching { nativeCountTokens(h, text) }.getOrDefault(0)
    }

    fun loadSeconds(): Double {
        val h = handle
        return if (h == 0L) 0.0 else nativeLoadSeconds(h)
    }

    // -----------------------------------------------------------------------
    // JNI (see app/src/main/cpp/shosta_jni.cpp). Signatures must stay in sync.
    // -----------------------------------------------------------------------
    private external fun nativeCreate(): Long
    private external fun nativeDestroy(handle: Long)
    private external fun nativeIsModelLoaded(handle: Long): Boolean
    private external fun nativeLoadModel(
        handle: Long, fd: Int,
        nCtx: Int, nThreads: Int, nBatch: Int,
        temp: Float, topK: Int, topP: Float,
        thinking: Boolean, maxNewTokens: Int,
        kvCacheQ8: Boolean,
        listener: LoadProgressListener?,
    )
    private external fun nativeStartTurn(handle: Long, roles: Array<String>, contents: Array<String>): Int
    private external fun nativeGenerateNext(handle: Long, doneOut: BooleanArray, abortedOut: BooleanArray): String?
    private external fun nativeGenerateBatch(handle: Long, doneOut: BooleanArray, abortedOut: BooleanArray, maxTokens: Int, maxMs: Long): String?
    private external fun nativeAbort(handle: Long)
    private external fun nativeSetThreads(handle: Long, nThreads: Int, nThreadsBatch: Int): Boolean
    private external fun nativeClearContext(handle: Long, reason: String)
    private external fun nativeContextSize(handle: Long): Int
    private external fun nativeCountTokens(handle: Long, text: String): Int
    private external fun nativeUnload(handle: Long)
    private external fun nativeMemoryInfo(handle: Long): String
    private external fun nativeSystemInfo(): String
    private external fun nativeResetLog(handle: Long): String
    private external fun nativeStats(handle: Long): DoubleArray
    private external fun nativeLoadSeconds(handle: Long): Double
    private external fun nativeInitCrashCapture(path: String)
}