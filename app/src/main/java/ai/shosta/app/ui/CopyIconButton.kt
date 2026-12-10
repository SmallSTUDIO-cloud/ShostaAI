package ai.shosta.app.ui

import ai.shosta.app.R
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.painterResource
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
 * [onSurface] tint: assistant bubbles use their content color so the icon
 * stays legible on any bubble background.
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
    var copied by remember { mutableStateOf(false) }

    LaunchedEffect(copied) {
        if (copied) {
            delay(1600)
            copied = false
        }
    }

    Row(
        modifier = modifier
            .height(28.dp)
            .wrapContentSize(Alignment.CenterStart)
            .clickable {
                val text = copyText()
                if (text.isNotEmpty()) {
                    clipboard.setText(AnnotatedString(text))
                    copied = true
                }
            },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Start,
    ) {
        Icon(
            painter = painterResource(if (copied) R.drawable.ic_done else R.drawable.ic_content_copy),
            contentDescription = contentDescription,
            tint = if (copied) MaterialTheme.colorScheme.primary else tint,
            modifier = Modifier.width(18.dp).height(18.dp),
        )
        if (showLabel) {
            Spacer(Modifier.width(4.dp))
            Text(
                if (copied) "Copied!" else "Copy",
                style = MaterialTheme.typography.labelSmall,
                color = if (copied) MaterialTheme.colorScheme.primary
                else tint.copy(alpha = 0.75f),
            )
        }
    }
}
