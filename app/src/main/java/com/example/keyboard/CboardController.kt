package com.example.keyboard

import com.example.ai.GeminiTranslationService
import com.example.ai.TranslationDirection
import com.example.ai.TranslationResult
import com.example.crypto.DecryptionResult
import com.example.data.CboardPreferences
import com.example.data.CboardPreferencesRepository
import com.example.data.CboardVaultRepository
import com.example.data.KeyboardLanguage
import com.example.data.VaultContact
import com.example.voice.VoiceInputController
import com.example.voice.VoiceInputState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Abstraction over the active text target (either Android InputConnection in CboardImeService
 * or the in-app Compose Sandbox TextFieldState).
 */
interface CboardTextTarget {
    fun getCurrentText(): String
    fun getCurrentWordPrefix(): String
    fun getLastWord(): String
    fun commitText(text: String)
    fun replaceCurrentWord(replacement: String)
    fun replaceAllText(newText: String)
    fun deleteBack()
    fun sendEnterOrSubmit()
    fun getSelectedText(): String? = null
    fun getClipboardText(): String?
    fun copyToClipboard(label: String, text: String)
    fun copyPlainToClipboard(label: String, text: String) {
        copyToClipboard(label, text)
    }
    fun clearClipboard() {}

    fun isEmpty(): Boolean = getCurrentText().isEmpty()
    fun endsSentenceBeforeCursor(): Boolean {
        val trimmed = getCurrentText().trimEnd()
        return trimmed.endsWith(".") || trimmed.endsWith("!") || trimmed.endsWith("?")
    }
    fun endsWithWhitespace(): Boolean {
        val t = getCurrentText()
        return t.isEmpty() || t.last().isWhitespace()
    }
    fun canConvertDoubleSpaceToPeriod(): Boolean {
        val t = getCurrentText()
        if (t.length < 2 || t.last() != ' ') return false
        val prev = t[t.length - 2]
        return prev.isLetterOrDigit() || prev == ')' || prev == ']' || prev == '"' || prev == '\'' || prev == '%'
    }
    fun replaceTrailingSpaceWithPeriodSpace() {
        val t = getCurrentText()
        if (t.endsWith(" ")) {
            replaceAllText(t.dropLast(1) + ". ")
        } else {
            commitText(". ")
        }
    }
    fun undoAutoCorrect(committedTextWithSuffix: String, originalWord: String): Boolean {
        val t = getCurrentText()
        if (!t.endsWith(committedTextWithSuffix)) return false
        replaceAllText(t.dropLast(committedTextWithSuffix.length) + originalWord)
        return true
    }
}

enum class KeyboardOverlayPanel {
    NONE,
    VAULT,
    TRANSLATE,
    CLIPBOARD
}

data class DecryptedMessageBlip(
    val plaintext: String,
    val contactAlias: String,
    val pairTag: String,
    val expiresAtMs: Long = 0L,
    val autoHideSeconds: Int = 0
)

data class AutoCorrectRecord(
    val originalWord: String,
    val correctedWord: String,
    val suffix: String = " "
)

data class KeyboardUiState(
    val page: KeyboardPage = KeyboardPage.LETTERS,
    val shift: ShiftState = ShiftState.ONCE,
    val wordSuggestions: List<String> = emptyList(),
    val emojiSuggestions: List<String> = listOf("😊", "👍", "🔒"),
    val overlayPanel: KeyboardOverlayPanel = KeyboardOverlayPanel.NONE,
    val translationDirection: TranslationDirection = TranslationDirection.EN_TO_ES,
    val translationInput: String = "",
    val translationOutput: String = "",
    val translationEngineLabel: String = "",
    val isTranslating: Boolean = false,
    val statusMessage: String? = null,
    val statusIsError: Boolean = false,
    val detectedCipherAvailable: Boolean = false,
    val detectedEncryptAlias: String? = null,
    val detectedEncryptReason: String? = null,
    val clipboardHistory: List<String> = emptyList(),
    val decryptedBlip: DecryptedMessageBlip? = null,
    val isToolsExpanded: Boolean = false,
    val glidePreviewWord: String? = null
)

class CboardKeyboardController(
    private val scope: CoroutineScope,
    private val vaultRepo: CboardVaultRepository,
    private val prefsRepo: CboardPreferencesRepository,
    private val translator: GeminiTranslationService,
    val voiceController: VoiceInputController,
    private val textTarget: CboardTextTarget,
    private val onOpenMainAppVault: () -> Unit = {}
) {
    private val _uiState = MutableStateFlow(KeyboardUiState())
    val uiState: StateFlow<KeyboardUiState> = _uiState.asStateFlow()

    val preferences: StateFlow<CboardPreferences> = prefsRepo.preferences
        .stateIn(scope, SharingStarted.Eagerly, CboardPreferences())

    val contacts: StateFlow<List<VaultContact>> = vaultRepo.contacts
        .stateIn(scope, SharingStarted.Eagerly, emptyList())

    val voiceState: StateFlow<VoiceInputState> = voiceController.state

    private val personalWordsMap: StateFlow<Map<String, Int>> = combine(
        vaultRepo.dictionaryWords,
        preferences
    ) { words, prefs ->
        words.filter { it.languageCode == prefs.activeLanguage.code }
            .associate { it.word to it.frequency }
    }.flowOn(Dispatchers.Default)
        .stateIn(scope, SharingStarted.Eagerly, emptyMap())

    private val predictionDebouncer = TypingPredictionDebouncer(
        scope = scope,
        dispatcher = Dispatchers.Default,
        debounceMs = 130L,
        maxWaitMs = 350L
    )
    private val doubleSpaceTracker = DoubleSpacePeriodTracker()
    private val bufferedWord = StringBuilder(24)
    private var lastCompletedWord: String = ""
    private var lastAutoCorrectRecord: AutoCorrectRecord? = null
    private var suppressedAutoCorrectWord: String? = null
    private var activePrefixValid: Boolean = false
    private var lastCommittedNonSpaceChar: Char? = null
    private var knownFieldEmpty: Boolean = false
    private var liveGlideJob: Job? = null
    private var clipboardWipeJob: Job? = null
    private var decryptedBlipAutoHideJob: Job? = null
    private var lastDecryptedContactId: String? = null
    private var manualSelectClipboardSnapshot: String? = null

    private sealed interface EncryptAutoDetect {
        data class ContactMatch(val contact: VaultContact, val reason: String) : EncryptAutoDetect
        data class KeyBundleMatch(
            val bundle: com.example.crypto.ParsedKeyBundle,
            val rawSource: String,
            val fromDraft: Boolean
        ) : EncryptAutoDetect
        data object None : EncryptAutoDetect
    }

    companion object {
        const val AUTO_HIDE_DECRYPTED_MS = 15_000L
    }

    init {
        refreshSuggestions()
    }

    fun refreshSuggestions() {
        val prefs = preferences.value
        val prefix = textTarget.getCurrentWordPrefix()
        val lastWord = textTarget.getLastWord()
        var words = GestureTypingEngine.predictForPrefix(
            prefix = prefix,
            language = prefs.activeLanguage,
            personalWords = personalWordsMap.value
        )
        if (prefix.isNotEmpty() && prefs.autoCorrectEnabled) {
            val autoCorrect = KeyboardDictionaries.findAutoCorrection(
                typedWord = prefix,
                language = prefs.activeLanguage,
                personalWords = personalWordsMap.value
            )
            if (autoCorrect != null) {
                words = listOf(autoCorrect) + words.filter { it != autoCorrect }
            }
        }
        val emojis = KeyboardDictionaries.predictEmojis(prefix, lastWord)
        val currentAll = textTarget.getCurrentText()
        val clip = textTarget.getClipboardText().orEmpty()
        val hasCipher = vaultRepo.crypto.extractCipherEnvelope(currentAll) != null ||
            (prefs.autoDecryptClipboard && vaultRepo.crypto.extractCipherEnvelope(clip) != null) ||
            (vaultRepo.crypto.extractPublicKeyBundle(clip) != null && !isOwnPublicKeyBundle(clip))
        val detectedEncrypt = resolveEncryptAutoDetect(currentAll, clip)
        val detectedAlias = when (detectedEncrypt) {
            is EncryptAutoDetect.ContactMatch -> detectedEncrypt.contact.alias
            is EncryptAutoDetect.KeyBundleMatch -> detectedEncrypt.bundle.displayName
            EncryptAutoDetect.None -> null
        }
        val detectedReason = when (detectedEncrypt) {
            is EncryptAutoDetect.ContactMatch -> detectedEncrypt.reason
            is EncryptAutoDetect.KeyBundleMatch -> "auto key bundle"
            EncryptAutoDetect.None -> null
        }

        bufferedWord.setLength(0)
        bufferedWord.append(prefix)
        lastCompletedWord = lastWord
        activePrefixValid = true
        lastCommittedNonSpaceChar = currentAll.trimEnd().lastOrNull()
        knownFieldEmpty = currentAll.isEmpty()
        doubleSpaceTracker.reset()

        val shouldArmShift = currentAll.isEmpty() || textTarget.endsSentenceBeforeCursor()
        val nextShift = if (shouldArmShift && _uiState.value.shift == ShiftState.OFF) {
            ShiftState.ONCE
        } else {
            _uiState.value.shift
        }

        _uiState.update {
            val updatedHistory = if (clip.isNotBlank() && it.clipboardHistory.firstOrNull() != clip) {
                (listOf(clip) + it.clipboardHistory.filter { existing -> existing != clip }).take(15)
            } else {
                it.clipboardHistory
            }
            it.copy(
                wordSuggestions = words,
                emojiSuggestions = emojis,
                detectedCipherAvailable = hasCipher,
                detectedEncryptAlias = detectedAlias,
                detectedEncryptReason = detectedReason,
                clipboardHistory = updatedHistory,
                shift = nextShift
            )
        }
    }

    /**
     * Debounced, non-blocking prediction refresh used on every keystroke.
     * Coalesces rapid bursts (130ms debounce, 350ms max wait) and uses in-memory
     * bufferedWord/lastCompletedWord to avoid Binder IPC jank while typing fast.
     */
    private fun scheduleTypingPredictions() {
        val cachedPrefix = bufferedWord.toString()
        val cachedLastWord = lastCompletedWord
        val canUseCache = activePrefixValid
        predictionDebouncer.submit(System.currentTimeMillis()) {
            val prefs = preferences.value
            val prefix = if (canUseCache) cachedPrefix else textTarget.getCurrentWordPrefix()
            val lastWord = if (prefix.isEmpty()) {
                if (canUseCache) cachedLastWord else textTarget.getLastWord()
            } else {
                ""
            }
            val personal = personalWordsMap.value
            var words = GestureTypingEngine.predictForPrefix(
                prefix = prefix,
                language = prefs.activeLanguage,
                personalWords = personal
            )
            if (prefix.isNotEmpty() && prefs.autoCorrectEnabled) {
                val autoCorrect = KeyboardDictionaries.findAutoCorrection(
                    typedWord = prefix,
                    language = prefs.activeLanguage,
                    personalWords = personal
                )
                if (autoCorrect != null) {
                    words = listOf(autoCorrect) + words.filter { it != autoCorrect }
                }
            }
            val emojis = KeyboardDictionaries.predictEmojis(prefix, lastWord)
            _uiState.update { current ->
                if (current.wordSuggestions == words && current.emojiSuggestions == emojis) {
                    current
                } else {
                    current.copy(
                        wordSuggestions = words,
                        emojiSuggestions = emojis
                    )
                }
            }
        }
    }

    fun toggleToolsDrawer() {
        val nextExpanded = !_uiState.value.isToolsExpanded
        _uiState.update { current ->
            current.copy(
                isToolsExpanded = nextExpanded,
                overlayPanel = if (!nextExpanded) KeyboardOverlayPanel.NONE else current.overlayPanel
            )
        }
        if (nextExpanded) {
            refreshSuggestions()
        }
    }

    fun updateGlidePreview(word: String?) {
        liveGlideJob?.cancel()
        if (_uiState.value.glidePreviewWord != word) {
            _uiState.update { it.copy(glidePreviewWord = word) }
        }
    }

    fun scheduleLiveGlidePreview(
        points: List<androidx.compose.ui.geometry.Offset>,
        keyBounds: Map<String, androidx.compose.ui.geometry.Rect>
    ) {
        if (!preferences.value.gestureTypingEnabled || points.size < 2) return
        val lang = preferences.value.activeLanguage
        val personal = personalWordsMap.value
        val capFirst = _uiState.value.shift != ShiftState.OFF
        liveGlideJob?.cancel()
        liveGlideJob = scope.launch(Dispatchers.Default) {
            val preview = GestureTypingEngine.decodeGlidePath(
                points = points,
                keyBounds = keyBounds,
                language = lang,
                personalWords = personal,
                capitalizeFirst = capFirst
            ).firstOrNull()
            if (_uiState.value.glidePreviewWord != preview) {
                _uiState.update { it.copy(glidePreviewWord = preview) }
            }
        }
    }

    fun onKeyPressed(rawKey: String) {
        lastAutoCorrectRecord = null
        doubleSpaceTracker.reset()
        knownFieldEmpty = false
        val state = _uiState.value
        val output = if (state.page == KeyboardPage.LETTERS && state.shift != ShiftState.OFF) {
            rawKey.uppercase()
        } else {
            rawKey
        }

        val isAutoCorrectPunctuation = output == "," || output == "!" || output == "?" || output == ";"
        if (isAutoCorrectPunctuation && preferences.value.autoCorrectEnabled) {
            val typed = if (bufferedWord.isNotEmpty()) bufferedWord.toString() else textTarget.getCurrentWordPrefix()
            val allow = typed.isNotEmpty() && typed != suppressedAutoCorrectWord
            suppressedAutoCorrectWord = null
            if (allow) {
                val correction = KeyboardDictionaries.findAutoCorrection(
                    typedWord = typed,
                    language = preferences.value.activeLanguage,
                    personalWords = personalWordsMap.value
                )
                if (correction != null && correction != typed) {
                    textTarget.replaceCurrentWord("$correction$output")
                    lastAutoCorrectRecord = AutoCorrectRecord(
                        originalWord = typed,
                        correctedWord = correction,
                        suffix = output
                    )
                    lastCompletedWord = correction
                    lastCommittedNonSpaceChar = output.lastOrNull()
                    bufferedWord.setLength(0)
                    activePrefixValid = true
                    scheduleTypingPredictions()
                    return
                }
            }
        }

        suppressedAutoCorrectWord = null
        textTarget.commitText(output)

        if (output.length == 1) {
            val ch = output[0]
            if (ch.isLetter() || ch == '\'' || ch == '-') {
                bufferedWord.append(ch)
            } else {
                if (bufferedWord.isNotEmpty()) {
                    lastCompletedWord = bufferedWord.toString()
                }
                bufferedWord.setLength(0)
            }
            if (!ch.isWhitespace()) {
                lastCommittedNonSpaceChar = ch
            }
        } else {
            if (bufferedWord.isNotEmpty()) {
                lastCompletedWord = bufferedWord.toString()
            }
            bufferedWord.setLength(0)
            output.lastOrNull()?.takeIf { !it.isWhitespace() }?.let {
                lastCommittedNonSpaceChar = it
            }
        }
        activePrefixValid = true

        if (state.shift == ShiftState.ONCE && rawKey.any { it.isLetter() }) {
            _uiState.update { it.copy(shift = ShiftState.OFF) }
        }
        scheduleTypingPredictions()
    }

    fun onSpacePressed(nowMs: Long = System.currentTimeMillis()) {
        if (doubleSpaceTracker.isDoubleSpaceCandidate(nowMs) && textTarget.canConvertDoubleSpaceToPeriod()) {
            lastAutoCorrectRecord = null
            suppressedAutoCorrectWord = null
            textTarget.replaceTrailingSpaceWithPeriodSpace()
            doubleSpaceTracker.recordConvertedPeriod()
            if (bufferedWord.isNotEmpty()) {
                lastCompletedWord = bufferedWord.toString()
            }
            bufferedWord.setLength(0)
            activePrefixValid = true
            lastCommittedNonSpaceChar = '.'
            knownFieldEmpty = false
            val current = _uiState.value
            if (current.page == KeyboardPage.LETTERS && current.shift == ShiftState.OFF) {
                _uiState.update { it.copy(shift = ShiftState.ONCE) }
            }
            scheduleTypingPredictions()
            return
        }

        val typed = if (bufferedWord.isNotEmpty()) bufferedWord.toString() else textTarget.getCurrentWordPrefix()
        val allowAutoCorrect = preferences.value.autoCorrectEnabled &&
            typed.isNotEmpty() &&
            typed != suppressedAutoCorrectWord
        suppressedAutoCorrectWord = null

        if (allowAutoCorrect) {
            val correction = KeyboardDictionaries.findAutoCorrection(
                typedWord = typed,
                language = preferences.value.activeLanguage,
                personalWords = personalWordsMap.value
            )
            if (correction != null && correction != typed) {
                textTarget.replaceCurrentWord("$correction ")
                lastAutoCorrectRecord = AutoCorrectRecord(
                    originalWord = typed,
                    correctedWord = correction,
                    suffix = " "
                )
                lastCompletedWord = correction
                lastCommittedNonSpaceChar = correction.lastOrNull()
                bufferedWord.setLength(0)
                activePrefixValid = true
                knownFieldEmpty = false
                doubleSpaceTracker.recordNormalSpace(nowMs)

                val current = _uiState.value
                if (current.page == KeyboardPage.LETTERS && current.shift == ShiftState.OFF) {
                    val prev = lastCommittedNonSpaceChar
                    val sentenceEnded = if (prev != null) {
                        prev == '.' || prev == '!' || prev == '?'
                    } else {
                        textTarget.endsSentenceBeforeCursor()
                    }
                    if (sentenceEnded) {
                        _uiState.update { it.copy(shift = ShiftState.ONCE) }
                    }
                }
                scheduleTypingPredictions()
                return
            }
        }
        lastAutoCorrectRecord = null

        textTarget.commitText(" ")
        doubleSpaceTracker.recordNormalSpace(nowMs)
        knownFieldEmpty = false
        if (bufferedWord.isNotEmpty()) {
            lastCompletedWord = bufferedWord.toString()
        }
        bufferedWord.setLength(0)
        activePrefixValid = true

        val current = _uiState.value
        if (current.page == KeyboardPage.LETTERS && current.shift == ShiftState.OFF) {
            val prev = lastCommittedNonSpaceChar
            val sentenceEnded = if (prev != null) {
                prev == '.' || prev == '!' || prev == '?'
            } else {
                textTarget.endsSentenceBeforeCursor()
            }
            if (sentenceEnded) {
                _uiState.update { it.copy(shift = ShiftState.ONCE) }
            }
        }
        scheduleTypingPredictions()
    }

    fun onBackspacePressed() {
        val autoCorrect = lastAutoCorrectRecord
        if (autoCorrect != null) {
            lastAutoCorrectRecord = null
            doubleSpaceTracker.reset()
            val committed = autoCorrect.correctedWord + autoCorrect.suffix
            if (textTarget.undoAutoCorrect(committed, autoCorrect.originalWord)) {
                suppressedAutoCorrectWord = autoCorrect.originalWord
                bufferedWord.setLength(0)
                bufferedWord.append(autoCorrect.originalWord)
                lastCompletedWord = ""
                lastCommittedNonSpaceChar = autoCorrect.originalWord.lastOrNull()
                activePrefixValid = true
                knownFieldEmpty = false
                scheduleTypingPredictions()
                return
            }
        }

        suppressedAutoCorrectWord = null
        doubleSpaceTracker.reset()
        textTarget.deleteBack()
        lastCommittedNonSpaceChar = null

        if (bufferedWord.isNotEmpty()) {
            bufferedWord.deleteCharAt(bufferedWord.length - 1)
            knownFieldEmpty = false
            activePrefixValid = true
        } else {
            activePrefixValid = knownFieldEmpty
        }
        if (bufferedWord.isEmpty() && !knownFieldEmpty) {
            if (textTarget.isEmpty()) {
                knownFieldEmpty = true
                activePrefixValid = true
                lastCompletedWord = ""
                if (_uiState.value.shift != ShiftState.ONCE) {
                    _uiState.update { it.copy(shift = ShiftState.ONCE) }
                }
            }
        }
        scheduleTypingPredictions()
    }

    fun onEnterPressed() {
        lastAutoCorrectRecord = null
        suppressedAutoCorrectWord = null
        doubleSpaceTracker.reset()
        bufferedWord.setLength(0)
        lastCompletedWord = ""
        activePrefixValid = true
        lastCommittedNonSpaceChar = null
        textTarget.sendEnterOrSubmit()
        scheduleTypingPredictions()
    }

    fun onShiftToggle() {
        _uiState.update { current ->
            val next = when (current.shift) {
                ShiftState.OFF -> ShiftState.ONCE
                ShiftState.ONCE -> ShiftState.CAPS_LOCK
                ShiftState.CAPS_LOCK -> ShiftState.OFF
            }
            current.copy(shift = next)
        }
    }

    fun onPageChange(page: KeyboardPage) {
        _uiState.update { it.copy(page = page) }
    }

    fun onSuggestionTapped(word: String) {
        lastAutoCorrectRecord = null
        doubleSpaceTracker.reset()
        bufferedWord.setLength(0)
        lastCompletedWord = word
        activePrefixValid = true
        lastCommittedNonSpaceChar = word.lastOrNull()
        knownFieldEmpty = false

        val prefix = textTarget.getCurrentWordPrefix()
        if (prefix.isNotEmpty()) {
            textTarget.replaceCurrentWord("$word ")
        } else {
            textTarget.commitText("$word ")
        }
        if (_uiState.value.shift == ShiftState.ONCE) {
            _uiState.update { it.copy(shift = ShiftState.OFF) }
        }
        scheduleTypingPredictions()
    }

    fun onEmojiTapped(emoji: String) {
        lastAutoCorrectRecord = null
        doubleSpaceTracker.reset()
        bufferedWord.setLength(0)
        activePrefixValid = true
        lastCommittedNonSpaceChar = null
        knownFieldEmpty = false
        textTarget.commitText(emoji)
        scheduleTypingPredictions()
    }

    fun onGlideCompleted(candidates: List<String>) {
        lastAutoCorrectRecord = null
        doubleSpaceTracker.reset()
        bufferedWord.setLength(0)
        val best = candidates.firstOrNull()
        if (best == null) {
            _uiState.update { it.copy(glidePreviewWord = null) }
            return
        }
        lastCompletedWord = best
        activePrefixValid = true
        lastCommittedNonSpaceChar = best.lastOrNull()
        knownFieldEmpty = false
        val prefix = if (!textTarget.endsWithWhitespace()) " " else ""
        textTarget.commitText("$prefix$best ")
        _uiState.update { current ->
            current.copy(
                wordSuggestions = candidates,
                glidePreviewWord = null,
                shift = if (current.shift == ShiftState.ONCE) ShiftState.OFF else current.shift
            )
        }
        scheduleTypingPredictions()
    }

    fun decodeGlide(points: List<androidx.compose.ui.geometry.Offset>, keyBounds: Map<String, androidx.compose.ui.geometry.Rect>): List<String> {
        if (!preferences.value.gestureTypingEnabled) return emptyList()
        return GestureTypingEngine.decodeGlidePath(
            points = points,
            keyBounds = keyBounds,
            language = preferences.value.activeLanguage,
            personalWords = personalWordsMap.value,
            capitalizeFirst = _uiState.value.shift != ShiftState.OFF
        )
    }

    fun cycleLanguage() {
        val all = KeyboardLanguage.entries
        val next = all[(all.indexOf(preferences.value.activeLanguage) + 1) % all.size]
        scope.launch {
            prefsRepo.setActiveLanguage(next)
            setStatus("Switched to ${next.displayName}", isError = false)
            refreshSuggestions()
        }
    }

    fun selectLanguage(language: KeyboardLanguage) {
        scope.launch {
            prefsRepo.setActiveLanguage(language)
            setStatus("Language: ${language.displayName}", isError = false)
            refreshSuggestions()
        }
    }

    fun toggleOverlay(panel: KeyboardOverlayPanel) {
        val next = if (_uiState.value.overlayPanel == panel) KeyboardOverlayPanel.NONE else panel
        val prefill = if (next == KeyboardOverlayPanel.TRANSLATE) textTarget.getCurrentText() else _uiState.value.translationInput
        _uiState.value = _uiState.value.copy(
            overlayPanel = next,
            translationInput = prefill
        )
        if (next == KeyboardOverlayPanel.CLIPBOARD) {
            refreshSuggestions()
        }
    }

    fun selectContact(contact: VaultContact) {
        manualSelectClipboardSnapshot = textTarget.getClipboardText()
        lastDecryptedContactId = null
        scope.launch {
            prefsRepo.setActiveContactId(contact.id)
            _uiState.value = _uiState.value.copy(overlayPanel = KeyboardOverlayPanel.NONE)
            refreshSuggestions()
            setStatus("Encrypting for ${contact.alias} (AES-256)", isError = false)
        }
    }

    fun notifyDecryptedContact(contactId: String) {
        lastDecryptedContactId = contactId
        manualSelectClipboardSnapshot = null
        refreshSuggestions()
    }

    fun openMainVault() {
        _uiState.value = _uiState.value.copy(overlayPanel = KeyboardOverlayPanel.NONE)
        onOpenMainAppVault()
    }

    private fun isOwnPublicKeyBundle(raw: String): Boolean {
        val parsed = vaultRepo.crypto.extractPublicKeyBundle(raw) ?: return false
        return parsed.publicKeyBase64 == vaultRepo.crypto.getMyPublicKeyBase64()
    }

    private fun resolveEncryptAutoDetect(draft: String, clipboard: String): EncryptAutoDetect {
        val list = contacts.value
        val clipboardOverridden = manualSelectClipboardSnapshot != null && clipboard == manualSelectClipboardSnapshot

        // 1. Auto-detect CBKEY1 public key bundle in clipboard (unless user manually picked another contact afterward)
        if (!clipboardOverridden && clipboard.isNotBlank()) {
            val parsedClipKey = vaultRepo.crypto.extractPublicKeyBundle(clipboard)
            if (parsedClipKey != null && parsedClipKey.publicKeyBase64 != vaultRepo.crypto.getMyPublicKeyBase64()) {
                val clipPairTag = vaultRepo.crypto.computePairTag(parsedClipKey.publicKeyBase64)
                val existing = list.firstOrNull { it.pairTag.equals(clipPairTag, ignoreCase = true) }
                return if (existing != null) {
                    EncryptAutoDetect.ContactMatch(existing, "clipboard key")
                } else {
                    EncryptAutoDetect.KeyBundleMatch(parsedClipKey, clipboard, fromDraft = false)
                }
            }
        }

        // 2. Auto-detect CBKEY1 public key bundle pasted directly in draft text
        if (draft.isNotBlank()) {
            val parsedDraftKey = vaultRepo.crypto.extractPublicKeyBundle(draft)
            if (parsedDraftKey != null && parsedDraftKey.publicKeyBase64 != vaultRepo.crypto.getMyPublicKeyBase64()) {
                val draftPairTag = vaultRepo.crypto.computePairTag(parsedDraftKey.publicKeyBase64)
                val existing = list.firstOrNull { it.pairTag.equals(draftPairTag, ignoreCase = true) }
                val remainder = draft.replace(Regex("CBKEY1:[A-Za-z0-9_-]+:[A-Za-z0-9]+:[A-Za-z0-9_-]+"), "").trim()
                return if (existing != null && remainder.isNotEmpty()) {
                    EncryptAutoDetect.ContactMatch(existing, "draft key")
                } else {
                    EncryptAutoDetect.KeyBundleMatch(parsedDraftKey, draft, fromDraft = true)
                }
            }
        }

        // 3. Auto-detect recipient by 🔒CB1:<pairTag> ciphertext in clipboard (replying to copied cipher)
        if (!clipboardOverridden && clipboard.isNotBlank()) {
            val clipEnv = vaultRepo.crypto.extractCipherEnvelope(clipboard)
            if (clipEnv != null) {
                val matched = list.firstOrNull { it.pairTag.equals(clipEnv.pairTag, ignoreCase = true) }
                if (matched != null) {
                    return EncryptAutoDetect.ContactMatch(matched, "reply #${matched.pairTag}")
                }
            }
        }

        // 4. Auto-detect recipient from @alias or alias name mention inside draft text
        if (draft.isNotBlank() && list.isNotEmpty()) {
            var bestMatch: Pair<Int, VaultContact>? = null
            for (contact in list.sortedByDescending { it.alias.length }) {
                val cleanAlias = contact.alias.trim()
                if (cleanAlias.length < 2) continue
                val regex = Regex("(?i)(?:^|[^\\p{L}\\p{N}])@?${Regex.escape(cleanAlias)}(?:$|[^\\p{L}\\p{N}])")
                val match = regex.findAll(draft).lastOrNull()
                if (match != null) {
                    val pos = match.range.last
                    if (bestMatch == null || pos > bestMatch.first) {
                        bestMatch = pos to contact
                    }
                }
            }
            if (bestMatch != null) {
                return EncryptAutoDetect.ContactMatch(bestMatch.second, "mentioned in draft")
            }
        }

        // 5. Reply to last decrypted sender
        lastDecryptedContactId?.let { decId ->
            list.firstOrNull { it.id == decId }?.let {
                return EncryptAutoDetect.ContactMatch(it, "last decrypted")
            }
        }

        // 6. Active Vault selection
        preferences.value.activeContactId?.let { activeId ->
            list.firstOrNull { it.id == activeId }?.let {
                return EncryptAutoDetect.ContactMatch(it, "active key")
            }
        }

        // 7. Most recently used contact
        list.maxByOrNull { it.lastUsedAt }?.let {
            return EncryptAutoDetect.ContactMatch(it, "recent key")
        }

        return EncryptAutoDetect.None
    }

    /**
     * Dedicated 🔒 Lock Key: Auto-detects the recipient key offline (from clipboard CBKEY1 bundle,
     * clipboard 🔒CB1 reply tag, draft @alias mention, last decrypted sender, or active Vault contact)
     * and encrypts the message with AES-256-GCM.
     */
    fun onLockEncryptPressed() {
        val raw = textTarget.getCurrentText()
        val clipboard = textTarget.getClipboardText().orEmpty()

        if (raw.isBlank()) {
            // If user copied a friend's key bundle and tapped Lock with an empty box, auto-import it nicely!
            val clipKey = vaultRepo.crypto.extractPublicKeyBundle(clipboard)
            if (clipKey != null && clipKey.publicKeyBase64 != vaultRepo.crypto.getMyPublicKeyBase64()) {
                scope.launch {
                    vaultRepo.addContactFromBundle(clipboard, null, verifiedViaQr = false)
                        .onSuccess { imported ->
                            prefsRepo.setActiveContactId(imported.id)
                            manualSelectClipboardSnapshot = null
                            lastDecryptedContactId = imported.id
                            refreshSuggestions()
                            setStatus("🔑 Auto-saved ${imported.alias} (#${imported.pairTag}) — type message & tap 🔒 Lock!", isError = false)
                        }
                        .onFailure { err ->
                            setStatus(err.localizedMessage ?: "Invalid key bundle.", isError = true)
                        }
                }
            } else {
                setStatus("Type a message first before encrypting.", isError = true)
            }
            return
        }

        if (vaultRepo.crypto.extractCipherEnvelope(raw) != null) {
            setStatus("Message is already encrypted.", isError = false)
            return
        }

        val detected = resolveEncryptAutoDetect(raw, clipboard)
        if (detected is EncryptAutoDetect.None) {
            _uiState.value = _uiState.value.copy(overlayPanel = KeyboardOverlayPanel.VAULT)
            setStatus("Copy a friend's CBKEY1 key or add one in Vault to encrypt.", isError = true)
            return
        }

        scope.launch {
            try {
                val targetContact: VaultContact
                val reasonLabel: String

                when (detected) {
                    is EncryptAutoDetect.ContactMatch -> {
                        targetContact = detected.contact
                        reasonLabel = detected.reason
                    }
                    is EncryptAutoDetect.KeyBundleMatch -> {
                        val imported = vaultRepo.addContactFromBundle(
                            rawBundle = detected.rawSource,
                            customAlias = null,
                            verifiedViaQr = false
                        ).getOrThrow()
                        targetContact = imported
                        reasonLabel = "auto-imported key"
                        if (detected.fromDraft) {
                            prefsRepo.setActiveContactId(imported.id)
                            lastDecryptedContactId = imported.id
                            manualSelectClipboardSnapshot = null
                            val stripped = raw.replace(Regex("CBKEY1:[A-Za-z0-9_-]+:[A-Za-z0-9]+:[A-Za-z0-9_-]+"), "").trim()
                            if (stripped.isEmpty()) {
                                textTarget.replaceAllText("")
                                refreshSuggestions()
                                setStatus("🔑 Saved ${imported.alias} (#${imported.pairTag}). Now type your message & tap 🔒 Lock!", isError = false)
                                return@launch
                            } else {
                                // Encrypt only the user's message, not the pasted key bundle
                                if (preferences.value.activeContactId != imported.id) {
                                    prefsRepo.setActiveContactId(imported.id)
                                }
                                val mode = preferences.value.encryptionMode
                                val encrypted = vaultRepo.encryptForContact(stripped, imported, mode)
                                textTarget.replaceAllText(encrypted)
                                textTarget.copyToClipboard("Cboard Encrypted Message", encrypted)
                                scheduleInProcessClipboardWipe(encrypted, preferences.value.clipboardClearSeconds)
                                val modeLabel = if (mode == com.example.data.EncryptionMode.HYPER) "Hyper-encrypted" else "Encrypted"
                                setStatus("🔒 Auto-saved & $modeLabel for ${imported.alias}", isError = false)
                                refreshSuggestions()
                                return@launch
                            }
                        }
                    }
                    EncryptAutoDetect.None -> return@launch
                }

                if (preferences.value.activeContactId != targetContact.id) {
                    prefsRepo.setActiveContactId(targetContact.id)
                }
                val mode = preferences.value.encryptionMode
                val encrypted = vaultRepo.encryptForContact(raw, targetContact, mode)
                textTarget.replaceAllText(encrypted)
                textTarget.copyToClipboard("Cboard Encrypted Message", encrypted)
                scheduleInProcessClipboardWipe(encrypted, preferences.value.clipboardClearSeconds)
                val badge = if (mode == com.example.data.EncryptionMode.HYPER) "🔒⚡ Hyper-encrypted" else "🔒 Encrypted"
                setStatus("$badge for ${targetContact.alias} ($reasonLabel)", isError = false)
                refreshSuggestions()
            } catch (e: Exception) {
                setStatus(e.localizedMessage ?: "Encryption failed.", isError = true)
            }
        }
    }

    /**
     * Dedicated 🔓 Unlock Key: Automatically identifies the contact by deterministic pairTag
     * from the clipboard or input field (or auto-imports a copied CBKEY1 key bundle offline)
     * and displays the decrypted message in a dismissible popup blip in front of the keyboard.
     */
    fun onUnlockDecryptPressed() {
        val clipboard = textTarget.getClipboardText().orEmpty()
        val current = textTarget.getCurrentText()
        val targetSource = when {
            vaultRepo.crypto.extractCipherEnvelope(clipboard) != null -> clipboard
            vaultRepo.crypto.extractCipherEnvelope(current) != null -> current
            else -> ""
        }

        if (targetSource.isBlank()) {
            // Also support 1-tap key bundle auto-import when user taps Unlock on a copied CBKEY1 key
            val bundleSource = when {
                vaultRepo.crypto.extractPublicKeyBundle(clipboard) != null && !isOwnPublicKeyBundle(clipboard) -> clipboard
                vaultRepo.crypto.extractPublicKeyBundle(current) != null && !isOwnPublicKeyBundle(current) -> current
                else -> ""
            }
            if (bundleSource.isNotBlank()) {
                scope.launch {
                    vaultRepo.addContactFromBundle(bundleSource, null, verifiedViaQr = false)
                        .onSuccess { contact ->
                            lastDecryptedContactId = contact.id
                            manualSelectClipboardSnapshot = null
                            prefsRepo.setActiveContactId(contact.id)
                            refreshSuggestions()
                            setStatus("🔑 Auto-detected & saved ${contact.alias} (#${contact.pairTag})", isError = false)
                        }
                        .onFailure { err ->
                            setStatus(err.localizedMessage ?: "Failed to import key bundle.", isError = true)
                        }
                }
            } else {
                setStatus("Copy an encrypted message (🔒CB1 or 🔒CB2), then tap 🔓 Unlock to auto-detect its key.", isError = true)
            }
            return
        }

        scope.launch {
            when (val res = vaultRepo.autoDecrypt(targetSource)) {
                is DecryptionResult.Success -> {
                    lastDecryptedContactId = res.contactId
                    manualSelectClipboardSnapshot = null
                    prefsRepo.setActiveContactId(res.contactId)
                    displayDecryptedBlip(
                        plaintext = res.plaintext,
                        contactAlias = res.contactAlias,
                        pairTag = res.pairTag,
                        clearStatus = true
                    )
                    refreshSuggestions()
                }
                is DecryptionResult.UnknownContact -> {
                    setStatus("Unknown key tag #${res.pairTag}. Swap public keys once to unlock.", isError = true)
                }
                is DecryptionResult.Error -> {
                    setStatus(res.message, isError = true)
                }
            }
        }
    }

    fun showDecryptedBlip(plaintext: String, contactAlias: String, pairTag: String) {
        displayDecryptedBlip(
            plaintext = plaintext,
            contactAlias = contactAlias,
            pairTag = pairTag,
            clearStatus = false
        )
    }

    private fun displayDecryptedBlip(
        plaintext: String,
        contactAlias: String,
        pairTag: String,
        clearStatus: Boolean
    ) {
        decryptedBlipAutoHideJob?.cancel()
        val autoHide = preferences.value.autoHideDecryptedPopup
        val expiresAtMs = if (autoHide) System.currentTimeMillis() + AUTO_HIDE_DECRYPTED_MS else 0L
        val autoHideSeconds = if (autoHide) (AUTO_HIDE_DECRYPTED_MS / 1000L).toInt() else 0
        _uiState.update { current ->
            current.copy(
                decryptedBlip = DecryptedMessageBlip(
                    plaintext = plaintext,
                    contactAlias = contactAlias,
                    pairTag = pairTag,
                    expiresAtMs = expiresAtMs,
                    autoHideSeconds = autoHideSeconds
                ),
                statusMessage = if (clearStatus) null else current.statusMessage
            )
        }
        if (autoHide) {
            decryptedBlipAutoHideJob = scope.launch {
                delay(AUTO_HIDE_DECRYPTED_MS)
                _uiState.update { it.copy(decryptedBlip = null) }
            }
        }
    }

    fun dismissDecryptedBlip() {
        decryptedBlipAutoHideJob?.cancel()
        decryptedBlipAutoHideJob = null
        _uiState.update { it.copy(decryptedBlip = null) }
    }

    fun copyDecryptedBlip() {
        val blip = _uiState.value.decryptedBlip ?: return
        textTarget.copyToClipboard("Cboard Decrypted Message", blip.plaintext)
        val clearDelay = preferences.value.clipboardClearSeconds
        scheduleInProcessClipboardWipe(blip.plaintext, clearDelay)
        val suffix = if (clearDelay > 0) "auto-clears in ${clearDelay}s" else "manual wipe active"
        setStatus("Copied decrypted text ($suffix)", isError = false)
    }

    fun scheduleInProcessClipboardWipe(sensitiveText: String, delaySeconds: Int) {
        clipboardWipeJob?.cancel()
        if (delaySeconds <= 0 || sensitiveText.isEmpty()) return
        clipboardWipeJob = scope.launch {
            delay(delaySeconds * 1000L)
            if (textTarget.getClipboardText() == sensitiveText) {
                textTarget.clearClipboard()
            }
            _uiState.update { state ->
                state.copy(clipboardHistory = state.clipboardHistory.filter { it != sensitiveText })
            }
            refreshSuggestions()
        }
    }

    fun onWipeClipboardPressed() {
        clipboardWipeJob?.cancel()
        clipboardWipeJob = null
        textTarget.clearClipboard()
        _uiState.update { it.copy(clipboardHistory = emptyList()) }
        setStatus("🧹 Sensitive clipboard wiped", isError = false)
        refreshSuggestions()
    }

    fun copyCurrentTextToClipboard() {
        val selected = textTarget.getSelectedText()
        val toCopy = selected ?: textTarget.getCurrentText()
        if (toCopy.isEmpty()) {
            setStatus("Nothing to copy yet — type or select text first.", isError = true)
            return
        }
        textTarget.copyPlainToClipboard("Cboard Clipboard", toCopy)
        _uiState.update { state ->
            val updated = (listOf(toCopy) + state.clipboardHistory.filter { it != toCopy }).take(15)
            state.copy(clipboardHistory = updated)
        }
        val label = if (selected != null) "Copied selection" else "Copied text"
        setStatus("📋 $label to clipboard", isError = false)
        refreshSuggestions()
    }

    fun pasteFromClipboard(itemText: String? = null) {
        val targetText = itemText ?: textTarget.getClipboardText() ?: _uiState.value.clipboardHistory.firstOrNull()
        if (targetText.isNullOrEmpty()) {
            setStatus("Clipboard is empty.", isError = true)
            return
        }
        lastAutoCorrectRecord = null
        doubleSpaceTracker.reset()
        bufferedWord.setLength(0)
        activePrefixValid = true
        knownFieldEmpty = false
        textTarget.commitText(targetText)
        refreshSuggestions()
        setStatus("📋 Pasted from clipboard", isError = false)
    }

    fun copyHistoryItemAsCurrent(itemText: String) {
        textTarget.copyPlainToClipboard("Cboard Clipboard", itemText)
        _uiState.update { state ->
            val updated = (listOf(itemText) + state.clipboardHistory.filter { it != itemText }).take(15)
            state.copy(clipboardHistory = updated)
        }
        setStatus("📋 Ready to paste", isError = false)
    }

    fun removeClipboardHistoryItem(itemText: String) {
        if (textTarget.getClipboardText() == itemText) {
            textTarget.clearClipboard()
        }
        _uiState.update { state ->
            state.copy(clipboardHistory = state.clipboardHistory.filter { it != itemText })
        }
    }

    fun updateTranslationInput(text: String) {
        _uiState.value = _uiState.value.copy(translationInput = text)
    }

    fun flipTranslationDirection() {
        val next = if (_uiState.value.translationDirection == TranslationDirection.EN_TO_ES) {
            TranslationDirection.ES_TO_EN
        } else {
            TranslationDirection.EN_TO_ES
        }
        _uiState.value = _uiState.value.copy(
            translationDirection = next,
            translationOutput = "",
            translationEngineLabel = ""
        )
    }

    fun runTranslation() {
        val input = _uiState.value.translationInput.ifBlank { textTarget.getCurrentText() }
        if (input.isBlank()) {
            setStatus("Type text to translate EN ↔ ES.", isError = true)
            return
        }
        _uiState.value = _uiState.value.copy(
            translationInput = input,
            isTranslating = true
        )
        scope.launch {
            // Keyboard is strictly always-offline for zero-knowledge privacy
            when (val res = translator.translate(input, _uiState.value.translationDirection, offlinePrivacyMode = true)) {
                is TranslationResult.Success -> {
                    _uiState.value = _uiState.value.copy(
                        isTranslating = false,
                        translationOutput = res.translatedText,
                        translationEngineLabel = res.engineLabel,
                        statusMessage = res.notice,
                        statusIsError = false
                    )
                }
                is TranslationResult.Error -> {
                    _uiState.value = _uiState.value.copy(
                        isTranslating = false,
                        translationOutput = res.partialOfflineTranslation.orEmpty(),
                        translationEngineLabel = if (res.partialOfflineTranslation != null) "Partial Offline" else ""
                    )
                    setStatus(res.message, isError = true)
                }
            }
        }
    }

    fun insertTranslationOutput() {
        val out = _uiState.value.translationOutput
        if (out.isNotBlank()) {
            textTarget.replaceAllText(out)
            _uiState.value = _uiState.value.copy(overlayPanel = KeyboardOverlayPanel.NONE)
            setStatus("Inserted translation", isError = false)
            refreshSuggestions()
        }
    }

    fun toggleVoiceDictation(onPermissionMissing: () -> Unit) {
        if (!voiceController.hasAudioPermission()) {
            onPermissionMissing()
            return
        }
        if (voiceState.value is VoiceInputState.Listening) {
            voiceController.finishListening()
        } else {
            voiceController.clearError()
            clearStatus()
            voiceController.startListening(
                localeTag = preferences.value.activeLanguage.localeTag,
                preferOffline = true
            ) { spoken ->
                val cur = textTarget.getCurrentText()
                val prefix = if (cur.isNotEmpty() && !cur.last().isWhitespace()) " " else ""
                textTarget.commitText("$prefix$spoken ")
                refreshSuggestions()
                setStatus("Voice added: \"$spoken\"", isError = false)
            }
        }
    }

    fun clearStatus() {
        _uiState.value = _uiState.value.copy(statusMessage = null)
    }

    private fun setStatus(msg: String, isError: Boolean) {
        _uiState.value = _uiState.value.copy(statusMessage = msg, statusIsError = isError)
    }
}
