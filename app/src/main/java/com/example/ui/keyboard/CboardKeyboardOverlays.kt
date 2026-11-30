package com.example.ui.keyboard

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Backspace
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.VaultContact
import com.example.keyboard.DecryptedMessageBlip
import com.example.keyboard.KeyboardDictionaries
import com.example.ui.theme.LocalKeyboardPalette
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

@Composable
internal fun ToolbarIconPill(
    icon: ImageVector,
    containerColor: Color,
    contentColor: Color,
    contentDescription: String,
    testTag: String,
    onClick: () -> Unit
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(18.dp),
        color = containerColor,
        modifier = Modifier
            .size(width = 48.dp, height = 36.dp)
            .testTag(testTag)
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                imageVector = icon,
                contentDescription = contentDescription,
                tint = contentColor,
                modifier = Modifier.size(18.dp)
            )
        }
    }
}

@Composable
internal fun ToolbarCryptoPill(
    icon: ImageVector,
    label: String,
    containerColor: Color,
    contentColor: Color,
    contentDescription: String,
    testTag: String,
    onClick: () -> Unit
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(18.dp),
        color = containerColor,
        modifier = Modifier
            .height(36.dp)
            .testTag(testTag)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = contentDescription,
                tint = contentColor,
                modifier = Modifier.size(15.dp)
            )
            Text(
                text = label,
                color = contentColor,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1
            )
        }
    }
}

@Composable
internal fun InlineVaultPanel(
    contacts: List<VaultContact>,
    activeContactId: String?,
    onSelectContact: (VaultContact) -> Unit,
    onOpenFullVault: () -> Unit,
    onClose: () -> Unit
) {
    val palette = LocalKeyboardPalette.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(palette.toolbarBackground)
            .padding(horizontal = 10.dp, vertical = 8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = "Key Vault · Single-Handshake AES-256",
                color = palette.keyText,
                style = MaterialTheme.typography.labelLarge
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onOpenFullVault) {
                    Text("Manage Keys")
                }
                IconButton(onClick = onClose, modifier = Modifier.size(28.dp)) {
                    Icon(
                        Icons.Default.Close,
                        contentDescription = "Close Vault",
                        tint = palette.specialKeyText,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
        }
        if (contacts.isEmpty()) {
            Text(
                text = "No peer keys saved yet. Tap \"Manage Keys\" to scan a QR code or paste a CBKEY1 bundle.",
                color = palette.specialKeyText,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(vertical = 6.dp)
            )
        } else {
            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(top = 4.dp)
            ) {
                items(contacts, key = { it.id }) { contact ->
                    val selected = contact.id == activeContactId
                    Surface(
                        onClick = { onSelectContact(contact) },
                        shape = RoundedCornerShape(12.dp),
                        color = if (selected) palette.lockKeySurface else palette.keySurface
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(
                                imageVector = if (selected) Icons.Default.Check else Icons.Default.Key,
                                contentDescription = null,
                                tint = if (selected) palette.lockKeyContent else palette.specialKeyText,
                                modifier = Modifier.size(15.dp)
                            )
                            Column {
                                Text(
                                    text = contact.alias,
                                    color = if (selected) palette.lockKeyContent else palette.keyText,
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.Bold
                                )
                                Text(
                                    text = "#${contact.pairTag}",
                                    color = palette.specialKeyText,
                                    style = MaterialTheme.typography.labelSmall
                                )
                            }
                        }
                    }
                }
            }
        }
        HorizontalDivider(modifier = Modifier.padding(top = 8.dp), color = palette.specialKeySurface)
    }
}

@Composable
internal fun InlineTranslatePanel(
    directionLabel: String,
    input: String,
    output: String,
    engineLabel: String,
    isTranslating: Boolean,
    onInputChange: (String) -> Unit,
    onFlip: () -> Unit,
    onTranslate: () -> Unit,
    onInsert: () -> Unit,
    onClose: () -> Unit
) {
    val palette = LocalKeyboardPalette.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(palette.toolbarBackground)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Surface(
                onClick = onFlip,
                shape = RoundedCornerShape(12.dp),
                color = palette.actionKeySurface
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Icon(
                        Icons.Default.SwapHoriz,
                        contentDescription = "Swap direction",
                        tint = palette.actionKeyText,
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        directionLabel,
                        color = palette.actionKeyText,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
            if (engineLabel.isNotBlank()) {
                Text(
                    text = engineLabel,
                    color = palette.specialKeyText,
                    style = MaterialTheme.typography.labelSmall
                )
            }
            IconButton(onClick = onClose, modifier = Modifier.size(28.dp)) {
                Icon(
                    Icons.Default.Close,
                    contentDescription = "Close Translator",
                    tint = palette.specialKeyText,
                    modifier = Modifier.size(18.dp)
                )
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            OutlinedTextField(
                value = input,
                onValueChange = onInputChange,
                placeholder = { Text("Type phrase to translate…", style = MaterialTheme.typography.bodyMedium) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { onTranslate() }),
                modifier = Modifier.weight(1f)
            )
            Surface(
                onClick = onTranslate,
                shape = RoundedCornerShape(10.dp),
                color = palette.actionKeySurface,
                modifier = Modifier.height(48.dp)
            ) {
                Box(modifier = Modifier.padding(horizontal = 14.dp), contentAlignment = Alignment.Center) {
                    if (isTranslating) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = palette.actionKeyText
                        )
                    } else {
                        Text("Go", color = palette.actionKeyText, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
        if (output.isNotBlank()) {
            Surface(
                onClick = onInsert,
                shape = RoundedCornerShape(10.dp),
                color = palette.lockKeySurface,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = output,
                        color = palette.lockKeyContent,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        text = "INSERT",
                        color = palette.lockKeyContent,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }
    }
}

@Composable
internal fun InlineClipboardPanel(
    items: List<String>,
    onCopyCurrent: () -> Unit,
    onPasteCurrent: () -> Unit,
    onPasteItem: (String) -> Unit,
    onCopyItem: (String) -> Unit,
    onRemoveItem: (String) -> Unit,
    onWipeAll: () -> Unit,
    onClose: () -> Unit
) {
    val palette = LocalKeyboardPalette.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(palette.toolbarBackground)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = if (items.isEmpty()) "Clipboard · Empty" else "Clipboard (${items.size})",
                color = palette.keyText,
                style = MaterialTheme.typography.labelLarge
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Surface(
                    onClick = onCopyCurrent,
                    shape = RoundedCornerShape(10.dp),
                    color = palette.suggestionChip,
                    modifier = Modifier.testTag("clipboard_copy_button")
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Icon(
                            Icons.Default.ContentCopy,
                            contentDescription = "Copy text",
                            tint = palette.keyText,
                            modifier = Modifier.size(14.dp)
                        )
                        Text(
                            "Copy",
                            color = palette.keyText,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
                Surface(
                    onClick = onPasteCurrent,
                    shape = RoundedCornerShape(10.dp),
                    color = palette.actionKeySurface,
                    modifier = Modifier.testTag("clipboard_paste_button")
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Icon(
                            Icons.Default.ContentPaste,
                            contentDescription = "Paste text",
                            tint = palette.actionKeyText,
                            modifier = Modifier.size(14.dp)
                        )
                        Text(
                            "Paste",
                            color = palette.actionKeyText,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
                if (items.isNotEmpty()) {
                    IconButton(
                        onClick = onWipeAll,
                        modifier = Modifier
                            .size(28.dp)
                            .testTag("clipboard_wipe_all_button")
                    ) {
                        Icon(
                            Icons.Default.DeleteSweep,
                            contentDescription = "Clear clipboard history",
                            tint = palette.specialKeyText,
                            modifier = Modifier.size(17.dp)
                        )
                    }
                }
                IconButton(onClick = onClose, modifier = Modifier.size(28.dp)) {
                    Icon(
                        Icons.Default.Close,
                        contentDescription = "Close Clipboard",
                        tint = palette.specialKeyText,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
        }

        if (items.isEmpty()) {
            Text(
                text = "Copy text from any app or tap Copy above to save text for quick pasting.",
                color = palette.specialKeyText,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(vertical = 6.dp)
            )
        } else {
            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(top = 2.dp)
            ) {
                items(items, key = { it }) { entry ->
                    val badge = when {
                        entry.contains("🔒CB2:") -> "🔒⚡ Hyper"
                        entry.contains("🔒CB1:") -> "🔒 Cipher"
                        entry.contains("CBKEY1:") -> "🔑 Key Bundle"
                        else -> null
                    }
                    Surface(
                        onClick = { onPasteItem(entry) },
                        shape = RoundedCornerShape(12.dp),
                        color = palette.keySurface,
                        modifier = Modifier
                            .size(width = 188.dp, height = 68.dp)
                            .testTag("clipboard_history_item")
                    ) {
                        Column(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalArrangement = Arrangement.SpaceBetween
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = badge ?: "Clip",
                                    color = if (badge != null) palette.lockKeyContent else palette.specialKeyText,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.Bold
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                                    IconButton(
                                        onClick = { onCopyItem(entry) },
                                        modifier = Modifier.size(22.dp)
                                    ) {
                                        Icon(
                                            Icons.Default.ContentCopy,
                                            contentDescription = "Set as active clipboard",
                                            tint = palette.specialKeyText,
                                            modifier = Modifier.size(13.dp)
                                        )
                                    }
                                    IconButton(
                                        onClick = { onRemoveItem(entry) },
                                        modifier = Modifier.size(22.dp)
                                    ) {
                                        Icon(
                                            Icons.Default.Close,
                                            contentDescription = "Remove clipboard item",
                                            tint = palette.specialKeyText,
                                            modifier = Modifier.size(13.dp)
                                        )
                                    }
                                }
                            }
                            Text(
                                text = entry,
                                color = palette.keyText,
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }
        HorizontalDivider(modifier = Modifier.padding(top = 6.dp), color = palette.specialKeySurface)
    }
}

@Composable
internal fun DecryptedMessageBlipCard(
    blip: DecryptedMessageBlip,
    onCopy: () -> Unit,
    onDismiss: () -> Unit
) {
    val palette = LocalKeyboardPalette.current
    var remainingSeconds by remember(blip.expiresAtMs) {
        mutableIntStateOf(
            if (blip.expiresAtMs > 0L) {
                ((blip.expiresAtMs - System.currentTimeMillis() + 999L) / 1000L)
                    .toInt()
                    .coerceAtLeast(1)
            } else 0
        )
    }
    LaunchedEffect(blip.expiresAtMs) {
        if (blip.expiresAtMs > 0L) {
            while (isActive) {
                val secs = ((blip.expiresAtMs - System.currentTimeMillis() + 999L) / 1000L)
                    .toInt()
                    .coerceAtLeast(0)
                remainingSeconds = secs
                if (secs <= 0) break
                delay(250L)
            }
        }
    }
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = palette.keySurface,
        shadowElevation = 6.dp,
        border = BorderStroke(1.dp, palette.actionKeySurface.copy(alpha = 0.55f)),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 6.dp)
            .testTag("decrypted_popup_blip")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = Icons.Default.LockOpen,
                        contentDescription = null,
                        tint = palette.lockKeyContent,
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        text = "Decrypted · ${blip.contactAlias} (#${blip.pairTag})",
                        color = palette.lockKeyContent,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    if (blip.expiresAtMs > 0L && remainingSeconds > 0) {
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = palette.actionKeySurface.copy(alpha = 0.16f),
                            modifier = Modifier
                                .padding(end = 4.dp)
                                .testTag("decrypted_blip_countdown")
                        ) {
                            Text(
                                text = "${remainingSeconds}s",
                                color = palette.actionKeySurface,
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                    }
                    IconButton(
                        onClick = onCopy,
                        modifier = Modifier
                            .size(32.dp)
                            .testTag("copy_decrypted_blip")
                    ) {
                        Icon(
                            imageVector = Icons.Default.ContentCopy,
                            contentDescription = "Copy decrypted text",
                            tint = palette.specialKeyText,
                            modifier = Modifier.size(17.dp)
                        )
                    }
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier
                            .size(32.dp)
                            .testTag("dismiss_decrypted_blip")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "Close decrypted message popup",
                            tint = palette.keyText,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(64.dp)
                    .verticalScroll(rememberScrollState())
            ) {
                Text(
                    text = blip.plaintext,
                    color = palette.keyText,
                    style = MaterialTheme.typography.bodyLarge
                )
            }
        }
    }
}

@Composable
internal fun EmojiPickerBoard(
    onEmojiSelected: (String) -> Unit,
    onBackToLetters: () -> Unit,
    onBackspace: () -> Unit
) {
    val palette = LocalKeyboardPalette.current
    var selectedCategoryIdx by remember { mutableIntStateOf(0) }
    val categories = KeyboardDictionaries.emojiCategories
    val activeCategory = categories[selectedCategoryIdx]
    val repeatScope = rememberCoroutineScope()

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .height(226.dp)
            .background(palette.boardBackground)
            .padding(horizontal = 8.dp, vertical = 4.dp)
    ) {
        LazyVerticalGrid(
            columns = GridCells.Fixed(8),
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            items(activeCategory.emojis) { emoji ->
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { onEmojiSelected(emoji) },
                    contentAlignment = Alignment.Center
                ) {
                    Text(text = emoji, fontSize = 22.sp)
                }
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(42.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Surface(
                onClick = onBackToLetters,
                shape = CircleShape,
                color = palette.specialKeySurface,
                modifier = Modifier.height(36.dp)
            ) {
                Box(modifier = Modifier.padding(horizontal = 16.dp), contentAlignment = Alignment.Center) {
                    Text("ABC", color = palette.specialKeyText, fontWeight = FontWeight.SemiBold)
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                categories.forEachIndexed { idx, cat ->
                    Surface(
                        onClick = { selectedCategoryIdx = idx },
                        shape = CircleShape,
                        color = if (idx == selectedCategoryIdx) palette.actionKeySurface.copy(alpha = 0.25f) else Color.Transparent,
                        modifier = Modifier.size(36.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Text(text = cat.icon, fontSize = 18.sp)
                        }
                    }
                }
            }

            Box(
                modifier = Modifier
                    .size(width = 52.dp, height = 36.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(palette.specialKeySurface)
                    .pointerInput(Unit) {
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            onBackspace()
                            val repeatJob = repeatScope.launch {
                                delay(340L)
                                while (isActive) {
                                    onBackspace()
                                    delay(50L)
                                }
                            }
                            try {
                                while (true) {
                                    val event = awaitPointerEvent()
                                    val ch = event.changes.firstOrNull { it.id == down.id } ?: break
                                    if (!ch.pressed) break
                                }
                            } finally {
                                repeatJob.cancel()
                            }
                        }
                    },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    Icons.AutoMirrored.Outlined.Backspace,
                    contentDescription = "Backspace",
                    tint = palette.specialKeyText,
                    modifier = Modifier.size(20.dp)
                )
            }
        }
    }
}
