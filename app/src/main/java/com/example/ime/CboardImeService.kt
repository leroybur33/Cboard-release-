package com.example.ime

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedTextRequest
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.example.CboardDependencies
import com.example.MainActivity
import com.example.keyboard.CboardKeyboardController
import com.example.keyboard.CboardTextTarget
import com.example.ui.keyboard.CboardKeyboardView
import com.example.ui.theme.CboardTheme
import com.example.voice.VoiceInputController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/**
 * System-wide Android InputMethodService for Cboard.
 * Enables seamless AES-256 encryption/decryption, gesture typing, emoji predictions,
 * voice-to-text, and EN-ES translation inside any messaging app on the device.
 */
class CboardImeService : InputMethodService(),
    LifecycleOwner,
    ViewModelStoreOwner,
    SavedStateRegistryOwner {

    private val lifecycleRegistry = LifecycleRegistry(this)
    private val savedStateController = SavedStateRegistryController.create(this)
    private val store = ViewModelStore()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var deps: CboardDependencies
    private lateinit var voiceController: VoiceInputController
    private lateinit var controller: CboardKeyboardController

    override val lifecycle: Lifecycle get() = lifecycleRegistry
    override val viewModelStore: ViewModelStore get() = store
    override val savedStateRegistry: SavedStateRegistry get() = savedStateController.savedStateRegistry

    private val imeTextTarget = object : CboardTextTarget {
        override fun getCurrentText(): String {
            val ic = currentInputConnection ?: return ""
            val extracted = ic.getExtractedText(ExtractedTextRequest(), 0)
            if (extracted?.text != null) return extracted.text.toString()
            val before = ic.getTextBeforeCursor(4000, 0)?.toString().orEmpty()
            val after = ic.getTextAfterCursor(1000, 0)?.toString().orEmpty()
            return before + after
        }

        override fun getCurrentWordPrefix(): String {
            val ic = currentInputConnection ?: return ""
            val before = ic.getTextBeforeCursor(64, 0)?.toString().orEmpty()
            return before.takeLastWhile { it.isLetter() || it == '\'' || it == '-' }
        }

        override fun getLastWord(): String {
            val ic = currentInputConnection ?: return ""
            val before = ic.getTextBeforeCursor(128, 0)?.toString().orEmpty().trimEnd()
            return before.takeLastWhile { it.isLetter() }
        }

        override fun commitText(text: String) {
            currentInputConnection?.commitText(text, 1)
        }

        override fun replaceCurrentWord(replacement: String) {
            val ic = currentInputConnection ?: return
            ic.beginBatchEdit()
            try {
                val prefixLen = getCurrentWordPrefix().length
                if (prefixLen > 0) {
                    ic.deleteSurroundingText(prefixLen, 0)
                }
                ic.commitText(replacement, 1)
            } finally {
                ic.endBatchEdit()
            }
        }

        override fun undoAutoCorrect(committedTextWithSuffix: String, originalWord: String): Boolean {
            val ic = currentInputConnection ?: return false
            val len = committedTextWithSuffix.length
            ic.beginBatchEdit()
            return try {
                val before = ic.getTextBeforeCursor(len + 4, 0)?.toString().orEmpty()
                if (before.endsWith(committedTextWithSuffix)) {
                    ic.deleteSurroundingText(len, 0)
                    ic.commitText(originalWord, 1)
                    true
                } else {
                    false
                }
            } finally {
                ic.endBatchEdit()
            }
        }

        override fun replaceAllText(newText: String) {
            val ic = currentInputConnection ?: return
            ic.beginBatchEdit()
            try {
                val full = getCurrentText()
                if (full.isNotEmpty()) {
                    val beforeLen = ic.getTextBeforeCursor(4000, 0)?.length ?: full.length
                    val afterLen = ic.getTextAfterCursor(4000, 0)?.length ?: 0
                    ic.deleteSurroundingText(beforeLen, afterLen)
                }
                ic.commitText(newText, 1)
            } finally {
                ic.endBatchEdit()
            }
        }

        override fun deleteBack() {
            val ic = currentInputConnection ?: return
            val selected = ic.getSelectedText(0)
            if (!selected.isNullOrEmpty()) {
                ic.commitText("", 1)
            } else {
                ic.deleteSurroundingText(1, 0)
            }
        }

        override fun sendEnterOrSubmit() {
            val ic = currentInputConnection ?: return
            val info = currentInputEditorInfo
            val action = info?.imeOptions?.and(EditorInfo.IME_MASK_ACTION) ?: EditorInfo.IME_ACTION_NONE
            if (action != EditorInfo.IME_ACTION_NONE && action != EditorInfo.IME_ACTION_UNSPECIFIED) {
                ic.performEditorAction(action)
            } else {
                sendDownUpKeyEvents(KeyEvent.KEYCODE_ENTER)
            }
        }

        override fun getSelectedText(): String? {
            return currentInputConnection?.getSelectedText(0)?.toString()?.takeIf { it.isNotEmpty() }
        }

        override fun getClipboardText(): String? {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return null
            val clip = cm.primaryClip ?: return null
            if (clip.itemCount == 0) return null
            return clip.getItemAt(0).coerceToText(this@CboardImeService)?.toString()
        }

        override fun copyPlainToClipboard(label: String, text: String) {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
            cm.setPrimaryClip(ClipData.newPlainText(label, text))
        }

        override fun copyToClipboard(label: String, text: String) {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
            cm.setPrimaryClip(ClipData.newPlainText(label, text))
            val delaySec = controller.preferences.value.clipboardClearSeconds
            com.example.system.ClipboardClearWorker.schedule(
                context = applicationContext,
                sensitiveText = text,
                delaySeconds = delaySec
            )
            controller.scheduleInProcessClipboardWipe(text, delaySec)
        }

        override fun clearClipboard() {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            if (cm != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    runCatching { cm.clearPrimaryClip() }
                        .onFailure { cm.setPrimaryClip(ClipData.newPlainText("", "")) }
                } else {
                    cm.setPrimaryClip(ClipData.newPlainText("", ""))
                }
            }
            com.example.system.ClipboardClearWorker.cancel(applicationContext)
        }

        override fun isEmpty(): Boolean {
            val ic = currentInputConnection ?: return true
            return ic.getTextBeforeCursor(1, 0).isNullOrEmpty() &&
                ic.getTextAfterCursor(1, 0).isNullOrEmpty()
        }

        override fun endsSentenceBeforeCursor(): Boolean {
            val ic = currentInputConnection ?: return false
            val before = ic.getTextBeforeCursor(6, 0)?.toString().orEmpty().trimEnd()
            return before.endsWith(".") || before.endsWith("!") || before.endsWith("?")
        }

        override fun endsWithWhitespace(): Boolean {
            val ic = currentInputConnection ?: return true
            val before = ic.getTextBeforeCursor(1, 0)?.toString().orEmpty()
            return before.isEmpty() || before.last().isWhitespace()
        }

        override fun canConvertDoubleSpaceToPeriod(): Boolean {
            val ic = currentInputConnection ?: return false
            val before = ic.getTextBeforeCursor(2, 0)?.toString().orEmpty()
            if (before.length < 2 || before[1] != ' ') return false
            val prev = before[0]
            return prev.isLetterOrDigit() || prev == ')' || prev == ']' || prev == '"' || prev == '\'' || prev == '%'
        }

        override fun replaceTrailingSpaceWithPeriodSpace() {
            val ic = currentInputConnection ?: return
            ic.beginBatchEdit()
            try {
                ic.deleteSurroundingText(1, 0)
                ic.commitText(". ", 1)
            } finally {
                ic.endBatchEdit()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        savedStateController.performRestore(null)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)

        deps = CboardDependencies.get(applicationContext)
        voiceController = VoiceInputController(applicationContext)
        controller = CboardKeyboardController(
            scope = serviceScope,
            vaultRepo = deps.vaultRepository,
            prefsRepo = deps.preferencesRepository,
            translator = deps.translationService,
            voiceController = voiceController,
            textTarget = imeTextTarget,
            onOpenMainAppVault = {
                val intent = Intent(this, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    putExtra(MainActivity.EXTRA_START_ROUTE, MainActivity.ROUTE_VAULT)
                }
                startActivity(intent)
            }
        )
    }

    override fun onCreateInputView(): View {
        val decorView = window?.window?.decorView
        decorView?.setViewTreeLifecycleOwner(this)
        decorView?.setViewTreeViewModelStoreOwner(this)
        decorView?.setViewTreeSavedStateRegistryOwner(this)

        return ComposeView(this).apply {
            setViewTreeLifecycleOwner(this@CboardImeService)
            setViewTreeViewModelStoreOwner(this@CboardImeService)
            setViewTreeSavedStateRegistryOwner(this@CboardImeService)
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
            setContent {
                val prefs by controller.preferences.collectAsStateWithLifecycle()
                CboardTheme(themeMode = prefs.themeMode) {
                    CboardKeyboardView(
                        controller = controller,
                        onRequestMicPermission = {
                            val intent = Intent(this@CboardImeService, MainActivity::class.java).apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                putExtra(MainActivity.EXTRA_REQUEST_MIC, true)
                            }
                            startActivity(intent)
                        },
                        modifier = Modifier.navigationBarsPadding()
                    )
                }
            }
        }
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        controller.refreshSuggestions()
    }

    override fun onWindowShown() {
        super.onWindowShown()
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        controller.refreshSuggestions()
    }

    override fun onWindowHidden() {
        super.onWindowHidden()
        voiceController.stopListening()
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
    }

    override fun onDestroy() {
        voiceController.stopListening()
        serviceScope.cancel()
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        store.clear()
        super.onDestroy()
    }
}
