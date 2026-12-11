package ai.shosta.app.util

import android.content.Context
import java.io.File

/**
 * Reads the crash evidence captured by the diagnostic build:
 *  - crash-native.txt (native signal handler, written before death)
 *  - crash-report.txt (JVM uncaught-exception handler)
 * Returns null when neither exists. Not part of the product; this file
 * exists so a crashed build can be diagnosed without adb/logcat.
 */
object CrashReports {

    private val FILES = listOf("crash-native.txt", "crash-report.txt")

    fun lastCrash(context: Context): String? {
        val parts = FILES.mapNotNull { name ->
            val f = File(context.filesDir, name)
            if (!f.canRead() || f.length() == 0L) return@mapNotNull null
            buildString {
                appendLine("==== $name ====")
                runCatching { f.readText() }
                    .onSuccess { appendLine(it.take(12000)) }
                    .onFailure { appendLine("(unreadable: ${it.message})") }
            }
        }
        return parts.takeIf { it.isNotEmpty() }?.joinToString("\n")?.trim()
    }

    fun deleteAll(context: Context) {
        for (name in FILES) {
            runCatching { File(context.filesDir, name).delete() }
        }
    }
}
