package ai.shosta.app.ui

import ai.shosta.app.ModelConfig
import ai.shosta.app.chat.ChatViewModel
import ai.shosta.app.download.humanBytes
import ai.shosta.app.viewmodel.ModelManagerViewModel
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Slider
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import android.content.Intent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/**
 * The "small settings menu": inference tuning (context length, threads,
 * thinking), a live-ish diagnostics readout, and model management.
 *
 * Inference settings persist and take effect on the next model load; the
 * memory/stats readout reflects the model currently resident in memory.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsSheet(
    vm: ModelManagerViewModel,
    chatVm: ChatViewModel,
    onDismiss: () -> Unit,
    onPickFolder: () -> Unit,
    onPickModelFile: () -> Unit,
    voiceState: ai.shosta.app.voice.VoiceController.UiState,
    voiceInstallState: ai.shosta.app.voice.VoiceInstallState,
    voiceImportState: ai.shosta.app.voice.VoiceImportState = ai.shosta.app.voice.VoiceImportState.Idle,
    onImportVoicePacks: () -> Unit = {},
) {
    val state by vm.state.asComposeState()
    val settings by vm.settings.asComposeState()
    val generating by chatVm.generating.asComposeState()
    val benchRunning by chatVm.benchmarkRunning.asComposeState()
    val benchReport by chatVm.benchmarkReport.asComposeState()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val context = LocalContext.current

    // Diagnostics are computed when the sheet opens (and on demand).
    var diagNonce by rememberSaveable { mutableStateOf(0) }
    val diagnostics = remember(diagNonce, state.isModelLoaded) {
        buildString {
            if (state.isModelLoaded) {
                appendLine(vm.memoryText())
                appendLine()
                appendLine(chatVm.autoContextText())
                appendLine()
                appendLine(vm.generationStatsText())
                appendLine()
                appendLine("Model load time: ${vm.loadTimeText()}")
                appendLine("Temperature: ${vm.temperatureText()}")
                appendLine("Battery: ${vm.batteryText()}")
                appendLine("CPU: ${vm.cpuText()}")
                appendLine(vm.archiveText())
            } else {
                appendLine("No model resident in memory.")
            }
            appendLine()
            append(vm.deviceCapabilityText())
        }.trim()
    }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp)
                .padding(bottom = 28.dp),
        ) {
            Text("Settings", style = MaterialTheme.typography.headlineSmall)
            Text(
                "Inference changes apply on the next model load.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(16.dp))

            // ------------------------------------------------ inference --
            SettingsSection("Inference")

            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Auto-optimize context (recommended)", fontWeight = FontWeight.Medium)
                    Text(
                        "Shosta AI checks free RAM every 20 s and stretches the working context toward the " +
                            "model's allocation when there is headroom - and tightens it when apps need the RAM. " +
                            "The KV cache is allocated once at model load (6k on 4 GB phones, 12k on ~6 GB, up to " +
                            "32k on 8 GB+). Applies live; never shrinks below 2048 tokens mid-session.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = settings.autoContext,
                    onCheckedChange = { vm.setAutoContext(it) },
                )
            }
            Spacer(Modifier.height(12.dp))
            val pickRange = remember { runCatching { vm.contextPickRange() }.getOrDefault(512..6144) }
            val pickMin = pickRange.first.toFloat()
            val pickMax = pickRange.last.toFloat()
            val pickSteps = ((pickRange.last - pickRange.first) / 256 - 1).coerceAtLeast(1)
            if (settings.autoContext) {
                Text("Context ceiling: ${settings.nCtx} tokens", fontWeight = FontWeight.Medium)
            } else {
                Text("Context length: ${settings.nCtx} tokens (manual)", fontWeight = FontWeight.Medium)
            }
            var ctxDrag by rememberSaveable(settings.nCtx) { mutableFloatStateOf(settings.nCtx.toFloat().coerceIn(pickMin, pickMax)) }
            Slider(
                value = ctxDrag,
                onValueChange = { ctxDrag = it },
                onValueChangeFinished = { vm.setContextLength(ctxDrag.toInt()) },
                valueRange = pickMin..pickMax,
                steps = pickSteps,
            )
            Text(
                "Adaptive allocation: 6144 tokens on 4 GB phones, 12288 on ~6 GB, up to 32768 on " +
                    "8 GB+ devices (pick any value from 4096 to 32768). The KV cache costs ~56 KB per " +
                    "token and is chosen at model load; with Auto on, the slider is a ceiling the " +
                    "manager may not exceed, and the working window flexes freely below it. With Auto " +
                    "off, the value applies exactly and changes take effect on the next model load. " +
                    "Measurements on your device, not promises.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(12.dp))

            Text("Threads: ${settings.nThreads}", fontWeight = FontWeight.Medium)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (v in 1..8) {
                    TextButton(
                        onClick = { vm.setThreads(v) },
                        enabled = v != settings.nThreads,
                        modifier = Modifier.weight(1f),
                    ) { Text(v.toString()) }
                }
            }
            Text(
                "More threads can be much slower on big.LITTLE chips. Measured by testers: " +
                    "M02s (SD450) - 2.5 tok/s at 8T vs 1.57 at 4T; Galaxy M21 - 4.0 tok/s at " +
                    "4T vs 0.22 tok/s at 8T. A/B with the in-app benchmark (applies on next " +
                    "model load); keep the setting that measures best on YOUR chip.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(12.dp))

            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("KV cache q8_0 (experimental)", fontWeight = FontWeight.Medium)
                    Text(
                        "Quantizes the attention cache (K and V) and roughly halves KV memory. " +
                            "Speed is unmeasured on your device class - if anything feels slower, " +
                            "turn this off. Changes apply on the next model load.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = settings.kvCacheQ8,
                    onCheckedChange = { vm.setKvCacheQ8(it) },
                )
            }
            Spacer(Modifier.height(12.dp))

            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Thinking mode", fontWeight = FontWeight.Medium)
                    Text(
                        "The model emits its reasoning before the answer - slower but more " +
                            "thorough. Output never leaves the device either way.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = settings.enableThinking,
                    onCheckedChange = { vm.setEnableThinking(it) },
                )
            }
            Spacer(Modifier.height(18.dp))

            // -------------------------------------------------- model ----
            SettingsSection("Model")
            InfoRow("Model", ModelConfig.DISPLAY_NAME)
            InfoRow("File", ModelConfig.SAVE_FILE_NAME)
            InfoRow("Download size", "~${String.format("%.2f", ModelConfig.APPROX_SIZE_GB)} GB")
            val location = remember(diagNonce) { vm.storageLocationText() }
            InfoRow("Stored in", location)
            val free = remember(diagNonce) { vm.availableStorageBytes() }
            if (free >= 0) InfoRow("Free storage", humanBytes(free))
            if (state.sharedAccessBlocked) {
                Spacer(Modifier.height(4.dp))
                Text(
                    "Shared “Shosta AI” folder unavailable: Android blocks apps from shared " +
                        "storage unless you grant “All files access”. Granting it lets the app " +
                        "keep the brain and voice packs across uninstall/reinstall — otherwise " +
                        "it uses app-private storage and re-downloads are needed after reinstall.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
                Spacer(Modifier.height(2.dp))
                TextButton(onClick = {
                    runCatching {
                        context.startActivity(
                            Intent(
                                android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                android.net.Uri.parse("package:${context.packageName}"),
                            ),
                        )
                    }
                }) { Text("Grant “All files access” (opens Settings)") }
            }
            Spacer(Modifier.height(6.dp))

            TextButton(onClick = onPickModelFile) {
                Icon(
                    painter = painterResource(ai.shosta.app.R.drawable.ic_folder_search),
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text("Find / re-register existing brain")
            }
            TextButton(onClick = onPickFolder) {
                Icon(
                    painter = painterResource(ai.shosta.app.R.drawable.ic_refresh),
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text("Change storage folder")
            }
            if (state.isModelLoaded) {
                TextButton(onClick = {
                    onDismiss()
                    vm.reloadModel() // frees native memory, then reloads
                }) {
                    Text("Free memory (unload + reload)", color = MaterialTheme.colorScheme.error)
                }
            }
            Spacer(Modifier.height(14.dp))

            // ---------------------------------------------- conversation -
            SettingsSection("Conversation")
            Text(
                "Closing or clearing a chat seals it into the local archive - never deletes it. " +
                    "This brings the most recent closed chat back as the live transcript.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            TextButton(
                onClick = {
                    onDismiss()
                    chatVm.restoreArchivedChat()
                },
                enabled = !generating,
            ) { Text("Restore previous closed chat") }
            Spacer(Modifier.height(10.dp))

            // ------------------------------------------------------ voice -
            SettingsSection("Voice")
            Text(
                "Bangla + English offline speech — recognition and synthesis run " +
                    "entirely on this phone. Audio never leaves the device.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(8.dp))
            Text("Voice language", fontWeight = FontWeight.Medium)
            Spacer(Modifier.height(4.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = voiceState.language == ai.shosta.app.voice.VoicePacks.LANG_BN,
                    onClick = { chatVm.setVoiceLanguage(ai.shosta.app.voice.VoicePacks.LANG_BN) },
                    label = { Text("বাংলা") },
                )
                FilterChip(
                    selected = voiceState.language == ai.shosta.app.voice.VoicePacks.LANG_EN,
                    onClick = { chatVm.setVoiceLanguage(ai.shosta.app.voice.VoicePacks.LANG_EN) },
                    label = { Text("English") },
                )
            }
            Spacer(Modifier.height(12.dp))
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Speak replies aloud", fontWeight = FontWeight.Medium)
                    Text(
                        "Each finished answer is read out in the selected voice.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = voiceState.speakReplies,
                    onCheckedChange = { chatVm.setSpeakReplies(it) },
                )
            }
            Spacer(Modifier.height(12.dp))
            when (val install = voiceInstallState) {
                is ai.shosta.app.voice.VoiceInstallState.Running -> {
                    InfoRow("Downloading", "${install.packIndex + 1}/${install.packCount} · ${install.packTitle}")
                    LinearProgressIndicatorCompat(install.fraction)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "${ai.shosta.app.download.humanBytes(install.bytesReceived)} of ${ai.shosta.app.download.humanBytes(install.bytesTotal)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    TextButton(onClick = { chatVm.cancelVoiceInstall() }) { Text("Cancel download") }
                }
                is ai.shosta.app.voice.VoiceInstallState.Completed -> {
                    InfoRow("Voice packs", "Installed")
                    TextButton(onClick = { chatVm.uninstallVoicePacks() }) {
                        Text("Remove voice packs", color = MaterialTheme.colorScheme.error)
                    }
                }
                is ai.shosta.app.voice.VoiceInstallState.Error -> {
                    InfoRow("Voice packs", "Download failed")
                    Text(
                        install.message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    TextButton(onClick = { chatVm.installVoicePacks() }) { Text("Retry") }
                }
                ai.shosta.app.voice.VoiceInstallState.Idle -> {
                    if (voiceState.packsInstalled) {
                        InfoRow("Voice packs", "Installed for this language")
                        TextButton(onClick = { chatVm.uninstallVoicePacks() }) {
                            Text("Remove voice packs", color = MaterialTheme.colorScheme.error)
                        }
                    } else {
                        InfoRow("Voice packs", "Not installed")
                        Text(
                            "One-time download, ~${ai.shosta.app.download.humanBytes(ai.shosta.app.voice.VoicePacks.TOTAL_BYTES)}. Wi-Fi recommended.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Button(onClick = { chatVm.installVoicePacks() }) {
                            Text("Download voice packs")
                        }
                    }
                }
            }
            // SAF restore: reuse packs already on this device (e.g. the shared
            // Shosta AI folder) without a re-download. Works with All files
            // access OFF — the picker grants its own scoped permission.
            TextButton(onClick = onImportVoicePacks) {
                Text("Restore voice packs from folder")
            }
            Text(
                "Brings back packs saved in a folder on this device — no re-download. " +
                    "Pick the “Shosta AI” folder (or its voice/ subfolder).",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            when (val imp = voiceImportState) {
                is ai.shosta.app.voice.VoiceImportState.Running -> {
                    Spacer(Modifier.height(4.dp))
                    InfoRow(
                        "Restoring",
                        if (imp.packTitle.isBlank()) "Reading folder…"
                        else "${imp.packIndex + 1}/${imp.packCount} · ${imp.packTitle}",
                    )
                }
                is ai.shosta.app.voice.VoiceImportState.Completed -> {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "Restored ${imp.imported.size} pack(s) · already present ${imp.alreadyPresent.size}." +
                            if (imp.failed.isNotEmpty()) {
                                " Not found or unreadable: ${imp.failed.joinToString()} - press Retry or download normally."
                            } else {
                                ""
                            },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (imp.failed.isNotEmpty()) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.primary
                        },
                    )
                }
                is ai.shosta.app.voice.VoiceImportState.Error -> {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        imp.message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                ai.shosta.app.voice.VoiceImportState.Idle -> Unit
            }
            Spacer(Modifier.height(10.dp))

            // ------------------------------------------------ diagnostic -
            SettingsSection("Diagnostics")
            Surface2 {
                Text(
                    diagnostics,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            TextButton(
                onClick = { diagNonce++ },
                enabled = state.isModelLoaded,
            ) { Text("Refresh readout") }
            // No PC/ADB required: the full diagnostic readout goes through the
            // standard Android share sheet (e-mail, files, messaging, ...).
            TextButton(
                onClick = {
                    val body = buildString {
                        appendLine("Shosta AI diagnostics - ${java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(java.util.Date())}")
                        appendLine()
                        appendLine(diagnostics)
                        benchReport?.let {
                            appendLine()
                            appendLine(it)
                        }
                        appendLine()
                        append(vm.systemInfoText())
                    }
                    val sendIntent = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_SUBJECT, "Shosta AI diagnostics")
                        putExtra(Intent.EXTRA_TEXT, body)
                    }
                    context.startActivity(Intent.createChooser(sendIntent, "Export diagnostics"))
                },
            ) { Text("Export diagnostics (no ADB needed)") }
            // Directive Phase 8: in-app benchmark (fixed offline prompt suite,
            // clears engine KV state, chat text is untouched).
            TextButton(
                onClick = { chatVm.runBenchmark() },
                enabled = !benchRunning && state.isModelLoaded,
            ) { Text(if (benchRunning) "Benchmark running..." else "Run in-app benchmark") }
            benchReport?.let { report ->
                Surface2 {
                    Text(
                        report,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            val sysInfo = remember(diagNonce) { vm.systemInfoText() }
            Text(
                sysInfo,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
            )
            Spacer(Modifier.height(18.dp))

            // ------------------------------------------------- privacy ---
            SettingsSection("Privacy")
            Text(
                "Offline-first: no account, no analytics, no ads, no cloud. The network " +
                    "permission exists only to download the model file. Once installed, " +
                    "chatting works in airplane mode and nothing you type ever leaves " +
                    "this device.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(22.dp))
            Button(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) { Text("Done") }
        }
    }
}

@Composable
private fun Surface2(content: @Composable () -> Unit) {
    androidx.compose.material3.Surface(
        tonalElevation = 2.dp,
        shape = androidx.compose.foundation.shape.RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(12.dp)) { content() }
    }
}

@Composable
private fun SettingsSection(title: String) {
    Text(
        title,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(bottom = 8.dp),
    )
}

@Composable
private fun InfoRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
        Text(
            label,
            Modifier.width(120.dp),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            value,
            Modifier.weight(1f),
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Medium,
        )
    }
}

@Composable
private fun LinearProgressIndicatorCompat(fraction: Float) {
    androidx.compose.material3.LinearProgressIndicator(
        progress = { fraction.coerceIn(0f, 1f) },
        modifier = Modifier.fillMaxWidth(),
    )
}
