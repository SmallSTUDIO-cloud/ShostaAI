package ai.shosta.app.ui

import ai.shosta.app.util.CrashReports
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp

/**
 * Diagnostic surfacing: if the previous run left a native or JVM crash
 * report in filesDir, show it (selectable) so it can be read/copied without
 * adb. Dismiss to hide; "Delete report" removes the files.
 */
@Composable
fun CrashReportDialog() {
    val context = LocalContext.current
    val report = remember { CrashReports.lastCrash(context) }
    var visible by remember { mutableStateOf(report != null) }
    val text = report
    if (!visible || text == null) return

    AlertDialog(
        onDismissRequest = { visible = false },
        confirmButton = {
            TextButton(onClick = { visible = false }) { Text("Close") }
        },
        dismissButton = {
            TextButton(onClick = {
                CrashReports.deleteAll(context)
                visible = false
            }) { Text("Delete report") }
        },
        title = { Text("Last crash (diagnostic build)", style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(
                Modifier
                    .heightIn(max = 520.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                SelectionContainer {
                    Text(
                        text,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                    )
                }
            }
        },
    )
}
