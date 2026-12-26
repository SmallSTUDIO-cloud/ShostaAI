package ai.shosta.app

import android.app.Activity
import android.graphics.Typeface
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import ai.shosta.app.BuildConfig
import ai.shosta.app.util.CrashReports

/**
 * DIAGNOSTIC BUILD (002) ONLY.
 *
 * Emergency evidence viewer: shown automatically by [ShostaApplication] at
 * process start whenever a crash report exists. Plain framework Activity with
 * a dialog theme - no Compose, no Material, no model code - so it works in
 * situations where the normal UI is unreachable (every previous crash dialog
 * lived behind MainActivity.onCreate/setContent, which the crash bypassed).
 *
 * Buttons: Close (just dismisses) and Delete report (clears the evidence so
 * the next launch is clean).
 */
class CrashActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val report = runCatching { CrashReports.lastCrash(this) }.getOrNull()
            ?: "No crash report files found (the crash may have occurred before any was written)."
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val title = TextView(this).apply {
            text = "Shosta AI crash report\n${BuildConfig.VERSION_NAME} (vc ${BuildConfig.VERSION_CODE})"
            typeface = Typeface.DEFAULT_BOLD
            textSize = 13f
            setPadding(dp(4), dp(4), dp(4), dp(10))
        }
        val body = TextView(this).apply {
            text = report
            setTextIsSelectable(true)
            typeface = Typeface.MONOSPACE
            textSize = 11f
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        val scroll = ScrollView(this).apply { addView(body) }

        val close = Button(this).apply { text = "Close"; setOnClickListener { finish() } }
        val del = Button(this).apply { text = "Delete report"; setOnClickListener {
            CrashReports.deleteAll(this@CrashActivity); finish()
        } }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(del, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(close, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(16), dp(18), dp(12))
            addView(title)
            addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(row)
        }
        setContentView(col)
    }

    override fun onResume() {
        super.onResume()
        window.setLayout(
            (resources.displayMetrics.widthPixels * 0.94f).toInt(),
            (resources.displayMetrics.heightPixels * 0.78f).toInt(),
        )
    }
}
