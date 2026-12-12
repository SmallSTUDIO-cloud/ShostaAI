package ai.shosta.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import ai.shosta.app.chat.ChatViewModel
import ai.shosta.app.ui.MainScreen
import ai.shosta.app.ui.theme.ShostaTheme
import ai.shosta.app.util.CrashReports
import ai.shosta.app.viewmodel.ModelManagerViewModel

class MainActivity : ComponentActivity() {

    private val modelVm: ModelManagerViewModel by viewModels()
    private val chatVm: ChatViewModel by viewModels()

    /** Folder picker for the shared model directory (Download/ShostaAI/Models). */
    private val pickFolder =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri != null) modelVm.onFolderPicked(uri)
        }

    /** Single-file picker for "Find Existing AI Brain" (post-reinstall reuse). */
    /** Diagnostic build: framework dialog with selectable crash report (pre-Compose). */
    private fun showLastCrashIfAny() {
        val ctx = this
        val report = runCatching { CrashReports.lastCrash(ctx) }.getOrNull() ?: return
        val scroll = android.widget.ScrollView(ctx).apply {
            addView(android.widget.TextView(ctx).apply {
                text = report
                setTextIsSelectable(true)
                typeface = android.graphics.Typeface.MONOSPACE
                textSize = 11f
                setPadding(28, 20, 28, 20)
            })
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("Last crash (diagnostic build)")
            .setView(scroll)
            .setPositiveButton("Close", null)
            .setNegativeButton("Delete report") { _, _ -> CrashReports.deleteAll(ctx) }
            .setCancelable(false)
            .show()
    }

    private val pickModelFile =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) modelVm.onModelFilePicked(uri)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Emergency diagnostic (002): if the previous run crashed, show the
        // captured report BEFORE anything else - non-Compose, so it works even
        // if the crash happens during first composition or native auto-load.
        showLastCrashIfAny()
        ai.shosta.app.util.CrashReports.appendBreadcrumb(this, "activity onCreate: pre-Compose done, setContent")
        enableEdgeToEdge()
        setContent {
            ShostaTheme {
                MainScreen(
                    modelVm = modelVm,
                    chatVm = chatVm,
                    onPickFolder = { pickFolder.launch(null) },
                    onPickModelFile = { pickModelFile.launch(arrayOf("*/*")) },
                    onLoadBrainNow = { modelVm.reloadModel() },
                )
            }
        }
    }
}