package ai.shosta.app.ui

import ai.shosta.app.R
import android.util.Log
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

/**
 * Copy-to-clipboard with a transient "Copied!" confirmation.
 *
 * [copyText] is invoked at CLICK time, so copying works during streaming too
 * (the caller passes a lambda that reads the current text, not a snapshot).
 * The clipboard receives the raw, un-rendered source: exact indentation,
 * newlines and Unicode are preserved bit-for-bit (UTF-16 String copy).
 *
 * Plan 004 phase 6: the click path is now fully guarded and OBSERVABLE.
 *  - Any exception from the clipboard write (e.g. binder
 *    TransactionTooLargeException on very large answers) is caught, logged
 *    under "ShostaCopy" with the byte size, and surfaced as a visible
 *    "Copy failed" label - never silent, never a crash of the click handler.
 *  - The button carries Role.Button semantics and a stable testTag so a
 *    future Compose UI test (fake clipboard) can assert copy behavior
 *    deterministically instead of relying on visual inspection.
 */
@Composable
fun CopyIconButton(
    copyText: () -> String,
    contentDescription: String,
    modifier: Modifier = Modifier,
    tint: androidx.compose.ui.graphics.Color = MaterialTheme.colorScheme.onSurfaceVariant,
    showLabel: Boolean = true,
) {
    val clipboard = LocalClipboardManager.current
    val view = LocalView.current
    var state by remember { mutableStateOf(CopyState.Idle) }

    LaunchedEffect(state) {
        if (state != CopyState.Idle) {
            delay(1600)
            state = CopyState.Idle
        }
    }

    val label = when (state) {
        CopyState.Idle -> "Copy"
        CopyState.Copied -> "Copied!"
        CopyState.Failed -> "Copy failed"
    }
    val color = if (state == CopyState.Failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary

    Row(
        modifier = modifier
            // 48dp minimum touch target (was 28dp: taps on a dense list
            // routinely missed, which read as a dead button with zero feedback).
            .heightIn(min = 48.dp)
            .wrapContentSize(Alignment.CenterStart)
            .semantics { role = Role.Button }
            .testTag("copy:$contentDescription")
            .clickable {
                val text = copyText()
                if (text.isEmpty()) {
                    Log.i("ShostaCopy", "copy ignored: empty text ($contentDescription)")
                    return@clickable
                }
                try {
                    clipboard.setText(AnnotatedString(text))
                    state = CopyState.Copied
                    // Tick haptic: the tap is acknowledged even before the
                    // label change is noticed (user report: taps gave no
                    // feedback at all). KEYBOARD_TAP is API 21+, always safe.
                    view.performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP)
                    Log.i("ShostaCopy", "copied ${text.toByteArray(Charsets.UTF_8).size} bytes ($contentDescription)")
                } catch (e: Exception) {
                    state = CopyState.Failed
                    Log.w("ShostaCopy", "clipboard.setText failed; bytes=${text.toByteArray(Charsets.UTF_8).size} ($contentDescription)", e)
                }
            },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Start,
    ) {
        Icon(
            painter = painterResource(if (state == CopyState.Copied) R.drawable.ic_done else R.drawable.ic_content_copy),
            contentDescription = contentDescription,
            tint = if (state == CopyState.Idle) tint else color,
            modifier = Modifier.width(18.dp).height(18.dp),
        )
        if (showLabel) {
            Spacer(Modifier.width(4.dp))
            Text(
                label,
                style = MaterialTheme.typography.labelSmall,
                color = if (state == CopyState.Idle) tint.copy(alpha = 0.75f) else color,
            )
        }
    }
}

private enum class CopyState { Idle, Copied, Failed }
