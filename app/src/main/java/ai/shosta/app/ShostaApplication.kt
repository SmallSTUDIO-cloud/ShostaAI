package ai.shosta.app

import android.app.Activity
import android.app.Application
import android.util.Log
import ai.shosta.app.util.CrashReports
import ai.shosta.app.BuildConfig
import java.io.File
import java.io.FileOutputStream
import java.io.PrintWriter
import java.io.StringWriter
import java.lang.ref.WeakReference
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import android.content.Intent
import android.os.Bundle

/**
 * Shosta AI application entry point.
 *
 * Emergency diagnostic (Master Optimization 002 startup crash). Design rules:
 *
 *  1. Evidence files: `files/crash-native.txt` (native signal handler in
 *     libshosta_ai.so) and `files/crash-report.txt` (JVM uncaught handler,
 *     below). Both survive process death.
 *  2. At process start, if any evidence exists, we launch [CrashActivity]
 *     (a plain framework Activity with a dialog theme, zero dependencies,
 *     no Compose) to display it. This happens BEFORE any other activity and
 *     covers every crash site that lives after Application.onCreate -
 *     including crashes inside activity/theme/Compose setup that happen
 *     before a normal dialog can be shown.
 *  3. The JVM uncaught-exception handler shows the report in an AlertDialog
 *     AT THE MOMENT OF THE CRASH (when an Activity exists), keeping the
 *     process alive until the user dismisses it, instead of the report
 *     vanishing into a crash-report.txt nobody can read.
 *
 * Native crashes (SIGSEGV/SIGILL/SIGABRT) never reach the JVM handler; they
 * are covered by the native signal handler + rule 2 at the next launch.
 */
class ShostaApplication : Application() {

    @Volatile private var currentActivity: WeakReference<Activity>? = null

    override fun onCreate() {
        super.onCreate()
        CrashReports.appendBreadcrumb(this, "application onCreate: enter")

        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                currentActivity = WeakReference(activity)
            }
            override fun onActivityResumed(activity: Activity) {
                currentActivity = WeakReference(activity)
            }
            override fun onActivityDestroyed(activity: Activity) {
                if (currentActivity?.get() === activity) currentActivity = null
            }
            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
        })

        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            val report = buildReport(thread, throwable)
            runCatching {
                FileOutputStream(File(filesDir, "crash-report.txt"), false).use {
                    it.write(report.toByteArray())
                }
            }
            Log.e("ShostaCrash", report)
            showCrashDialog(report, previous, thread, throwable)
        }
        CrashReports.appendBreadcrumb(this, "application onCreate: handlers installed")

        if (CrashReports.hasAny(this)) {
            CrashReports.appendBreadcrumb(this, "application onCreate: evidence found -> launching CrashActivity")
            val intent = Intent(this, CrashActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { startActivity(intent) }
                .onFailure {
                    CrashReports.appendBreadcrumb(this, "CrashActivity launch FAILED: ${it.javaClass.simpleName}: ${it.message}")
                }
        }
    }

    /**
     * Shows the report on screen right now, at the moment of the crash.
     * The crashing thread is kept alive until the user taps "Close app"
     * (main thread: the Looper is parked; background thread: it blocks).
     * If no Activity is alive or the dialog fails, falls back to the
     * previous behaviour: delegate to the platform handler (system crash
     * popup) - but the report file is already written by then.
     */
    private fun showCrashDialog(
        report: String,
        previous: Thread.UncaughtExceptionHandler?,
        thread: Thread,
        throwable: Throwable,
    ) {
        val activity = currentActivity?.get()
        if (activity == null) {
            if (previous != null) previous.uncaughtException(thread, throwable) else Runtime.getRuntime().exit(10)
            return
        }
        val isMainThread = android.os.Looper.myLooper() == android.os.Looper.getMainLooper()
        val presented = try {
            if (isMainThread) {
                presentDialog(activity, report) // inline; we are on the main Looper
            } else {
                activity.runOnUiThread { presentDialog(activity, report) }
                Thread.sleep(300_000L) // background thread only: park it, main Looper stays live
            }
            true
        } catch (t: Throwable) {
            false
        }

        if (!presented) {
            if (previous != null) previous.uncaughtException(thread, throwable)
            else Runtime.getRuntime().exit(10)
            return
        }
        if (isMainThread) {
            // Re-enter the message loop: renders and operates the dialog.
            // The crashing message is already behind us in the unwind; the
            // dialog's "Close app" button terminates the process via
            // Runtime.exit. NEVER park the main Looper with sleep() - that
            // freezes the splash and makes the dialog untappable.
            android.os.Looper.loop()
        }
    }

    private fun presentDialog(activity: Activity, report: String) {
        val scroll = android.widget.ScrollView(activity)
        scroll.addView(android.widget.TextView(activity).apply {
            text = report
            setTextIsSelectable(true)
            typeface = android.graphics.Typeface.MONOSPACE
            textSize = 10f
            setPadding(36, 24, 36, 24)
        })
        android.app.AlertDialog.Builder(activity)
            .setTitle("Shosta AI crashed - report (${BuildConfig.VERSION_NAME})")
            .setView(scroll)
            .setCancelable(false)
            .setPositiveButton("Close app") { _, _ ->
                Runtime.getRuntime().exit(10)
            }
            .show()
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
            append("build: ")
                .append(BuildConfig.VERSION_NAME)
                .append(" (vc ")
                .append(BuildConfig.VERSION_CODE)
                .append(")\n")
            append("thread: ").append(thread.name).append('\n')
            append("exception: ").append(throwable.toString()).append("\n\n")
            append(stack)
        }
    }
}
