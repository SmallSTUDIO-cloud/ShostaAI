package ai.shosta.app.ui

import ai.shosta.app.chat.ChatMessage
import ai.shosta.app.chat.Role
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.CircularProgressIndicator
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import android.content.pm.PackageManager
import ai.shosta.app.ui.markdown.MarkdownContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import ai.shosta.app.R

@Composable
fun ChatArea(
    messages: List<ChatMessage>,
    generating: Boolean,
    modifier: Modifier = Modifier,
    speakState: ai.shosta.app.voice.VoiceController.UiState? = null,
    onSpeak: ((String) -> Unit)? = null,
    onStopSpeaking: (() -> Unit)? = null,
) {
    if (messages.isEmpty()) {
        Column(
            modifier
                .fillMaxSize()
                .padding(32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_shosta_mark),
                contentDescription = null,
                modifier = Modifier.size(72.dp),
            )
            Spacer(Modifier.height(16.dp))
            Text(
                "Ask anything - it all runs on this phone.",
                style = MaterialTheme.typography.titleMedium,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                "Responses are generated locally by Shosta AI. " +
                    "Airplane mode works perfectly.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
        return
    }

    val listState = rememberLazyListState()

    // --- Fixed auto-scroll policy (P4) -------------------------------------
    // 1. "Sticky" tracks whether the user is parked at the bottom. While the
    //    user scrolls, we re-evaluate only when the scroll settles; being at
    //    the bottom (canScrollForward == false) re-arms stickiness.
    // 2. A new message animates into view when sticky.
    // 3. Streaming growth pins the bottom edge with instant scrollBy driven by
    //    measured layout overflow - no animation fights the token stream, and
    //    tall bubbles stay fully visible while they grow.
    var stickToBottom by remember { mutableStateOf(true) }
    LaunchedEffect(listState.isScrollInProgress) {
        if (!listState.isScrollInProgress) {
            stickToBottom = !listState.canScrollForward
        }
    }

    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty() && stickToBottom) {
            listState.animateScrollToItem(messages.lastIndex)
        }
    }

    val overflowPx by remember(listState) {
        derivedStateOf {
            val info = listState.layoutInfo
            val last = info.visibleItemsInfo.lastOrNull()
            if (last == null) 0 else (last.offset + last.size) - info.viewportEndOffset
        }
    }
    LaunchedEffect(overflowPx, stickToBottom) {
        if (stickToBottom && overflowPx > 0) {
            // LazyListState has no public scrollBy(); scroll { } hands us a
            // ScrollScope whose scrollBy(pixels) scrolls FORWARD (down, toward
            // the end of the list) - exactly the bottom-pinning we need.
            listState.scroll { scrollBy(overflowPx.toFloat()) }
        }
    }

    LazyColumn(
        state = listState,
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(messages, key = { it.id }) { msg ->
            ChatBubble(msg, speakState, onSpeak, onStopSpeaking)
        }
    }
}

@Composable
private fun ChatBubble(
    msg: ChatMessage,
    speakState: ai.shosta.app.voice.VoiceController.UiState? = null,
    onSpeak: ((String) -> Unit)? = null,
    onStopSpeaking: (() -> Unit)? = null,
) {
    when (msg.role) {
        Role.USER -> Bubble(
            containerColor = MaterialTheme.colorScheme.primaryContainer,
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            align = Alignment.End,
            shape = RoundedCornerShape(18.dp, 18.dp, 4.dp, 18.dp),
            statsLine = null,
        ) {
            Text(text = msg.text, color = MaterialTheme.colorScheme.onPrimaryContainer, style = MaterialTheme.typography.bodyLarge)
        }

        Role.ASSISTANT -> {
            val contentColor = MaterialTheme.colorScheme.onSurfaceVariant
            Bubble(
                containerColor = MaterialTheme.colorScheme.surfaceVariant,
                contentColor = contentColor,
                align = Alignment.Start,
                shape = RoundedCornerShape(18.dp, 18.dp, 18.dp, 4.dp),
                statsLine = msg.statsLine,
            ) {
                if (msg.streaming && msg.text.isEmpty()) {
                    Text("…", color = contentColor, style = MaterialTheme.typography.bodyLarge)
                } else {
                    // Markdown rendering + streaming cursor live entirely in
                    // the render path: msg.text itself never contains the
                    // cursor glyph, so saved history stays clean.
                    // Selection is owned by MarkdownContent itself (prose
                    // runs in one SelectionContainer, code blocks standalone
                    // with the copy button outside selection).
                    MarkdownContent(
                        messageId = msg.id,
                        text = msg.text,
                        streaming = msg.streaming,
                        contentColor = contentColor,
                    )
                }
                // Copy entire response - works during streaming too (the
                // lambda reads msg.text at click time) and never includes
                // the render-time cursor.
                if (msg.text.isNotEmpty()) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CopyIconButton(
                            copyText = { msg.text },
                            contentDescription = "Copy response",
                            tint = contentColor,
                        )
                        if (onSpeak != null) {
                            val speaking = speakState?.status == ai.shosta.app.voice.VoiceController.Status.SPEAKING
                            IconButton(
                                onClick = {
                                    if (speaking) onStopSpeaking?.invoke() else onSpeak(msg.text)
                                },
                            ) {
                                Icon(
                                    painter = painterResource(
                                        if (speaking) R.drawable.ic_stop else R.drawable.ic_volume_up,
                                    ),
                                    contentDescription = if (speaking) "Stop reading aloud" else "Read aloud",
                                    tint = contentColor,
                                    modifier = Modifier.size(22.dp),
                                )
                            }
                        }
                    }
                }
            }
        }

        Role.INFO -> Column(
            Modifier
                .fillMaxWidth()
                .padding(vertical = 2.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                msg.text,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                textAlign = TextAlign.Center,
            )
        }

        Role.ERROR -> Bubble(
            containerColor = MaterialTheme.colorScheme.errorContainer,
            contentColor = MaterialTheme.colorScheme.onErrorContainer,
            align = Alignment.Start,
            shape = RoundedCornerShape(14.dp),
            statsLine = null,
        ) {
            Text(text = msg.text, color = MaterialTheme.colorScheme.onErrorContainer, style = MaterialTheme.typography.bodyLarge)
        }
    }
}

@Composable
private fun Bubble(
    containerColor: androidx.compose.ui.graphics.Color,
    contentColor: androidx.compose.ui.graphics.Color,
    align: Alignment.Horizontal,
    shape: androidx.compose.foundation.shape.CornerBasedShape,
    statsLine: String?,
    content: @Composable () -> Unit,
) {
    Column(
        Modifier.fillMaxWidth(),
        horizontalAlignment = align,
    ) {
        Surface(
            color = containerColor,
            shape = shape,
            modifier = Modifier.fillMaxWidth(0.87f),
        ) {
            Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                content()
                if (statsLine != null) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = statsLine,
                        style = MaterialTheme.typography.labelSmall,
                        color = contentColor.copy(alpha = 0.65f),
                    )
                }
            }
        }
    }
}

@Composable
fun InputBar(
    generating: Boolean,
    onSend: (String) -> Unit,
    onStop: () -> Unit,
    canContinue: Boolean = false,
    onContinueTask: () -> Unit = {},
    personaLabel: String? = null,
    onOpenPersona: (() -> Unit)? = null,
    voiceState: ai.shosta.app.voice.VoiceController.UiState? = null,
    voiceInstallState: ai.shosta.app.voice.VoiceInstallState? = null,
    onVoiceToggle: (() -> Unit)? = null,
    onVoiceStop: (() -> Unit)? = null,
    transcript: String? = null,
    onTranscriptConsumed: (() -> Unit)? = null,
) {
    var text by rememberSaveable { mutableStateOf("") }

    // Append freshly transcribed speech into the input field.
    LaunchedEffect(transcript) {
        if (transcript != null) {
            text = listOf(text, transcript).filter { it.isNotBlank() }.joinToString(" ")
            onTranscriptConsumed?.invoke()
        }
    }

    val context = androidx.compose.ui.platform.LocalContext.current

    // Runtime microphone permission for the voice input.
    val micPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted -> if (granted) onVoiceToggle?.invoke() }

    Surface(
        tonalElevation = 3.dp,
        shadowElevation = 8.dp,
        color = MaterialTheme.colorScheme.surface,
    ) {
        Column {
        if (canContinue && !generating) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp),
                horizontalArrangement = Arrangement.End,
            ) {
                TextButton(onClick = onContinueTask) {
                    Text("Continue task", style = MaterialTheme.typography.labelLarge)
                }
            }
        }
        // Persona pill: current framing for the next turn ("General Chat · General").
        if (personaLabel != null && onOpenPersona != null) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 2.dp),
                horizontalArrangement = Arrangement.Start,
            ) {
                TextButton(
                    onClick = onOpenPersona,
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(
                        horizontal = 10.dp, vertical = 2.dp,
                    ),
                ) {
                    Text(
                        personaLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        Row(
            Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .imePadding()
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.Bottom,
        ) {
            if (onVoiceToggle != null) {
                val listening = voiceState?.status == ai.shosta.app.voice.VoiceController.Status.LISTENING
                val transcribing = voiceState?.status == ai.shosta.app.voice.VoiceController.Status.TRANSCRIBING
                val installing = voiceInstallState is ai.shosta.app.voice.VoiceInstallState.Running
                IconButton(
                    onClick = {
                        if (listening) {
                            onVoiceStop?.invoke()
                        } else if (!transcribing && !installing) {
                            val granted = ContextCompat.checkSelfPermission(
                                context, android.Manifest.permission.RECORD_AUDIO,
                            ) == PackageManager.PERMISSION_GRANTED
                            if (granted) onVoiceToggle() else micPermissionLauncher.launch(android.Manifest.permission.RECORD_AUDIO)
                        }
                    },
                    enabled = !transcribing && !installing,
                ) {
                    when {
                        installing || transcribing -> CircularProgressIndicator(
                            modifier = Modifier.size(20.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        listening -> Icon(
                            painter = painterResource(R.drawable.ic_mic),
                            contentDescription = "Stop listening and transcribe",
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(24.dp),
                        )
                        else -> Icon(
                            painter = painterResource(R.drawable.ic_mic),
                            contentDescription = "Speak to Shosta AI",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(24.dp),
                        )
                    }
                }
            }
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                modifier = Modifier.weight(1f),
                enabled = !generating,
                placeholder = {
                    val listening = voiceState?.status == ai.shosta.app.voice.VoiceController.Status.LISTENING
                    Text(
                        when {
                            generating -> "Generating…"
                            listening -> "Listening… tap the mic to stop"
                            else -> "Message Shosta AI…"
                        },
                    )
                },
                maxLines = 4,
                shape = RoundedCornerShape(24.dp),
            )
            Spacer(Modifier.width(6.dp))
            if (generating) {
                IconButton(onClick = onStop) {
                    Icon(
                        painter = painterResource(R.drawable.ic_stop),
                        contentDescription = "Stop generation",
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(28.dp),
                    )
                }
            } else {
                IconButton(
                    onClick = {
                        val t = text
                        if (t.isNotBlank()) {
                            onSend(t)
                            text = ""
                        }
                    },
                    enabled = text.isNotBlank(),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_send),
                        contentDescription = "Send",
                        modifier = Modifier.size(26.dp),
                    )
                }
            }
        }
        }
    }
}