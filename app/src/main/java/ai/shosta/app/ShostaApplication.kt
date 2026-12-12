package ai.shosta.app

import android.app.Application
import android.util.Log
import ai.shosta.app.engine.LlamaEngine
import ai.shosta.app.util.CrashReports
import java.io.File
import java.io.FileOutputStream
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Shosta AI application entry point.
 *
 * Emergency diagnostic (Master Optimization 002 startup crash):
 * a default uncaught-exception handler is installed as early as possible.
 * It writes the exact Java/Kotlin crash report (thread + full stack trace)
 * to `files/crash-report.txt` before delegating to the system handler, so
 * the failing build can be diagnosed on a device that is not attached to a
 * debugger:
 *
 *   adb shell run-as ai.shosta.app cat files/crash-report.txt
 *
 * Native crashes (SIGSEGV / SIGABRT / SIGILL) are NOT catchable from the JVM;
 * those appear in `adb logcat -b crash` and in the system tombstones. The
 * presence of this handler does not change app behaviour in any other way -
 * the process still terminates exactly as before, and the system handler
 * still runs (logcat, tombstones, crash dialog) after the report is written.
 */
class ShostaApplication : Application() {

    override fun onCreate() {
        super.onCreate()
        CrashReports.appendBreadcrumb(this, "application onCreate: enter")
        // Emergency diagnostic (002): install the native crash capture before
        // any model work so a native abort during auto-load leaves a readable
        // file in filesDir (shown at the next launch). Best effort: if the
        // library is missing or broken, startup robustness paths below handle it.
        runCatching {
            LlamaEngine.initCrashCapture(File(filesDir, "crash-native.txt").absolutePath)
            CrashReports.appendBreadcrumb(this, "native crash capture installed (lib loaded)")
        }.onFailure {
            CrashReports.appendBreadcrumb(
                this,
                "initCrashCapture FAILED: ${it.javaClass.simpleName}: ${it.message}",
            )
        }
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            val report = buildReport(thread, throwable)
            runCatching {
                FileOutputStream(File(filesDir, "crash-report.txt"), false).use {
                    it.write(report.toByteArray())
                }
            }
            Log.e("ShostaCrash", report)
            if (previous != null) {
                previous.uncaughtException(thread, throwable)
            } else {
                Runtime.getRuntime().exit(10)
            }
        }
        CrashReports.appendBreadcrumb(this, "application onCreate: handlers installed")
    }

    private fun buildReport(thread: Thread, throwable: Throwable): String {
        val stack = StringWriter().use { sw ->
            throwable.printStackTrace(PrintWriter(sw))
            sw.toString()
        }
        return buildString {
            append("Shosta AI crash report\n")
            append("time: ")
                .append(SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date()))
                .append('\n')
            append("thread: ").append(thread.name).append('\n')
            append("exception: ").append(throwable.toString()).append("\n\n")
            append(stack)
        }
    }
}
