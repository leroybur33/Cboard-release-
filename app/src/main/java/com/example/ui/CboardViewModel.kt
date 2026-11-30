package com.example.ui

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.view.inputmethod.InputMethodManager
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.CboardDependencies
import com.example.crypto.DecryptionResult
import com.example.data.CboardPreferences
import com.example.data.DictionaryWord
import com.example.data.KeyboardLanguage
import com.example.data.VaultContact
import com.example.ime.CboardImeService
import com.example.keyboard.CboardKeyboardController
import com.example.keyboard.CboardTextTarget
import com.example.system.ApkBuildMetadata
import com.example.system.SavedApkResult
import com.example.system.UpdateCheckResult
import com.example.ui.theme.CboardThemeMode
import com.example.voice.VoiceInputController
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.util.UUID

data class SandboxMessage(
    val id: String = UUID.randomUUID().toString(),
    val senderLabel: String,
    val isFromMe: Boolean,
    val rawText: String,
    val decryptedPreview: String? = null,
    val timestamp: Long = System.currentTimeMillis()
)

data class ImeStatus(
    val isEnabledInSystem: Boolean = false,
    val isSelectedDefault: Boolean = false
)

class CboardViewModel(application: Application) : AndroidViewModel(application) {

    private val deps = CboardDependencies.get(application)
    val vaultRepo = deps.vaultRepository
    val prefsRepo = deps.preferencesRepository
    val crypto = deps.cryptoEngine
    val apkExporter = deps.apkExporter
    val voiceController = VoiceInputController(application)

    val preferences: StateFlow<CboardPreferences> = prefsRepo.preferences
        .stateIn(viewModelScope, SharingStarted.Eagerly, CboardPreferences())

    val contacts: StateFlow<List<VaultContact>> = vaultRepo.contacts
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val dictionaryWords: StateFlow<List<DictionaryWord>> = vaultRepo.dictionaryWords
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    private val _sandboxDraft = MutableStateFlow("")
    val sandboxDraft: StateFlow<String> = _sandboxDraft.asStateFlow()

    private val _sandboxMessages = MutableStateFlow<List<SandboxMessage>>(emptyList())
    val sandboxMessages: StateFlow<List<SandboxMessage>> = _sandboxMessages.asStateFlow()

    private val _imeStatus = MutableStateFlow(ImeStatus())
    val imeStatus: StateFlow<ImeStatus> = _imeStatus.asStateFlow()

    private val _apkMetadata = MutableStateFlow<ApkBuildMetadata?>(null)
    val apkMetadata: StateFlow<ApkBuildMetadata?> = _apkMetadata.asStateFlow()

    private val _updateResult = MutableStateFlow<UpdateCheckResult>(UpdateCheckResult.Idle)
    val updateResult: StateFlow<UpdateCheckResult> = _updateResult.asStateFlow()

    private val _lastSavedApk = MutableStateFlow<SavedApkResult?>(null)
    val lastSavedApk: StateFlow<SavedApkResult?> = _lastSavedApk.asStateFlow()

    private val _isExportingApk = MutableStateFlow(false)
    val isExportingApk: StateFlow<Boolean> = _isExportingApk.asStateFlow()

    private val _myQrBitmap = MutableStateFlow<Bitmap?>(null)
    val myQrBitmap: StateFlow<Bitmap?> = _myQrBitmap.asStateFlow()

    private val _feedbackBanner = MutableStateFlow<String?>(null)
    val feedbackBanner: StateFlow<String?> = _feedbackBanner.asStateFlow()

    private val _openVaultTrigger = MutableStateFlow(0)
    val openVaultTrigger: StateFlow<Int> = _openVaultTrigger.asStateFlow()

    private val _isVaultUnlocked = MutableStateFlow(false)
    val isVaultUnlocked: StateFlow<Boolean> = _isVaultUnlocked.asStateFlow()

    private val _myFingerprint = MutableStateFlow(crypto.getMyFingerprint())
    val myFingerprint: StateFlow<String> = _myFingerprint.asStateFlow()

    val myKeyBundle: StateFlow<String> = preferences.combine(myFingerprint) { prefs, _ ->
        crypto.getMyPublicKeyBundle(prefs.myDisplayName)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, crypto.getMyPublicKeyBundle("My Cboard Device"))

    private val sandboxTarget = object : CboardTextTarget {
        override fun getCurrentText(): String = _sandboxDraft.value

        override fun getCurrentWordPrefix(): String {
            return _sandboxDraft.value.takeLastWhile { it.isLetter() || it == '\'' || it == '-' }
        }

        override fun getLastWord(): String {
            return _sandboxDraft.value.trimEnd().takeLastWhile { it.isLetter() }
        }

        override fun commitText(text: String) {
            _sandboxDraft.value += text
        }

        override fun replaceCurrentWord(replacement: String) {
            val cur = _sandboxDraft.value
            val prefixLen = getCurrentWordPrefix().length
            _sandboxDraft.value = cur.dropLast(prefixLen) + replacement
        }

        override fun undoAutoCorrect(committedTextWithSuffix: String, originalWord: String): Boolean {
            val cur = _sandboxDraft.value
            if (!cur.endsWith(committedTextWithSuffix)) return false
            _sandboxDraft.value = cur.dropLast(committedTextWithSuffix.length) + originalWord
            return true
        }

        override fun replaceAllText(newText: String) {
            _sandboxDraft.value = newText
        }

        override fun deleteBack() {
            val cur = _sandboxDraft.value
            if (cur.isNotEmpty()) {
                // Handle surrogate pairs / emojis properly
                val cpBefore = cur.codePointBefore(cur.length)
                val charCount = Character.charCount(cpBefore)
                _sandboxDraft.value = cur.dropLast(charCount)
            }
        }

        override fun sendEnterOrSubmit() {
            sendSandboxDraft()
        }

        override fun getClipboardText(): String? {
            val cm = getApplication<Application>().getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                ?: return null
            val clip = cm.primaryClip ?: return null
            if (clip.itemCount == 0) return null
            return clip.getItemAt(0).coerceToText(getApplication())?.toString()
        }

        override fun copyPlainToClipboard(label: String, text: String) {
            val cm = getApplication<Application>().getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                ?: return
            cm.setPrimaryClip(ClipData.newPlainText(label, text))
        }

        override fun copyToClipboard(label: String, text: String) {
            val cm = getApplication<Application>().getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                ?: return
            cm.setPrimaryClip(ClipData.newPlainText(label, text))
            val delaySec = preferences.value.clipboardClearSeconds
            com.example.system.ClipboardClearWorker.schedule(
                context = getApplication(),
                sensitiveText = text,
                delaySeconds = delaySec
            )
            keyboardController.scheduleInProcessClipboardWipe(text, delaySec)
        }

        override fun clearClipboard() {
            val cm = getApplication<Application>().getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            if (cm != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    runCatching { cm.clearPrimaryClip() }
                        .onFailure { cm.setPrimaryClip(ClipData.newPlainText("", "")) }
                } else {
                    cm.setPrimaryClip(ClipData.newPlainText("", ""))
                }
            }
            com.example.system.ClipboardClearWorker.cancel(getApplication())
        }

        override fun isEmpty(): Boolean = _sandboxDraft.value.isEmpty()

        override fun endsSentenceBeforeCursor(): Boolean {
            val trimmed = _sandboxDraft.value.trimEnd()
            return trimmed.endsWith(".") || trimmed.endsWith("!") || trimmed.endsWith("?")
        }

        override fun endsWithWhitespace(): Boolean {
            val t = _sandboxDraft.value
            return t.isEmpty() || t.last().isWhitespace()
        }

        override fun canConvertDoubleSpaceToPeriod(): Boolean {
            val t = _sandboxDraft.value
            if (t.length < 2 || t.last() != ' ') return false
            val prev = t[t.length - 2]
            return prev.isLetterOrDigit() || prev == ')' || prev == ']' || prev == '"' || prev == '\'' || prev == '%'
        }

        override fun replaceTrailingSpaceWithPeriodSpace() {
            val cur = _sandboxDraft.value
            if (cur.endsWith(" ")) {
                _sandboxDraft.value = cur.dropLast(1) + ". "
            } else {
                _sandboxDraft.value = "$cur. "
            }
        }
    }

    val keyboardController: CboardKeyboardController = CboardKeyboardController(
        scope = viewModelScope,
        vaultRepo = vaultRepo,
        prefsRepo = prefsRepo,
        translator = deps.translationService,
        voiceController = voiceController,
        textTarget = sandboxTarget,
        onOpenMainAppVault = { _openVaultTrigger.value += 1 }
    )

    init {
        refreshImeStatus()
        viewModelScope.launch {
            _apkMetadata.value = apkExporter.getInstalledApkMetadata()
        }
        viewModelScope.launch {
            myKeyBundle.collect { bundle ->
                val size = if (preferences.value.lowRamGoMode) 256 else 512
                _myQrBitmap.value = crypto.generateQrBitmap(bundle, size)
            }
        }
    }

    fun refreshImeStatus() {
        val ctx = getApplication<Application>()
        val imm = ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        val cboardComponent = ComponentName(ctx, CboardImeService::class.java).flattenToShortString()
        val enabled = imm?.enabledInputMethodList?.any {
            it.packageName == ctx.packageName
        } == true
        val currentDefault = Settings.Secure.getString(
            ctx.contentResolver,
            Settings.Secure.DEFAULT_INPUT_METHOD
        ).orEmpty()
        val isDefault = currentDefault.contains(ctx.packageName) || currentDefault == cboardComponent
        _imeStatus.value = ImeStatus(isEnabledInSystem = enabled, isSelectedDefault = isDefault)
    }

    fun updateSandboxDraft(text: String) {
        _sandboxDraft.value = text
        keyboardController.refreshSuggestions()
    }

    fun sendSandboxDraft() {
        val text = _sandboxDraft.value.trim()
        if (text.isEmpty()) return
        _sandboxMessages.value = _sandboxMessages.value + SandboxMessage(
            senderLabel = preferences.value.myDisplayName,
            isFromMe = true,
            rawText = text
        )
        _sandboxDraft.value = ""
        keyboardController.refreshSuggestions()
    }

    fun decryptSandboxMessage(messageId: String) {
        val msg = _sandboxMessages.value.firstOrNull { it.id == messageId } ?: return
        viewModelScope.launch {
            when (val res = vaultRepo.autoDecrypt(msg.rawText)) {
                is DecryptionResult.Success -> {
                    prefsRepo.setActiveContactId(res.contactId)
                    _sandboxMessages.value = _sandboxMessages.value.map {
                        if (it.id == messageId) it.copy(decryptedPreview = res.plaintext) else it
                    }
                    keyboardController.showDecryptedBlip(
                        plaintext = res.plaintext,
                        contactAlias = res.contactAlias,
                        pairTag = res.pairTag
                    )
                    keyboardController.notifyDecryptedContact(res.contactId)
                }
                is DecryptionResult.UnknownContact -> {
                    showFeedback("No key found for tag #${res.pairTag}")
                }
                is DecryptionResult.Error -> {
                    showFeedback(res.message)
                }
            }
        }
    }

    fun simulateIncomingEncryptedMessage() {
        viewModelScope.launch {
            val existingSandbox = contacts.value.firstOrNull { it.isSandboxPeer && vaultRepo.getSandboxPeerKeyPair(it.id) != null }
            val peer = existingSandbox ?: vaultRepo.createSandboxPeerContact("Alex (Test Peer)")
            val peerKp = vaultRepo.getSandboxPeerKeyPair(peer.id)
            if (peerKp == null) {
                showFeedback("Create a local test peer in Key Vault to simulate incoming E2E ciphertexts.")
                return@launch
            }
            val samplePhrases = listOf(
                "Hey! Meet me at the coffee shop at 5pm ☕🔒",
                "Zero-knowledge AES-256 + ChaCha20 encryption works across every app!",
                "Hola amigo, ¿todo listo para hoy? 👋"
            )
            val chosen = samplePhrases.random()
            val mode = preferences.value.encryptionMode
            val ciphertext = if (mode == com.example.data.EncryptionMode.HYPER) {
                crypto.encryptMessageHyperWithKeyPair(
                    plaintext = chosen,
                    senderKeyPair = peerKp,
                    senderPublicKeyBase64 = peer.publicKeyBase64,
                    recipientPublicKeyBase64 = crypto.getMyPublicKeyBase64()
                )
            } else {
                crypto.encryptMessageWithKeyPair(
                    plaintext = chosen,
                    senderKeyPair = peerKp,
                    senderPublicKeyBase64 = peer.publicKeyBase64,
                    recipientPublicKeyBase64 = crypto.getMyPublicKeyBase64()
                )
            }
            _sandboxMessages.value = _sandboxMessages.value + SandboxMessage(
                senderLabel = peer.alias,
                isFromMe = false,
                rawText = ciphertext
            )
            // Copy to clipboard as well so Unlock key can auto-detect immediately
            sandboxTarget.copyToClipboard("Incoming Cboard Cipher", ciphertext)
            keyboardController.refreshSuggestions()
            val badge = if (mode == com.example.data.EncryptionMode.HYPER) "Hyper-encrypted" else "Encrypted"
            showFeedback("$badge message received from ${peer.alias} — tap 🔓 Unlock!")
        }
    }

    fun importKeyBundle(rawBundle: String, customAlias: String?, verifiedViaQr: Boolean, onDone: (Boolean) -> Unit = {}) {
        viewModelScope.launch {
            val res = vaultRepo.addContactFromBundle(rawBundle, customAlias, verifiedViaQr)
            res.onSuccess { contact ->
                prefsRepo.setActiveContactId(contact.id)
                keyboardController.notifyDecryptedContact(contact.id)
                showFeedback("Saved ${contact.alias} (#${contact.pairTag}) to encrypted Vault")
                onDone(true)
            }.onFailure { err ->
                showFeedback(err.localizedMessage ?: "Failed to import key bundle.")
                onDone(false)
            }
        }
    }

    fun createSandboxPeer(alias: String) {
        viewModelScope.launch {
            val clean = alias.trim().ifBlank { "Test Peer" }
            val peer = vaultRepo.createSandboxPeerContact(clean)
            prefsRepo.setActiveContactId(peer.id)
            keyboardController.notifyDecryptedContact(peer.id)
            showFeedback("Added local ECDH test peer: ${peer.alias}")
        }
    }

    fun deleteContact(id: String) {
        viewModelScope.launch {
            vaultRepo.deleteContact(id)
            if (preferences.value.activeContactId == id) {
                prefsRepo.setActiveContactId(null)
            }
            showFeedback("Contact key removed from Vault.")
        }
    }

    fun addPersonalWord(word: String) {
        viewModelScope.launch {
            vaultRepo.learnWord(word, preferences.value.activeLanguage.code)
            showFeedback("Encrypted & saved \"$word\" to Personal Dictionary.")
        }
    }

    fun deletePersonalWord(id: Long) {
        viewModelScope.launch {
            vaultRepo.deleteDictionaryWord(id)
        }
    }

    fun wipeAllZeroKnowledgeData() {
        viewModelScope.launch {
            vaultRepo.wipeAllZeroKnowledgeData()
            prefsRepo.setActiveContactId(null)
            _sandboxMessages.value = emptyList()
            _myFingerprint.value = crypto.getMyFingerprint()
            showFeedback("Zero-knowledge wipe complete: new ECDH identity generated.")
        }
    }

    fun exportVaultBackupToUri(uri: Uri, passphrase: String) {
        viewModelScope.launch {
            runCatching {
                val backupJson = vaultRepo.exportEncryptedBackup(passphrase, preferences.value)
                getApplication<Application>().contentResolver.openOutputStream(uri, "wt")?.use { out ->
                    out.write(backupJson.toByteArray(Charsets.UTF_8))
                } ?: throw IllegalStateException("Could not open backup destination.")
            }.onSuccess {
                showFeedback("Encrypted .cbvault backup saved (identity, contacts, dictionary & settings).")
            }.onFailure { err ->
                showFeedback(err.localizedMessage ?: "Failed to export encrypted backup.")
            }
        }
    }

    fun importVaultBackupFromUri(uri: Uri, passphrase: String) {
        viewModelScope.launch {
            val readRes = runCatching {
                getApplication<Application>().contentResolver.openInputStream(uri)?.use { input ->
                    input.bufferedReader(Charsets.UTF_8).readText()
                } ?: throw IllegalStateException("Could not open backup file.")
            }
            readRes.onFailure { err ->
                showFeedback(err.localizedMessage ?: "Failed to read backup file.")
                return@launch
            }
            val backupText = readRes.getOrThrow()
            vaultRepo.restoreEncryptedBackup(backupText, passphrase, prefsRepo)
                .onSuccess { count ->
                    _myFingerprint.value = crypto.getMyFingerprint()
                    keyboardController.refreshSuggestions()
                    showFeedback("Restored identity, settings & $count paired contact(s) cleanly.")
                }
                .onFailure { err ->
                    showFeedback(err.localizedMessage ?: "Failed to restore encrypted backup.")
                }
        }
    }

    fun setThemeMode(mode: CboardThemeMode) = viewModelScope.launch { prefsRepo.setThemeMode(mode) }
    fun setOfflineMode(enabled: Boolean) = viewModelScope.launch { prefsRepo.setOfflinePrivacyMode(enabled) }
    fun setLanguage(lang: KeyboardLanguage) = viewModelScope.launch { prefsRepo.setActiveLanguage(lang) }
    fun setShowNumberRow(enabled: Boolean) = viewModelScope.launch { prefsRepo.setShowNumberRow(enabled) }
    fun setHapticFeedback(enabled: Boolean) = viewModelScope.launch { prefsRepo.setHapticFeedback(enabled) }
    fun setGestureTyping(enabled: Boolean) = viewModelScope.launch { prefsRepo.setGestureTypingEnabled(enabled) }
    fun setAutoCorrect(enabled: Boolean) = viewModelScope.launch { prefsRepo.setAutoCorrectEnabled(enabled) }
    fun setAutoDecryptClipboard(enabled: Boolean) = viewModelScope.launch { prefsRepo.setAutoDecryptClipboard(enabled) }
    fun setEncryptionMode(mode: com.example.data.EncryptionMode) = viewModelScope.launch {
        prefsRepo.setEncryptionMode(mode)
        showFeedback("Encryption mode set to: ${mode.label}")
    }
    fun setLowRamGoMode(enabled: Boolean) = viewModelScope.launch { prefsRepo.setLowRamGoMode(enabled) }
    fun setScreenPrivacyLock(enabled: Boolean) = viewModelScope.launch { prefsRepo.setScreenPrivacyLock(enabled) }
    fun setAutoHideDecryptedPopup(enabled: Boolean) = viewModelScope.launch { prefsRepo.setAutoHideDecryptedPopup(enabled) }
    fun setVaultLockEnabled(enabled: Boolean) = viewModelScope.launch {
        prefsRepo.setVaultLockEnabled(enabled)
        _isVaultUnlocked.value = !enabled
    }
    fun unlockVault() {
        _isVaultUnlocked.value = true
    }
    fun lockVaultIfEnabled() {
        if (preferences.value.vaultLockEnabled) {
            _isVaultUnlocked.value = false
        }
    }
    fun setDisplayName(name: String) = viewModelScope.launch { prefsRepo.setMyDisplayName(name) }
    fun setUpdateManifestUrl(url: String) = viewModelScope.launch { prefsRepo.setUpdateManifestUrl(url) }
    fun setClipboardClearSeconds(seconds: Int) = viewModelScope.launch {
        prefsRepo.setClipboardClearSeconds(seconds)
        if (seconds <= 0) {
            com.example.system.ClipboardClearWorker.cancel(getApplication())
        }
    }

    fun recommendedExportFileName(lowRamGoEdition: Boolean): String {
        return apkExporter.recommendedExportFileName(lowRamGoEdition)
    }

    fun saveApkDirectly(
        lowRamGoEdition: Boolean = false,
        onFallbackPickFolder: (suggestedFileName: String) -> Unit
    ) {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.Q) {
            onFallbackPickFolder(apkExporter.recommendedExportFileName(lowRamGoEdition))
            return
        }
        viewModelScope.launch {
            _isExportingApk.value = true
            val res = apkExporter.saveApkToDownloads(lowRamGoEdition)
            _isExportingApk.value = false
            res.onSuccess { saved ->
                _lastSavedApk.value = saved
                val mb = String.format("%.2f MB", saved.bytesWritten / (1024.0 * 1024.0))
                val msg = if (lowRamGoEdition) {
                    "Saved ${saved.fileName} ($mb) to Downloads — open in Files to install on Android Go."
                } else {
                    "Saved ${saved.fileName} ($mb) to Downloads — open in Files to install."
                }
                showFeedback(msg)
            }.onFailure { err ->
                // Fall back to SAF folder picker if MediaStore insert fails on a specific device
                if (err is UnsupportedOperationException) {
                    onFallbackPickFolder(apkExporter.recommendedExportFileName(lowRamGoEdition))
                } else {
                    showFeedback(err.localizedMessage ?: "Failed to save APK to Downloads; choose a folder manually.")
                    onFallbackPickFolder(apkExporter.recommendedExportFileName(lowRamGoEdition))
                }
            }
        }
    }

    fun saveApkToUri(uri: Uri, lowRamGoEdition: Boolean = false) {
        viewModelScope.launch {
            _isExportingApk.value = true
            val res = apkExporter.writeApkToUri(uri, lowRamGoEdition)
            _isExportingApk.value = false
            res.onSuccess { saved ->
                _lastSavedApk.value = saved
                val mb = String.format("%.2f MB", saved.bytesWritten / (1024.0 * 1024.0))
                val label = if (lowRamGoEdition) {
                    "Saved Cboard Android Go APK ($mb) — open in Files to install."
                } else {
                    "Saved Cboard APK ($mb) — open in Files to install."
                }
                showFeedback(label)
            }.onFailure { err ->
                showFeedback(err.localizedMessage ?: "Failed to save APK file.")
            }
        }
    }

    fun shareApk(lowRamGoEdition: Boolean = false, onLaunchChooser: (Intent) -> Unit) {
        viewModelScope.launch {
            _isExportingApk.value = true
            val res = apkExporter.createShareApkIntent(lowRamGoEdition)
            _isExportingApk.value = false
            res.onSuccess { intent -> onLaunchChooser(intent) }
                .onFailure { err -> showFeedback(err.localizedMessage ?: "Failed to prepare APK share.") }
        }
    }

    fun checkForUpdates(overrideUrl: String? = null) {
        viewModelScope.launch {
            val targetUrl = overrideUrl?.trim()?.takeIf { it.isNotBlank() }
                ?: preferences.value.updateManifestUrl
            if (overrideUrl != null && targetUrl != preferences.value.updateManifestUrl) {
                prefsRepo.setUpdateManifestUrl(targetUrl)
            }
            _updateResult.value = UpdateCheckResult.Checking
            _updateResult.value = apkExporter.checkForUpdates(
                manifestUrl = targetUrl,
                offlinePrivacyMode = false
            )
        }
    }

    fun copyText(label: String, text: String) {
        sandboxTarget.copyToClipboard(label, text)
        showFeedback("Copied $label to clipboard")
    }

    fun showFeedback(msg: String) {
        _feedbackBanner.value = msg
    }

    fun clearFeedback() {
        _feedbackBanner.value = null
    }

    override fun onCleared() {
        voiceController.stopListening()
        super.onCleared()
    }
}
