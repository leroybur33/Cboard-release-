package com.example.ui.screens

import android.content.Intent
import android.provider.Settings
import android.view.inputmethod.InputMethodManager
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.MarkChatUnread
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.ui.CboardViewModel
import com.example.ui.SandboxMessage
import com.example.ui.keyboard.CboardKeyboardView

@Composable
fun KeyboardSandboxScreen(
    viewModel: CboardViewModel,
    onRequestMicPermission: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val imeStatus by viewModel.imeStatus.collectAsStateWithLifecycle()
    val prefs by viewModel.preferences.collectAsStateWithLifecycle()
    val contacts by viewModel.contacts.collectAsStateWithLifecycle()
    val messages by viewModel.sandboxMessages.collectAsStateWithLifecycle()
    val listState = rememberLazyListState()

    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty()) {
            listState.animateScrollToItem(messages.lastIndex)
        }
        viewModel.refreshImeStatus()
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .widthIn(max = 680.dp)
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // System Keyboard Activation Status Card
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = if (imeStatus.isSelectedDefault) {
                        MaterialTheme.colorScheme.secondaryContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceVariant
                    }
                ),
                shape = RoundedCornerShape(18.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = if (imeStatus.isSelectedDefault) Icons.Default.CheckCircle else Icons.Default.Keyboard,
                            contentDescription = null,
                            tint = if (imeStatus.isSelectedDefault) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.primary
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = when {
                                    imeStatus.isSelectedDefault -> "Cboard System Keyboard Active"
                                    imeStatus.isEnabledInSystem -> "Cboard Enabled · Switch to Use Globally"
                                    else -> "Enable Cboard Across All Apps"
                                },
                                style = MaterialTheme.typography.titleMedium
                            )
                            Text(
                                text = "Always-Offline Zero-Knowledge · AES-256-GCM · ${prefs.activeLanguage.displayName}",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        AssistChip(
                            onClick = { viewModel.simulateIncomingEncryptedMessage() },
                            label = { Text("Simulate Msg") },
                            leadingIcon = {
                                Icon(Icons.Default.MarkChatUnread, contentDescription = null, modifier = Modifier.size(16.dp))
                            },
                            modifier = Modifier.testTag("simulate_incoming_button")
                        )
                    }

                    if (!imeStatus.isSelectedDefault) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            if (!imeStatus.isEnabledInSystem) {
                                Button(
                                    onClick = {
                                        context.startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
                                    },
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("enable_ime_button")
                                ) {
                                    Text("1. Enable Cboard")
                                }
                            }
                            OutlinedButton(
                                onClick = {
                                    val imm = context.getSystemService(InputMethodManager::class.java)
                                    imm?.showInputMethodPicker()
                                },
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("switch_ime_button")
                            ) {
                                Text(if (imeStatus.isEnabledInSystem) "Switch to Cboard" else "2. Switch Input")
                            }
                        }
                    }
                }
            }

            // Encrypted Messaging Sandbox Thread
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.35f)),
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
            ) {
                if (messages.isEmpty()) {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(20.dp),
                        verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Icon(
                            imageVector = Icons.Default.Shield,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(40.dp)
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = "Cboard Live E2E Sandbox",
                            style = MaterialTheme.typography.titleMedium
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = if (contacts.isEmpty()) {
                                "Tap \"Simulate Msg\" above or add a contact in Key Vault, then swipe/type below and tap 🔒 Lock or 🔓 Unlock."
                            } else {
                                "Type or glide-swipe a message below, tap 🔒 Lock to AES-256 encrypt for ${contacts.first().alias}, or tap 🔓 Unlock to auto-decrypt."
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                } else {
                    LazyColumn(
                        state = listState,
                        contentPadding = PaddingValues(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxSize()
                    ) {
                        items(messages, key = { it.id }) { msg ->
                            SandboxMessageBubble(
                                message = msg,
                                isEncrypted = viewModel.crypto.extractCipherEnvelope(msg.rawText) != null,
                                onDecrypt = { viewModel.decryptSandboxMessage(msg.id) },
                                onCopy = { viewModel.copyText("Message", msg.rawText) }
                            )
                        }
                    }
                }
            }

            // Live Input Preview Field (isolated so typing NEVER recomposes the keyboard below)
            SandboxDraftInputBar(viewModel = viewModel)
        }

        // Docked Gboard-style Cboard Keyboard
        CboardKeyboardView(
            controller = viewModel.keyboardController,
            onRequestMicPermission = onRequestMicPermission,
            modifier = Modifier.fillMaxWidth()
        )
    }
}

@Composable
private fun SandboxDraftInputBar(viewModel: CboardViewModel) {
    val draft by viewModel.sandboxDraft.collectAsStateWithLifecycle()
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        OutlinedTextField(
            value = draft,
            onValueChange = { viewModel.updateSandboxDraft(it) },
            placeholder = { Text("Type with Cboard below or tap 🎙️ Voice…") },
            maxLines = 2,
            modifier = Modifier
                .weight(1f)
                .testTag("sandbox_input_field")
        )
        Surface(
            onClick = { viewModel.sendSandboxDraft() },
            shape = RoundedCornerShape(14.dp),
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier
                .size(52.dp)
                .testTag("sandbox_send_button")
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.Send,
                    contentDescription = "Send to sandbox",
                    tint = MaterialTheme.colorScheme.onPrimary
                )
            }
        }
    }
}

@Composable
private fun SandboxMessageBubble(
    message: SandboxMessage,
    isEncrypted: Boolean,
    onDecrypt: () -> Unit,
    onCopy: () -> Unit
) {
    val align = if (message.isFromMe) Alignment.End else Alignment.Start
    val container = when {
        message.isFromMe && isEncrypted -> MaterialTheme.colorScheme.secondaryContainer
        message.isFromMe -> MaterialTheme.colorScheme.primaryContainer
        isEncrypted -> MaterialTheme.colorScheme.surfaceVariant
        else -> MaterialTheme.colorScheme.surfaceVariant
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = align
    ) {
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = container,
            modifier = Modifier.widthIn(max = 310.dp)
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        if (isEncrypted) {
                            Icon(
                                imageVector = if (message.decryptedPreview != null) Icons.Default.LockOpen else Icons.Default.Lock,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.secondary,
                                modifier = Modifier.size(14.dp)
                            )
                        }
                        Text(
                            text = message.senderLabel,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    IconButton(onClick = onCopy, modifier = Modifier.size(24.dp)) {
                        Icon(Icons.Default.ContentCopy, contentDescription = "Copy text", modifier = Modifier.size(14.dp))
                    }
                }

                Text(
                    text = message.rawText,
                    style = if (isEncrypted) MaterialTheme.typography.labelSmall else MaterialTheme.typography.bodyMedium,
                    maxLines = if (isEncrypted) 3 else 6,
                    overflow = TextOverflow.Ellipsis
                )

                if (message.decryptedPreview != null) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.surface
                    ) {
                        Text(
                            text = "🔓 ${message.decryptedPreview}",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.padding(8.dp)
                        )
                    }
                } else if (isEncrypted) {
                    TextButton(
                        onClick = onDecrypt,
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
                    ) {
                        Text("Auto-Decrypt with Vault")
                    }
                }
            }
        }
    }
}
