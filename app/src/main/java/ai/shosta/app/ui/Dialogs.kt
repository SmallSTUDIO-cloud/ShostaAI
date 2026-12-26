package ai.shosta.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import ai.shosta.app.ModelConfig
import ai.shosta.app.download.humanBytes
import ai.shosta.app.ui.theme.StatusColors
import ai.shosta.app.viewmodel.AppState
import ai.shosta.app.viewmodel.ModelPhase

/**
 * First-launch setup dialog. Copy is fixed by the product spec:
 * title "Your AI brain is not installed yet." / description
 * "Download the Shosta AI brain to use Shosta AI offline."
 */
@Composable
fun ModelSetupDialog(
    availableStorageBytes: Long,
    isWifi: Boolean,
    permissionLost: Boolean,
    onDownload: () -> Unit,
    onNotNow: () -> Unit,
    onFindExisting: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onNotNow,
        title = { Text("Your AI brain is not installed yet.") },
        text = {
            Column {
                Text("Download the Shosta AI brain to use Shosta AI offline.")
                Spacer(Modifier.height(12.dp))
                InfoLine("Model", ModelConfig.MODEL_NAME + " (text-only GGUF)")
                InfoLine("Quantization", ModelConfig.QUANTIZATION)
                InfoLine(
                    "Download size",
                    "~${String.format("%.2f", ModelConfig.APPROX_SIZE_GB)} GB " +
                        "(${ModelConfig.SIZE_BYTES} bytes)"
                )
                if (availableStorageBytes > 0) {
                    InfoLine("Available storage", humanBytes(availableStorageBytes))
                }
                InfoLine("Saved to", "app-managed storage on this device\n(Data & cache, removed on uninstall)")
                Spacer(Modifier.height(8.dp))
                if (isWifi) {
                    Text(
                        "Wi-Fi recommended - this is a large one-time download.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    Text(
                        "You do not appear to be on Wi-Fi. This is a large download - " +
                            "connecting to Wi-Fi is strongly recommended.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                if (permissionLost) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "A previously downloaded model may still be on this device. " +
                            "Use \"Find Existing AI Brain\" to reconnect it instead of downloading again.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    "The brain is kept in app-managed storage, so it is removed on uninstall. " +
                        "To keep it across reinstalls, pick an existing file in shared storage with " +
                        "\"Find Existing AI Brain\" instead of downloading.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            Button(onClick = onDownload) { Text("Download AI Brain") }
        },
        dismissButton = {
            Row {
                TextButton(onClick = onFindExisting) { Text("Find Existing AI Brain") }
                TextButton(onClick = onNotNow) { Text("Not Now") }
            }
        },
    )
}

@Composable
fun InfoLine(label: String, value: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.width(12.dp))
        Text(
            value,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
        )
    }
}

/** Shown while verifying (SHA-256 over ~1.3 GB) or loading the model. */
@Composable
fun LoadingOverlay(state: AppState) {
    val verifying = state.phase == ModelPhase.Verifying
    Box(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.94f))
            .pointerInput(Unit) {
                // Swallow all taps: no interaction during verify/load.
                detectTapGestures { }
            },
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            CircularProgressIndicator(
                progress = {
                    if (verifying) 0f else state.loadProgress
                },
                modifier = Modifier.size(56.dp),
            )
            Spacer(Modifier.height(20.dp))
            Text(
                if (verifying) "Verifying model…" else "Loading brain…",
                style = MaterialTheme.typography.titleMedium,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                if (verifying) {
                    "Checking SHA-256 of ${ModelConfig.DISPLAY_NAME}\n(this takes up to a minute on budget phones)"
                } else {
                    "${ModelConfig.DISPLAY_NAME}\n" +
                        (if (state.loadProgress > 0f) "${(state.loadProgress * 100).toInt()}%" else "memory-mapping the brain…")
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
fun ErrorDialog(
    message: String,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Model error", color = StatusColors.Error) },
        text = {
            Column {
                Text(message, style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(8.dp))
                HorizontalDivider()
                Spacer(Modifier.height(8.dp))
                Text(
                    "Shosta AI never reports the model as ready when loading failed. " +
                        "Fix the issue above, then retry.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = { Button(onClick = onRetry) { Text("Retry") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Dismiss") } },
    )
}