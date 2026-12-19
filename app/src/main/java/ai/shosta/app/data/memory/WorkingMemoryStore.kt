package ai.shosta.app.data.memory

import ai.shosta.app.data.archive.TranscriptDb

/**
 * Layer C persistence (plan 004): binds [WorkingMemory] to the SQLite
 * `task_state` table (one `chat`-kind task per conversation session).
 *
 * All mutations are deterministic and cheap (a few string ops + one UPSERT).
 * No LLM is involved in maintaining the memory.
 */
class WorkingMemoryStore(private val db: TranscriptDb) {

    /**
     * Returns (taskId, memory) for the current chat task, creating a fresh
     * one if none is active (first send after install/clear).
     */
    @Synchronized
    fun loadOrCreateChatTask(): Pair<Long, WorkingMemory> {
        db.findActiveTask("chat")?.let { id ->
            val json = db.loadTaskState(id)
            val mem = json?.let { runCatching { WorkingMemory.deserialize(it) }.getOrNull() }
            if (mem != null) return id to mem
            return id to WorkingMemory()
        }
        val id = db.createTask("conversation", "chat")
        return id to WorkingMemory()
    }

    /** Active chat task's memory WITHOUT creating one; null when none exists. */
    @Synchronized
    fun peekChatTask(): Pair<Long, WorkingMemory>? {
        val id = db.findActiveTask("chat") ?: return null
        val json = db.loadTaskState(id) ?: return id to WorkingMemory()
        val mem = runCatching { WorkingMemory.deserialize(json) }.getOrNull() ?: WorkingMemory()
        return id to mem
    }

    @Synchronized
    fun save(taskId: Long, memory: WorkingMemory) {
        db.upsertTaskState(taskId, memory.serialize())
    }

    /** End the current chat task (called by "clear conversation"). */
    @Synchronized
    fun sealChatTasks() {
        db.sealActiveTasks("chat")
    }
}
