package ai.shosta.app

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import ai.shosta.app.chat.ChatViewModel
import ai.shosta.app.ui.MainScreen
import ai.shosta.app.ui.theme.ShostaTheme
import ai.shosta.app.ui.theme.themeModeFromPref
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

    /** Folder picker for restoring voice packs from the shared Shosta AI folder (SAF). */
    private val pickVoiceRestoreTree =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri != null) chatVm.importVoicePacksFromTree(uri)
        }

    /**
     * Android 13+ requires a runtime grant for POST_NOTIFICATIONS. Without
     * it the foreground service still keeps generation running in the
     * background, but the ongoing "Generating answer…" notification is
     * invisible - the only signal the user has that work continues with
     * the screen off. Asked once at startup; declining is safe.
     */
    private val requestNotificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { /* user's choice is final */ }

    /**
     * Open the system settings page for "All files access" (API 30+).
     * Only reached from the recovery UI, only on explicit user tap — the app
     * never opens it by itself and works fine without the grant.
     */
    private val manageAllFilesAccessIntent by lazy {
        android.content.Intent(
            android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
            android.net.Uri.parse("package:$packageName"),
        )
    }

    override fun onResume() {
        super.onResume()
        // Returning from the "All files access" settings page (or from anywhere
        // else): re-probe so the recovery UI reflects the new grant immediately.
        modelVm.reprobeSharedAccess()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Crash evidence display lives in ShostaApplication (CrashActivity),
        // which runs before any Activity and only when a previous crash left
        // evidence. Zero effect in normal operation.
        enableEdgeToEdge()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestNotificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        val themeMode = themeModeFromPref(
            getSharedPreferences("shosta_settings", android.content.Context.MODE_PRIVATE)
                .getString("theme_mode", "system"),
        )
        setContent {
            ShostaTheme(mode = themeMode) {
                MainScreen(
                    modelVm = modelVm,
                    chatVm = chatVm,
                    onPickFolder = { pickFolder.launch(null) },
                    onPickModelFile = { pickModelFile.launch(arrayOf("*/*")) },
                    onRequestSharedAccess = {
                        // API < 30: no setting to open; the button simply hides there.
                        runCatching { startActivity(manageAllFilesAccessIntent) }
                    },
                    onUseDiscoveredBrain = { modelVm.useDiscoveredBrain() },
                    onImportVoicePacks = { pickVoiceRestoreTree.launch(null) },
                )
            }
        }
    }
}