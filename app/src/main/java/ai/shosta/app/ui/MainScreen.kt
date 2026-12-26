package ai.shosta.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ai.shosta.app.ModelConfig
import ai.shosta.app.R
import ai.shosta.app.chat.ChatViewModel
import ai.shosta.app.download.DownloadState
import ai.shosta.app.data.archive.TranscriptDb
import ai.shosta.app.ui.theme.StatusColors
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import ai.shosta.app.viewmodel.AppState
import ai.shosta.app.viewmodel.ModelManagerViewModel
import ai.shosta.app.viewmodel.ModelPhase

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen(
    modelVm: ModelManagerViewModel,
    chatVm: ChatViewModel,
    onPickFolder: () -> Unit,
    onPickModelFile: () -> Unit,
    onRequestSharedAccess: () -> Unit = {},
    onUseDiscoveredBrain: () -> Unit = {},
    onImportVoicePacks: () -> Unit = {},
) {
    val state by modelVm.state.asComposeState()
    val messages by chatVm.messages.asComposeState()
    val generating by chatVm.generating.asComposeState()
    val canContinue by chatVm.canContinue.asComposeState()
    val responseStyle by chatVm.responseStyle.asComposeState()
    val taskMode by chatVm.taskMode.asComposeState()
    val voiceState by chatVm.voiceState.asComposeState()
    val voiceInstallState by chatVm.voiceInstallState.asComposeState()
    val voiceTranscript by chatVm.voiceTranscript.asComposeState()
    val voiceImportState by chatVm.voiceImportState.asComposeState()

    // Refresh the "packs installed" flag once a background install completes.
    LaunchedEffect(voiceInstallState) {
        if (voiceInstallState is ai.shosta.app.voice.VoiceInstallState.Completed) {
            chatVm.refreshVoiceState()
        }
    }

    var setupDialogVisible by rememberSaveable { mutableStateOf(true) }
    var settingsVisible by rememberSaveable { mutableStateOf(false) }
    var clearConfirmVisible by rememberSaveable { mutableStateOf(false) }
    var personaVisible by rememberSaveable { mutableStateOf(false) }

    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    var sessions by remember { mutableStateOf<List<TranscriptDb.SealedSession>>(emptyList()) }
    LaunchedEffect(drawerState.isOpen) {
        // historySessions() suspends onto the IO dispatcher (SQLite).
        if (drawerState.isOpen) sessions = chatVm.historySessions()
    }
    val phase = state.phase

    ModalNavigationDrawer(
        drawerState = drawerState,
        drawerContent = {
            HistoryDrawerContent(
                sessions = sessions,
                onNewChat = {
                    scope.launch { drawerState.close() }
                    chatVm.startNewChat()
                },
                onOpenSession = { sealedMs ->
                    scope.launch { drawerState.close() }
                    chatVm.openHistorySession(sealedMs)
                },
            )
        },
    ) {
    Box(Modifier.fillMaxSize()) {
        Scaffold(
            topBar = {
                TopAppBar(
                    navigationIcon = {
                        IconButton(onClick = { scope.launch { drawerState.open() } }) {
                            Icon(
                                painter = painterResource(R.drawable.ic_menu),
                                contentDescription = "History",
                            )
                        }
                    },
                    title = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                painter = painterResource(R.drawable.ic_shosta_mark),
                                contentDescription = "Shosta AI",
                                modifier = Modifier.size(28.dp),
                            )
                            Spacer(Modifier.width(10.dp))
                            Text(
                                "Shosta AI",
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    },
                    actions = {
                        if (phase == ModelPhase.Ready && messages.isNotEmpty()) {
                            IconButton(onClick = { clearConfirmVisible = true }) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_delete),
                                    contentDescription = "Clear conversation",
                                )
                            }
                        }
                        IconButton(onClick = { settingsVisible = true }) {
                            Icon(
                                painter = painterResource(R.drawable.ic_settings),
                                contentDescription = "Settings",
                            )
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.surface,
                    ),
                )
            },
            bottomBar = {
                if (phase == ModelPhase.Ready) {
                    Column {
                        if (voiceState.status == ai.shosta.app.voice.VoiceController.Status.ERROR &&
                            voiceState.message != null
                        ) {
                            Surface(
                                color = MaterialTheme.colorScheme.errorContainer,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(
                                    Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        voiceState.message.orEmpty(),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onErrorContainer,
                                        modifier = Modifier.weight(1f),
                                    )
                                    TextButton(onClick = {
                                        chatVm.clearVoiceError()
                                        settingsVisible = true
                                    }) { Text("Settings", color = MaterialTheme.colorScheme.onErrorContainer) }
                                    TextButton(onClick = { chatVm.clearVoiceError() }) {
                                        Text("Dismiss", color = MaterialTheme.colorScheme.onErrorContainer)
                                    }
                                }
                            }
                        }
                        InputBar(
                        generating = generating,
                        onSend = { chatVm.send(it) },
                        onStop = { chatVm.stop() },
                        canContinue = canContinue,
                        onContinueTask = { chatVm.continueTask() },
                        personaLabel = ai.shosta.app.data.memory.Persona.label(responseStyle, taskMode),
                        onOpenPersona = { personaVisible = true },
                        voiceState = voiceState,
                        voiceInstallState = voiceInstallState,
                        onVoiceToggle = { chatVm.voiceStartStop() },
                        onVoiceStop = { chatVm.voiceStopAndTranscribe() },
                        transcript = voiceTranscript,
                        onTranscriptConsumed = { chatVm.consumeVoiceTranscript() },
                    )
                    }
                }
            },
        ) { padding ->
            Column(
                Modifier
                    .padding(padding)
                    .fillMaxSize(),
            ) {
                StatusStrip(state)
                HorizontalDivider()
                when (phase) {
                    ModelPhase.Ready -> ChatArea(
                        messages,
                        generating,
                        Modifier.weight(1f),
                        speakState = voiceState,
                        onSpeak = { chatVm.speakText(it) },
                        onStopSpeaking = { chatVm.stopSpeaking() },
                    )
                    else -> ModelGatePanel(
                        state,
                        onOneTapInstall = { modelVm.startOneTapInstall() },
                        onPickFolder = onPickFolder,
                        onPickModelFile = onPickModelFile,
                        onUseDiscoveredBrain = onUseDiscoveredBrain,
                        onRequestSharedAccess = onRequestSharedAccess,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }

        // ------------------------------------------------ overlays -------
        if (phase == ModelPhase.NotInstalled && setupDialogVisible &&
            state.download is DownloadState.Idle &&
            state.registered == null
        ) {
            // Refresh the free-space readout on every composition of this
            // overlay - remember {} froze it at first composition, so the
            // "need X GB free" hint went stale after a partial download.
            val availableStorage = modelVm.availableStorageBytes()
            val isWifi = modelVm.isWifiConnected()
            ModelSetupDialog(
                availableStorageBytes = availableStorage,
                isWifi = isWifi,
                permissionLost = state.permissionLost,
                onDownload = {
                    setupDialogVisible = false
                    modelVm.startOneTapInstall()
                },
                onNotNow = { setupDialogVisible = false },
                onFindExisting = {
                    setupDialogVisible = false
                    onPickModelFile()
                },
            )
        }

        if (phase == ModelPhase.Downloading) {
            DownloadSheet(
                state = state,
                onPause = { modelVm.pauseDownload() },
                onResume = { modelVm.resumeDownload() },
                onCancel = { modelVm.cancelDownload() },
                onRetry = { modelVm.retryDownload() },
            )
        }

        if (phase == ModelPhase.Loading || phase == ModelPhase.Verifying) {
            LoadingOverlay(state)
        }

        if (phase is ModelPhase.Error) {
            ErrorDialog(
                message = phase.message,
                onRetry = { modelVm.retryOrReload() },
                onDismiss = { modelVm.dismissError() },
            )
        }


        if (personaVisible) {
            PersonaSheet(
                style = responseStyle,
                mode = taskMode,
                onSelectStyle = { chatVm.setResponseStyle(it) },
                onSelectMode = { chatVm.setTaskMode(it) },
                onDismiss = { personaVisible = false },
            )
        }

        if (settingsVisible) {
            SettingsSheet(
                vm = modelVm,
                chatVm = chatVm,
                onDismiss = { settingsVisible = false },
                onPickFolder = onPickFolder,
                onPickModelFile = onPickModelFile,
                voiceState = voiceState,
                voiceInstallState = voiceInstallState,
                voiceImportState = voiceImportState,
                onImportVoicePacks = onImportVoicePacks,
            )
        }

        if (clearConfirmVisible) {
            androidx.compose.ui.window.Dialog(onDismissRequest = { clearConfirmVisible = false }) {
                Surface(shape = RoundedCornerShape(24.dp)) {
                    Column(
                        Modifier
                            .padding(24.dp)
                            .width(300.dp),
                    ) {
                        Text("Clear conversation?", style = MaterialTheme.typography.titleLarge)
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "Starts a fresh chat. Archived copies stay on this phone and show up in History. The model stays loaded and ready.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(14.dp))
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End,
                        ) {
                            TextButton(onClick = { clearConfirmVisible = false }) { Text("Cancel") }
                            Spacer(Modifier.width(8.dp))
                            TextButton(onClick = {
                                clearConfirmVisible = false
                                chatVm.clearConversation()
                            }) { Text("Clear", color = MaterialTheme.colorScheme.error) }
                        }
                    }
                }
            }
        }
    }
}
}

// -----------------------------------------------------------------------
// Status strip: the six model states, always visible.
// -----------------------------------------------------------------------
@Composable
private fun StatusStrip(state: AppState) {
    val downloadPct = when (val d = state.download) {
        is DownloadState.Running ->
            " ${(d.doneBytes * 100 / ModelConfig.SIZE_BYTES).toInt()}%"
        is DownloadState.Paused ->
            " ${(d.doneBytes * 100 / ModelConfig.SIZE_BYTES).toInt()}% (paused)"
        else -> ""
    }
    val loadPct =
        if (state.loadProgress > 0f) " ${((state.loadProgress * 100).toInt()).coerceIn(0, 100)}%" else ""

    val (dotColor, label) = when (val p = state.phase) {
        ModelPhase.NotInstalled ->
            StatusColors.NotInstalled to
                (if (state.permissionLost) "Model access lost - find it again"
                 else "Brain not installed")
        ModelPhase.Downloading -> StatusColors.Downloading to "Downloading brain…$downloadPct"
        ModelPhase.Verifying -> StatusColors.Verifying to "Verifying model…"
        ModelPhase.Loading -> StatusColors.Loading to "Loading brain…$loadPct"
        ModelPhase.Ready -> StatusColors.Ready to "Ready · ${ModelConfig.DISPLAY_NAME}"
        is ModelPhase.Error -> StatusColors.Error to "Model error"
    }

    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(9.dp)
                .clip(CircleShape)
                .background(dotColor),
        )
        Spacer(Modifier.width(8.dp))
        Text(
            label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

// -----------------------------------------------------------------------
// Gate panel shown whenever the model is not Ready.
// -----------------------------------------------------------------------
@Composable
private fun ModelGatePanel(
    state: AppState,
    onOneTapInstall: () -> Unit,
    onPickFolder: () -> Unit,
    onPickModelFile: () -> Unit,
    onUseDiscoveredBrain: () -> Unit,
    onRequestSharedAccess: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier
            .fillMaxWidth()
            .padding(28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(
            painter = painterResource(R.drawable.ic_shosta_mark),
            contentDescription = "Shosta AI logo",
            modifier = Modifier.size(88.dp),
        )
        Spacer(Modifier.height(18.dp))
        Text(
            when (state.phase) {
                is ModelPhase.Error -> "Model error"
                ModelPhase.NotInstalled -> "Set up your AI brain"
                else -> "Preparing Shosta AI…"
            },
            style = MaterialTheme.typography.headlineSmall,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(10.dp))
        Text(
            when (state.phase) {
                is ModelPhase.Error ->
                    "Something went wrong. The model is NOT ready - check the error details and retry."
                ModelPhase.NotInstalled ->
                    "Shosta AI runs ${ModelConfig.DISPLAY_NAME} entirely on this device. " +
                        "Install the brain once (~${String.format("%.2f", ModelConfig.APPROX_SIZE_GB)} GB), " +
                        "then chat with it forever - offline."
                else -> "This usually takes a moment."
            },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(26.dp))
        Button(onClick = onOneTapInstall) {
            Text(if (state.phase == ModelPhase.NotInstalled) "Set Up AI Brain" else "Retry Setup")
        }
        Spacer(Modifier.height(2.dp))
        TextButton(onClick = onPickFolder) {
            Text(
                "Advanced: choose a shared folder (survives uninstall)",
                style = MaterialTheme.typography.labelSmall,
            )
        }
        Spacer(Modifier.height(6.dp))
        TextButton(onClick = onPickModelFile) {
            Icon(
                painter = painterResource(R.drawable.ic_folder_search),
                contentDescription = null,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(8.dp))
            Text("Find Existing AI Brain")
        }
        if (state.permissionLost) {
            Spacer(Modifier.height(10.dp))
            if (state.sharedAccessBlocked) {
                Text(
                    "Android blocks apps from shared storage until access is granted. " +
                        "If your files live in the shared “Shosta AI” folder, they are likely " +
                        "still on this device - Android just will not open them until access is " +
                        "granted again. Otherwise this is why the download is needed again.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(6.dp))
                OutlinedButton(onClick = onRequestSharedAccess) {
                    Text("Allow “All files access” (opens Settings)")
                }
                Spacer(Modifier.height(6.dp))
            }
            if (state.discoveredBrainLabel != null) {
                Text(
                    "A complete brain was found on this device:\n${state.discoveredBrainLabel}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(6.dp))
                Button(onClick = onUseDiscoveredBrain) {
                    Text("Use this copy")
                }
                Spacer(Modifier.height(4.dp))
            }
            Text(
                "Or use \u201CFind Existing AI Brain\u201D to reconnect your own file " +
                    "without downloading again.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
                textAlign = TextAlign.Center,
            )
        }
        Spacer(Modifier.height(30.dp))
        Text(
            "100% offline after setup · no account · nothing leaves your device",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
            textAlign = TextAlign.Center,
        )
    }
}