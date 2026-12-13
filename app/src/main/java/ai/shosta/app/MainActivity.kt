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
    private val pickModelFile =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) modelVm.onModelFilePicked(uri)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Emergency diagnostic (002): crash-evidence display is handled by
        // ShostaApplication (CrashActivity) at process start - see
        // ShostaApplication.onCreate. Kept: breadcrumb for death-point bisection.
        ai.shosta.app.util.CrashReports.appendBreadcrumb(this, "activity onCreate: setContent next")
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