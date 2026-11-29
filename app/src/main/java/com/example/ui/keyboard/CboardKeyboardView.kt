package com.example.ui.keyboard

import android.view.HapticFeedbackConstants
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Translate
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.data.KeyboardLanguage
import com.example.keyboard.CboardKeyboardController
import com.example.keyboard.KeyboardOverlayPanel
import com.example.keyboard.KeyboardPage
import com.example.keyboard.ShiftState
import com.example.ui.theme.LocalKeyboardPalette
import com.example.voice.VoiceInputState
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlin.math.roundToInt

private data class GridRenderConfig(
    val page: KeyboardPage,
    val shift: ShiftState,
    val showNumberRow: Boolean,
    val language: KeyboardLanguage,
    val gestureEnabled: Boolean,
    val lowRamGoMode: Boolean
)

private data class ToolbarSuggestionsSnapshot(
    val words: List<String>,
    val emojis: List<String>,
    val glidePreviewWord: String?
)

private data class ToolsDrawerUiSnapshot(
    val overlayPanel: KeyboardOverlayPanel,
    val detectedCipherAvailable: Boolean,
    val detectedEncryptAlias: String?,
    val detectedEncryptReason: String?
)

/**
 * Hyper-responsive Gboard-matched Cboard keyboard component shared between
 * CboardImeService (system-wide keyboard) and the in-app Sandbox.
 *
 * Uses a native hardware-accelerated [FastKeyboardGridView] for the key grid,
 * Bitmap-cached Shift layers, and a zero-recomposition Canvas preview overlay.
 */
@Composable
fun CboardKeyboardView(
    controller: CboardKeyboardController,
    onRequestMicPermission: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalKeyboardPalette.current
    val activeLangCode by remember(controller) {
        controller.preferences.map { it.activeLanguage.shortCode }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = controller.preferences.value.activeLanguage.shortCode)
    val activeContactId by remember(controller) {
        controller.preferences.map { it.activeContactId }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = controller.preferences.value.activeContactId)
    val hostView = LocalView.current

    val boardCoordsState = remember { mutableStateOf<LayoutCoordinates?>(null) }
    val gridCoordsState = remember { mutableStateOf<LayoutCoordinates?>(null) }
    var boardWidthPx by remember { mutableFloatStateOf(0f) }

    // Isolated overlay states so updating preview bubble NEVER triggers Compose key-grid work
    val activePreviewState = remember { mutableStateOf<FastPreviewPayload?>(null) }
    val accentPopupState = remember { mutableStateOf<FastAccentPayload?>(null) }

    val triggerHaptic = remember(controller, hostView) {
        {
            if (controller.preferences.value.hapticFeedback) {
                hostView.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            }
        }
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .background(palette.boardBackground)
            .onGloballyPositioned { coords ->
                boardCoordsState.value = coords
                boardWidthPx = coords.size.width.toFloat()
            }
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 8.dp)
        ) {
            KeyboardBannerSection(
                controller = controller,
                activeLanguageShortCode = activeLangCode,
                onHaptic = triggerHaptic
            )

            KeyboardTopToolbarSection(
                controller = controller,
                activeContactId = activeContactId,
                onRequestMicPermission = onRequestMicPermission,
                onHaptic = triggerHaptic
            )

            KeyboardInlineOverlaySection(
                controller = controller,
                activeContactId = activeContactId
            )

            KeyboardGridSection(
                controller = controller,
                onHaptic = triggerHaptic,
                onGridPositioned = { gridCoordsState.value = it },
                activePreviewState = activePreviewState,
                accentPopupState = accentPopupState
            )
        }

        // Permanently-mounted Canvas preview popup (zero Compose recompositions or TextLayout per key)
        KeyPreviewOverlayLayer(
            previewState = activePreviewState,
            boardCoordsState = boardCoordsState,
            gridCoordsState = gridCoordsState,
            boardWidthPx = boardWidthPx
        )

        AccentPopupOverlayLayer(
            controller = controller,
            accentPopupState = accentPopupState,
            boardCoordsState = boardCoordsState,
            gridCoordsState = gridCoordsState,
            boardWidthPx = boardWidthPx,
            onPickAccent = { out ->
                triggerHaptic()
                controller.onKeyPressed(out)
            }
        )
    }
}

@Composable
private fun KeyboardBannerSection(
    controller: CboardKeyboardController,
    activeLanguageShortCode: String,
    onHaptic: () -> Unit
) {
    val palette = LocalKeyboardPalette.current
    val decryptedBlip by remember(controller) {
        controller.uiState.map { it.decryptedBlip }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = controller.uiState.value.decryptedBlip)
    val statusPair by remember(controller) {
        controller.uiState.map { it.statusMessage to it.statusIsError }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(
        initialValue = controller.uiState.value.statusMessage to controller.uiState.value.statusIsError
    )
    val voiceState by controller.voiceState.collectAsStateWithLifecycle()
    val statusMessage = statusPair.first
    val statusIsError = statusPair.second

    LaunchedEffect(statusMessage) {
        if (statusMessage != null) {
            delay(3500)
            controller.clearStatus()
        }
    }

    AnimatedVisibility(visible = decryptedBlip != null) {
        decryptedBlip?.let { blip ->
            DecryptedMessageBlipCard(
                blip = blip,
                onCopy = {
                    onHaptic()
                    controller.copyDecryptedBlip()
                },
                onDismiss = {
                    onHaptic()
                    controller.dismissDecryptedBlip()
                }
            )
        }
    }

    AnimatedVisibility(visible = statusMessage != null || voiceState !is VoiceInputState.Idle) {
        val bannerBg = when {
            voiceState is VoiceInputState.Listening -> palette.actionKeySurface.copy(alpha = 0.2f)
            statusIsError -> MaterialTheme.colorScheme.errorContainer
            else -> palette.lockKeySurface
        }
        val bannerFg = when {
            voiceState is VoiceInputState.Listening -> palette.keyText
            statusIsError -> MaterialTheme.colorScheme.onErrorContainer
            else -> palette.lockKeyContent
        }
        val bannerText = when (val v = voiceState) {
            is VoiceInputState.Listening -> if (v.partialText.isBlank()) "🎙️ Listening ($activeLanguageShortCode)…" else "🎙️ ${v.partialText}"
            is VoiceInputState.Error -> v.message
            VoiceInputState.Idle -> statusMessage.orEmpty()
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(bannerBg)
                .padding(horizontal = 12.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = bannerText,
                color = bannerFg,
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            IconButton(
                onClick = {
                    if (voiceState is VoiceInputState.Listening) controller.voiceController.stopListening()
                    controller.voiceController.clearError()
                    controller.clearStatus()
                },
                modifier = Modifier.size(24.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = "Dismiss",
                    tint = bannerFg,
                    modifier = Modifier.size(16.dp)
                )
            }
        }
    }
}

@Composable
private fun KeyboardTopToolbarSection(
    controller: CboardKeyboardController,
    activeContactId: String?,
    onRequestMicPermission: () -> Unit,
    onHaptic: () -> Unit
) {
    val palette = LocalKeyboardPalette.current
    val isToolsExpanded by remember(controller) {
        controller.uiState.map { it.isToolsExpanded }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = controller.uiState.value.isToolsExpanded)
    val isListening by remember(controller) {
        controller.voiceState.map { it is VoiceInputState.Listening }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = controller.voiceState.value is VoiceInputState.Listening)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(48.dp)
            .background(palette.toolbarBackground)
            .padding(horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        CboardToolsTriangleButton(
            isExpanded = isToolsExpanded,
            onClick = {
                onHaptic()
                controller.toggleToolsDrawer()
            }
        )

        Box(
            modifier = Modifier
                .weight(1f)
                .height(44.dp),
            contentAlignment = Alignment.Center
        ) {
            AnimatedContent(
                targetState = isToolsExpanded,
                transitionSpec = {
                    fadeIn(tween(130)) togetherWith fadeOut(tween(100))
                },
                label = "toolbar_drawer_switch"
            ) { expanded ->
                if (expanded) {
                    ToolbarToolsDrawer(
                        controller = controller,
                        activeContactId = activeContactId,
                        onHaptic = onHaptic
                    )
                } else {
                    SuggestionWordsCluster(
                        controller = controller,
                        onHaptic = onHaptic
                    )
                }
            }
        }

        // Right Circular Mic Button matching Gboard screenshot
        Box(
            modifier = Modifier
                .size(44.dp)
                .testTag("keyboard_topbar_mic_button")
                .clip(CircleShape)
                .clickable {
                    onHaptic()
                    controller.toggleVoiceDictation(onRequestMicPermission)
                },
            contentAlignment = Alignment.Center
        ) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(if (isListening) MaterialTheme.colorScheme.error else palette.suggestionChip),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Default.Mic,
                    contentDescription = stringResource(R.string.cd_voice_key),
                    tint = if (isListening) Color.White else palette.specialKeyText,
                    modifier = Modifier.size(19.dp)
                )
            }
        }
    }
}

@Composable
private fun ToolbarToolsDrawer(
    controller: CboardKeyboardController,
    activeContactId: String?,
    onHaptic: () -> Unit
) {
    val palette = LocalKeyboardPalette.current
    val contacts by controller.contacts.collectAsStateWithLifecycle()
    val initialUi = controller.uiState.value
    val toolsState by remember(controller) {
        controller.uiState.map {
            ToolsDrawerUiSnapshot(
                overlayPanel = it.overlayPanel,
                detectedCipherAvailable = it.detectedCipherAvailable,
                detectedEncryptAlias = it.detectedEncryptAlias,
                detectedEncryptReason = it.detectedEncryptReason
            )
        }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(
        initialValue = ToolsDrawerUiSnapshot(
            overlayPanel = initialUi.overlayPanel,
            detectedCipherAvailable = initialUi.detectedCipherAvailable,
            detectedEncryptAlias = initialUi.detectedEncryptAlias,
            detectedEncryptReason = initialUi.detectedEncryptReason
        )
    )
    val overlayPanel = toolsState.overlayPanel
    val detectedCipherAvailable = toolsState.detectedCipherAvailable
    val activeContact = remember(contacts, activeContactId) {
        contacts.firstOrNull { it.id == activeContactId } ?: contacts.firstOrNull()
    }
    val lockTargetAlias = toolsState.detectedEncryptAlias ?: activeContact?.alias

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        ToolbarIconPill(
            icon = Icons.Default.Lock,
            containerColor = palette.lockKeySurface,
            contentColor = palette.lockKeyContent,
            contentDescription = if (lockTargetAlias != null) {
                "Encrypt message for $lockTargetAlias"
            } else {
                stringResource(R.string.cd_lock_key)
            },
            testTag = "keyboard_lock_key",
            onClick = {
                onHaptic()
                controller.onLockEncryptPressed()
            }
        )

        ToolbarIconPill(
            icon = Icons.Default.LockOpen,
            containerColor = if (detectedCipherAvailable) palette.actionKeySurface else palette.unlockKeySurface,
            contentColor = if (detectedCipherAvailable) palette.actionKeyText else palette.unlockKeyContent,
            contentDescription = stringResource(R.string.cd_unlock_key),
            testTag = "keyboard_unlock_key",
            onClick = {
                onHaptic()
                controller.onUnlockDecryptPressed()
            }
        )

        ToolbarIconPill(
            icon = Icons.Default.ContentPaste,
            containerColor = if (overlayPanel == KeyboardOverlayPanel.CLIPBOARD) palette.actionKeySurface else palette.suggestionChip,
            contentColor = if (overlayPanel == KeyboardOverlayPanel.CLIPBOARD) palette.actionKeyText else palette.keyText,
            contentDescription = stringResource(R.string.cd_clipboard_key),
            testTag = "keyboard_clipboard_key",
            onClick = {
                onHaptic()
                controller.toggleOverlay(KeyboardOverlayPanel.CLIPBOARD)
            }
        )

        ToolbarCryptoPill(
            icon = Icons.Default.Translate,
            label = "EN↔ES",
            containerColor = if (overlayPanel == KeyboardOverlayPanel.TRANSLATE) palette.actionKeySurface else palette.suggestionChip,
            contentColor = if (overlayPanel == KeyboardOverlayPanel.TRANSLATE) palette.actionKeyText else palette.keyText,
            contentDescription = stringResource(R.string.cd_translate_key),
            testTag = "keyboard_translate_key",
            onClick = {
                onHaptic()
                controller.toggleOverlay(KeyboardOverlayPanel.TRANSLATE)
            }
        )

        ToolbarCryptoPill(
            icon = Icons.Default.Key,
            label = "Vault (${contacts.size})",
            containerColor = if (overlayPanel == KeyboardOverlayPanel.VAULT) palette.actionKeySurface else palette.suggestionChip,
            contentColor = if (overlayPanel == KeyboardOverlayPanel.VAULT) palette.actionKeyText else palette.keyText,
            contentDescription = stringResource(R.string.cd_vault_key),
            testTag = "keyboard_vault_key",
            onClick = {
                onHaptic()
                controller.toggleOverlay(KeyboardOverlayPanel.VAULT)
            }
        )

        ToolbarCryptoPill(
            icon = Icons.Default.DeleteSweep,
            label = "Wipe",
            containerColor = palette.suggestionChip,
            contentColor = palette.keyText,
            contentDescription = stringResource(R.string.cd_wipe_clipboard),
            testTag = "keyboard_wipe_clipboard_key",
            onClick = {
                onHaptic()
                controller.onWipeClipboardPressed()
            }
        )
    }
}

@Composable
private fun SuggestionWordsCluster(
    controller: CboardKeyboardController,
    onHaptic: () -> Unit
) {
    val palette = LocalKeyboardPalette.current
    val initial = controller.uiState.value
    val snapshot by remember(controller) {
        controller.uiState
            .map { ToolbarSuggestionsSnapshot(it.wordSuggestions, it.emojiSuggestions, it.glidePreviewWord) }
            .distinctUntilChanged()
    }.collectAsStateWithLifecycle(
        initialValue = ToolbarSuggestionsSnapshot(
            words = initial.wordSuggestions,
            emojis = initial.emojiSuggestions,
            glidePreviewWord = initial.glidePreviewWord
        )
    )

    if (!snapshot.glidePreviewWord.isNullOrBlank()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = palette.actionKeySurface.copy(alpha = 0.22f)
            ) {
                Text(
                    text = snapshot.glidePreviewWord.orEmpty(),
                    color = palette.keyText,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(horizontal = 18.dp, vertical = 6.dp)
                )
            }
        }
    } else {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            snapshot.words.take(3).forEachIndexed { idx, word ->
                if (idx > 0) {
                    Box(
                        modifier = Modifier
                            .width(1.dp)
                            .height(18.dp)
                            .background(palette.specialKeySurface)
                    )
                }
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(36.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .clickable {
                            onHaptic()
                            controller.onSuggestionTapped(word)
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = word,
                        color = palette.keyText,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = if (idx == 0) FontWeight.SemiBold else FontWeight.Normal,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            Box(
                modifier = Modifier
                    .width(1.dp)
                    .height(18.dp)
                    .background(palette.specialKeySurface)
            )

            Row(
                modifier = Modifier.padding(horizontal = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                snapshot.emojis.take(2).forEach { emoji ->
                    Box(
                        modifier = Modifier
                            .size(34.dp)
                            .clip(CircleShape)
                            .clickable {
                                onHaptic()
                                controller.onEmojiTapped(emoji)
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Text(text = emoji, fontSize = 17.sp)
                    }
                }
            }
        }
    }
}

@Composable
private fun KeyboardInlineOverlaySection(
    controller: CboardKeyboardController,
    activeContactId: String?
) {
    val overlayPanel by remember(controller) {
        controller.uiState.map { it.overlayPanel }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = controller.uiState.value.overlayPanel)

    if (overlayPanel == KeyboardOverlayPanel.NONE) return

    val uiState by controller.uiState.collectAsStateWithLifecycle()
    val contacts by controller.contacts.collectAsStateWithLifecycle()
    val activeContact = remember(contacts, activeContactId) {
        contacts.firstOrNull { it.id == activeContactId } ?: contacts.firstOrNull()
    }

    when (overlayPanel) {
        KeyboardOverlayPanel.VAULT -> {
            InlineVaultPanel(
                contacts = contacts,
                activeContactId = activeContact?.id,
                onSelectContact = { controller.selectContact(it) },
                onOpenFullVault = { controller.openMainVault() },
                onClose = { controller.toggleOverlay(KeyboardOverlayPanel.VAULT) }
            )
        }
        KeyboardOverlayPanel.TRANSLATE -> {
            InlineTranslatePanel(
                directionLabel = uiState.translationDirection.label,
                input = uiState.translationInput,
                output = uiState.translationOutput,
                engineLabel = uiState.translationEngineLabel,
                isTranslating = uiState.isTranslating,
                onInputChange = { controller.updateTranslationInput(it) },
                onFlip = { controller.flipTranslationDirection() },
                onTranslate = { controller.runTranslation() },
                onInsert = { controller.insertTranslationOutput() },
                onClose = { controller.toggleOverlay(KeyboardOverlayPanel.TRANSLATE) }
            )
        }
        KeyboardOverlayPanel.CLIPBOARD -> {
            InlineClipboardPanel(
                items = uiState.clipboardHistory,
                onCopyCurrent = { controller.copyCurrentTextToClipboard() },
                onPasteCurrent = { controller.pasteFromClipboard() },
                onPasteItem = { controller.pasteFromClipboard(it) },
                onCopyItem = { controller.copyHistoryItemAsCurrent(it) },
                onRemoveItem = { controller.removeClipboardHistoryItem(it) },
                onWipeAll = { controller.onWipeClipboardPressed() },
                onClose = { controller.toggleOverlay(KeyboardOverlayPanel.CLIPBOARD) }
            )
        }
        KeyboardOverlayPanel.NONE -> Unit
    }
}

@Composable
private fun KeyboardGridSection(
    controller: CboardKeyboardController,
    onHaptic: () -> Unit,
    onGridPositioned: (LayoutCoordinates) -> Unit,
    activePreviewState: MutableState<FastPreviewPayload?>,
    accentPopupState: MutableState<FastAccentPayload?>
) {
    val palette = LocalKeyboardPalette.current
    val initialUi = controller.uiState.value
    val initialPrefs = controller.preferences.value
    val gridConfigFlow = remember(controller) {
        combine(controller.uiState, controller.preferences) { ui, p ->
            GridRenderConfig(
                page = ui.page,
                shift = ui.shift,
                showNumberRow = p.showNumberRow,
                language = p.activeLanguage,
                gestureEnabled = p.gestureTypingEnabled,
                lowRamGoMode = p.lowRamGoMode
            )
        }.distinctUntilChanged()
    }
    val gridConfig by gridConfigFlow.collectAsStateWithLifecycle(
        initialValue = GridRenderConfig(
            page = initialUi.page,
            shift = initialUi.shift,
            showNumberRow = initialPrefs.showNumberRow,
            language = initialPrefs.activeLanguage,
            gestureEnabled = initialPrefs.gestureTypingEnabled,
            lowRamGoMode = initialPrefs.lowRamGoMode
        )
    )

    val latestPage by rememberUpdatedState(gridConfig.page)
    val latestOnHaptic by rememberUpdatedState(onHaptic)

    if (gridConfig.page == KeyboardPage.EMOJI) {
        EmojiPickerBoard(
            onEmojiSelected = {
                onHaptic()
                controller.onEmojiTapped(it)
            },
            onBackToLetters = { controller.onPageChange(KeyboardPage.LETTERS) },
            onBackspace = {
                onHaptic()
                controller.onBackspacePressed()
            }
        )
    } else {
        AndroidView(
            modifier = Modifier
                .fillMaxWidth()
                .onGloballyPositioned(onGridPositioned),
            factory = { ctx ->
                FastKeyboardGridView(ctx).apply {
                    onExecuteAction = { action ->
                        when (action) {
                            is FastGridAction.CharKey -> controller.onKeyPressed(action.rawKey)
                            FastGridAction.ShiftOrSym -> when (latestPage) {
                                KeyboardPage.LETTERS -> controller.onShiftToggle()
                                KeyboardPage.SYMBOLS_1 -> controller.onPageChange(KeyboardPage.SYMBOLS_2)
                                KeyboardPage.SYMBOLS_2 -> controller.onPageChange(KeyboardPage.SYMBOLS_1)
                                KeyboardPage.EMOJI -> Unit
                            }
                            FastGridAction.Backspace -> controller.onBackspacePressed()
                            FastGridAction.SymbolsToggle -> {
                                val next = if (latestPage == KeyboardPage.LETTERS) {
                                    KeyboardPage.SYMBOLS_1
                                } else {
                                    KeyboardPage.LETTERS
                                }
                                controller.onPageChange(next)
                            }
                            FastGridAction.Emoji -> controller.onPageChange(KeyboardPage.EMOJI)
                            FastGridAction.Space -> controller.onSpacePressed()
                            FastGridAction.Enter -> controller.onEnterPressed()
                        }
                    }
                    onCycleLanguage = { controller.cycleLanguage() }
                    onKeyHaptic = { latestOnHaptic() }
                    onPreviewChanged = { payload ->
                        if (activePreviewState.value != payload) {
                            activePreviewState.value = payload
                        }
                    }
                    onAccentPopupChanged = { payload ->
                        accentPopupState.value = payload
                    }
                    onAccentPicked = { out ->
                        controller.onKeyPressed(out)
                    }
                    onLiveGlideMove = { points, bounds ->
                        controller.scheduleLiveGlidePreview(points, bounds.toMap())
                    }
                    onGlideFinish = { points, bounds, fallbackChar ->
                        val candidates = controller.decodeGlide(points, bounds)
                        if (candidates.isNotEmpty()) {
                            latestOnHaptic()
                            controller.onGlideCompleted(candidates)
                        } else {
                            controller.updateGlidePreview(null)
                            if (fallbackChar != null) {
                                controller.onKeyPressed(fallbackChar.rawKey)
                            }
                        }
                    }
                }
            },
            update = { view ->
                view.updateState(
                    page = gridConfig.page,
                    shift = gridConfig.shift,
                    showNumberRow = gridConfig.showNumberRow,
                    language = gridConfig.language,
                    gestureEnabled = gridConfig.gestureEnabled,
                    palette = palette,
                    lowRamGoMode = gridConfig.lowRamGoMode
                )
            }
        )
    }
}

@Composable
private fun BoxScope.KeyPreviewOverlayLayer(
    previewState: State<FastPreviewPayload?>,
    boardCoordsState: State<LayoutCoordinates?>,
    gridCoordsState: State<LayoutCoordinates?>,
    boardWidthPx: Float
) {
    val palette = LocalKeyboardPalette.current
    val density = LocalDensity.current
    val previewW = with(density) { 46.dp.toPx() }
    val previewH = with(density) { 54.dp.toPx() }
    val gapPx = with(density) { 8.dp.toPx() }
    val cornerPx = with(density) { 12.dp.toPx() }
    val shadowDy = with(density) { 2.dp.toPx() }
    val textSizePx = with(density) { 25.sp.toPx() }

    val glyphPaint = remember(palette.keyText, textSizePx) {
        android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = android.graphics.Paint.Align.CENTER
            typeface = android.graphics.Typeface.DEFAULT
            textSize = textSizePx
            color = palette.keyText.toArgb()
        }
    }

    Canvas(modifier = Modifier.matchParentSize()) {
        val preview = previewState.value ?: return@Canvas
        val b = boardCoordsState.value
        val g = gridCoordsState.value
        val gridRelOffset = if (b != null && g != null && b.isAttached && g.isAttached) {
            g.positionInRoot() - b.positionInRoot()
        } else Offset.Zero

        val left = (gridRelOffset.x + preview.rectInGrid.center.x - previewW / 2f)
            .coerceIn(4f, (boardWidthPx - previewW - 4f).coerceAtLeast(4f))
        val top = (gridRelOffset.y + preview.rectInGrid.top - previewH - gapPx)
            .coerceAtLeast(2f)
        val cr = CornerRadius(cornerPx, cornerPx)

        if (palette.keyShadow.alpha > 0f) {
            drawRoundRect(
                color = palette.keyShadow.copy(alpha = 0.45f),
                topLeft = Offset(left, top + shadowDy),
                size = Size(previewW, previewH),
                cornerRadius = cr
            )
        }
        drawRoundRect(
            color = palette.keySurface,
            topLeft = Offset(left, top),
            size = Size(previewW, previewH),
            cornerRadius = cr
        )
        val fm = glyphPaint.fontMetrics
        val baselineY = top + previewH * 0.5f - (fm.ascent + fm.descent) * 0.5f
        drawContext.canvas.nativeCanvas.drawText(
            preview.label,
            left + previewW * 0.5f,
            baselineY,
            glyphPaint
        )
    }
}

@Composable
private fun AccentPopupOverlayLayer(
    controller: CboardKeyboardController,
    accentPopupState: MutableState<FastAccentPayload?>,
    boardCoordsState: State<LayoutCoordinates?>,
    gridCoordsState: State<LayoutCoordinates?>,
    boardWidthPx: Float,
    onPickAccent: (String) -> Unit
) {
    val popup = accentPopupState.value ?: return
    val shift by remember(controller) {
        controller.uiState.map { it.shift }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = controller.uiState.value.shift)
    val palette = LocalKeyboardPalette.current
    val density = LocalDensity.current
    val b = boardCoordsState.value
    val g = gridCoordsState.value
    val gridRelOffset = if (b != null && g != null && b.isAttached && g.isAttached) {
        g.positionInRoot() - b.positionInRoot()
    } else Offset.Zero

    val itemSizePx = with(density) { 38.dp.toPx() }
    val spacingPx = with(density) { 4.dp.toPx() }
    val padPx = with(density) { 12.dp.toPx() }
    val barW = popup.options.size * itemSizePx + (popup.options.size - 1).coerceAtLeast(0) * spacingPx + padPx
    val barH = with(density) { 48.dp.toPx() }
    val gapPx = with(density) { 8.dp.toPx() }
    val targetX = (gridRelOffset.x + popup.anchorRectInGrid.center.x - barW / 2f)
        .coerceIn(6f, (boardWidthPx - barW - 6f).coerceAtLeast(6f))
    val targetY = (gridRelOffset.y + popup.anchorRectInGrid.top - barH - gapPx)
        .coerceAtLeast(2f)

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = palette.toolbarBackground,
        shadowElevation = 8.dp,
        border = BorderStroke(1.dp, palette.specialKeySurface),
        modifier = Modifier
            .offset { IntOffset(targetX.roundToInt(), targetY.roundToInt()) }
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 5.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            popup.options.forEachIndexed { idx, ch ->
                val out = if (shift != ShiftState.OFF) ch.uppercase() else ch
                val isSelected = idx == popup.selectedIndex
                Surface(
                    onClick = {
                        onPickAccent(out)
                        accentPopupState.value = null
                    },
                    shape = RoundedCornerShape(9.dp),
                    color = if (isSelected) palette.actionKeySurface else palette.keySurface
                ) {
                    Box(
                        modifier = Modifier.size(38.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = out,
                            color = if (isSelected) palette.actionKeyText else palette.keyText,
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CboardToolsTriangleButton(
    isExpanded: Boolean,
    onClick: () -> Unit
) {
    val palette = LocalKeyboardPalette.current
    val rotation by animateFloatAsState(
        targetValue = if (isExpanded) 180f else 0f,
        animationSpec = tween(durationMillis = 160),
        label = "cboard_triangle_rotation"
    )
    val tint = if (isExpanded) palette.actionKeySurface else palette.specialKeyText

    Box(
        modifier = Modifier
            .size(44.dp)
            .clip(CircleShape)
            .clickable(onClick = onClick)
            .testTag("keyboard_tools_triangle_button"),
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .size(34.dp)
                .clip(CircleShape)
                .background(
                    if (isExpanded) palette.actionKeySurface.copy(alpha = 0.16f)
                    else Color.Transparent
                ),
            contentAlignment = Alignment.Center
        ) {
            Canvas(
                modifier = Modifier
                    .size(18.dp)
                    .graphicsLayer { rotationZ = rotation }
            ) {
                val w = size.width
                val h = size.height
                val outer = Path().apply {
                    moveTo(w * 0.5f, h * 0.12f)
                    lineTo(w * 0.90f, h * 0.84f)
                    lineTo(w * 0.10f, h * 0.84f)
                    close()
                }
                drawPath(
                    path = outer,
                    color = tint,
                    style = Stroke(
                        width = 4.2f,
                        cap = StrokeCap.Round,
                        join = StrokeJoin.Round
                    )
                )
                drawCircle(
                    color = if (isExpanded) palette.actionKeySurface else palette.actionKeySurface.copy(alpha = 0.85f),
                    radius = w * 0.11f,
                    center = Offset(w * 0.5f, h * 0.60f)
                )
            }
        }
    }
}
