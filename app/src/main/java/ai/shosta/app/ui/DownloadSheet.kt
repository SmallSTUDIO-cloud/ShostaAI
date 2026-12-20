package ai.shosta.app.ui

import ai.shosta.app.ModelConfig
import ai.shosta.app.download.DownloadState
import ai.shosta.app.download.formatEta
import ai.shosta.app.download.formatSpeed
import ai.shosta.app.download.humanBytes
import ai.shosta.app.viewmodel.AppState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

/**
 * Download progress sheet: percent, MB, speed, ETA, pause/resume/cancel/retry.
 *
 * Not dismissible by swipe or outside tap - the user must choose pause or
 * cancel. The partial file always stays in the user's folder, so pausing
 * (or even killing the app) never wastes the bytes already transferred.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DownloadSheet(
    state: AppState,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onCancel: () -> Unit,
    onRetry: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = { /* deliberate: not dismissible */ },
        sheetState = sheetState,
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 24.dp)
                .padding(bottom = 24.dp),
        ) {
            Text(
                "Downloading AI brain",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                ModelConfig.DISPLAY_NAME,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(18.dp))

            when (val d = state.download) {
                is DownloadState.Running -> {
                    val pct = if (d.totalBytes > 0)
                        (d.doneBytes * 100f / d.totalBytes).coerceIn(0f, 100f)
                    else 0f
                    LinearProgressIndicator(
                        progress = { if (d.totalBytes > 0) pct / 100f else 0f },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(14.dp))
                    StatRow(
                        "Progress",
                        "${pct.toInt()}%  ·  ${humanBytes(d.doneBytes)} / " +
                            (if (d.totalBytes > 0) humanBytes(d.totalBytes)
                             else "~${String.format("%.2f", ModelConfig.APPROX_SIZE_GB)} GB"),
                    )
                    StatRow("Speed", formatSpeed(d.speedBps))
                    StatRow("Remaining", formatEta(d.etaSeconds))
                    if (d.resumedFromBytes > 0) {
                        StatRow("Resumed from", humanBytes(d.resumedFromBytes))
                    }
                    Spacer(Modifier.height(18.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlinedButton(onClick = onPause, modifier = Modifier.weight(1f)) {
                            Text("Pause")
                        }
                        TextButton(onClick = onCancel, modifier = Modifier.weight(1f)) {
                            Text("Cancel", color = MaterialTheme.colorScheme.error)
                        }
                    }
                }

                is DownloadState.Paused -> {
                    val pct = (d.doneBytes * 100f / ModelConfig.SIZE_BYTES).coerceIn(0f, 100f)
                    LinearProgressIndicator(
                        progress = { pct / 100f },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(14.dp))
                    StatRow("Paused at", "${pct.toInt()}%  ·  ${humanBytes(d.doneBytes)}")
                    Text(
                        "The partial file is kept in your folder. Resume continues exactly " +
                            "where it stopped.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(18.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Button(onClick = onResume, modifier = Modifier.weight(1f)) {
                            Text("Resume")
                        }
                        OutlinedButton(onClick = onCancel, modifier = Modifier.weight(1f)) {
                            Text("Cancel")
                        }
                    }
                }

                is DownloadState.Error -> {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.size(12.dp))
                        Text(
                            if (d.retrying) "Reconnecting…" else "Download failed",
                            fontWeight = FontWeight.Medium,
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    Text(
                        d.message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "${humanBytes(d.doneBytes)} already downloaded - kept for resume.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (!d.retrying) {
                        Spacer(Modifier.height(14.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Button(onClick = onRetry, modifier = Modifier.weight(1f)) {
                                Text("Retry")
                            }
                            OutlinedButton(onClick = onCancel, modifier = Modifier.weight(1f)) {
                                Text("Cancel")
                            }
                        }
                    }
                }

                else -> {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.size(12.dp))
                        Text("Preparing…")
                    }
                }
            }

            Spacer(Modifier.height(18.dp))
            HorizontalDivider()
            Spacer(Modifier.height(10.dp))
            Text(
                "One-time download. After verification the model lives in your shared " +
                    "storage folder and survives app uninstall - no re-download needed.",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                textAlign = TextAlign.Start,
            )
        }
    }
}

@Composable
private fun StatRow(label: String, value: String) {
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
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
        )
    }
}