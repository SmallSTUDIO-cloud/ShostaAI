package ai.shosta.app.util

import android.content.Context
import java.io.File

/**
 * Crash evidence captured by the diagnostic build:
 *  - crash-native.txt (native signal handler, written before death)
 *  - crash-report.txt (JVM uncaught-exception handler)
 *  - breadcrumb.txt   (startup progress log, appended at each step - survives
 *                      even a SIGKILL, which no handler can catch)
 * Returns null when none exist. Diagnostic-only, not part of the product.
 */
object CrashReports {

    private val FILES = listOf("crash-native.txt", "crash-report.txt", "breadcrumb.txt")

    fun hasAny(context: Context): Boolean =
        FILES.any { File(context.filesDir, it).isFile }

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

    fun appendBreadcrumb(context: Context, line: String) {
        runCatching {
            val f = File(context.filesDir, "breadcrumb.txt")
            f.appendText("${System.currentTimeMillis()} $line\n")
            // Keep the file bounded.
            if (f.length() > 16384) {
                f.writeText(f.readText().takeLast(8192))
            }
        }
    }

    fun clearBreadcrumb(context: Context) {
        runCatching { File(context.filesDir, "breadcrumb.txt").delete() }
    }

    fun deleteAll(context: Context) {
        for (name in FILES) {
            runCatching { File(context.filesDir, name).delete() }
        }
    }
}
