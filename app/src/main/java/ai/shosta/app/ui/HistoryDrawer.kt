package ai.shosta.app.ui

import ai.shosta.app.R
import ai.shosta.app.data.archive.TranscriptDb
import ai.shosta.app.ui.theme.StatusColors
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Shosta AI 2.0 history drawer.
 *
 * Design language: rows on AMOLED black, hairline dividers, brand-blue
 * accents reserved for the primary action and focus — restrained, per the
 * approved 2.0 system. Structure is Shosta's own (never copied from any
 * reference): header → New chat → archived chats (newest first) → footer.
 *
 * @param sessions  sealed sessions, newest first (caller supplies; refreshed
 *   each time the drawer opens)
 * @param onNewChat seal the live chat and start a fresh one
 * @param onOpenSession switch the view to an earlier chat
 */
@Composable
fun HistoryDrawerContent(
    sessions: List<TranscriptDb.SealedSession>,
    onNewChat: () -> Unit,
    onOpenSession: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    ModalDrawerSheet(
        modifier = modifier.width(320.dp),
        drawerContainerColor = MaterialTheme.colorScheme.surface,
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .padding(horizontal = 14.dp)
                .padding(top = 18.dp, bottom = 12.dp),
        ) {
            // ------------------------------------------------ header -----
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    painter = painterResource(R.drawable.ic_shosta_mark),
                    contentDescription = null,
                    modifier = Modifier.size(30.dp),
                )
                Spacer(Modifier.width(10.dp))
                Column {
                    Text(
                        "Shosta AI",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        "Chats stay on this phone.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Spacer(Modifier.height(16.dp))

            // --------------------------------------------- new chat ------
            OutlinedButton(
                onClick = onNewChat,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_plus),
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text("New chat")
            }
            Spacer(Modifier.height(14.dp))
            HorizontalDivider(color = MaterialTheme.colorScheme.outline)
            Spacer(Modifier.height(10.dp))

            Text(
                "Archived chats",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(6.dp))

            // -------------------------------------------------- list -----
            if (sessions.isEmpty()) {
                Text(
                    "Nothing archived yet. Cleared chats are kept here forever — " +
                        "nothing is ever uploaded.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 12.dp),
                )
            } else {
                LazyColumn(Modifier.weight(1f)) {
                    items(
                        sessions.sortedByDescending { it.sealedMs },
                        key = { it.sealedMs },
                    ) { session ->
                        DrawerSessionRow(session) { onOpenSession(session.sealedMs) }
                    }
                }
            }

            Spacer(Modifier.weight(if (sessions.isEmpty()) 1f else 0f))

            // ------------------------------------------------ footer -----
            HorizontalDivider(color = MaterialTheme.colorScheme.outline)
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Surface(
                    shape = androidx.compose.foundation.shape.CircleShape,
                    color = StatusColors.Ready,
                    modifier = Modifier.size(7.dp),
                ) {}
                Spacer(Modifier.width(8.dp))
                Text(
                    if (sessions.isEmpty()) {
                        "Your history is stored locally, offline."
                    } else {
                        "${sessions.size} archived ${if (sessions.size == 1) "chat" else "chats"} · stored locally"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun DrawerSessionRow(
    session: TranscriptDb.SealedSession,
    onClick: () -> Unit,
) {
    val fmt = remember { SimpleDateFormat("d MMM · HH:mm", Locale.US) }
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 10.dp),
    ) {
        Text(
            session.title,
            style = MaterialTheme.typography.bodyMedium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(2.dp))
        Text(
            "${fmt.format(Date(session.startedMs))}  ·  ${session.messageCount} messages",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
