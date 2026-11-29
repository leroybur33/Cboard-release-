package com.example.voice

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

sealed interface VoiceInputState {
    data object Idle : VoiceInputState
    data class Listening(val partialText: String = "") : VoiceInputState
    data class Error(val message: String) : VoiceInputState
}

/**
 * Reliable, offline-capable Voice-to-Text controller backed by Android SpeechRecognizer.
 * Handles on-device speech recognition (API 31+), EXTRA_PREFER_OFFLINE fallback,
 * busy-recognizer recovery retries, partial-speech preservation, and main-thread safety.
 */
class VoiceInputController(private val context: Context) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var speechRecognizer: SpeechRecognizer? = null
    private var sessionCounter: Long = 0L
    private var lastPartialText: String = ""
    private var resultDelivered: Boolean = false
    private var activeOnFinalResult: ((String) -> Unit)? = null
    private var stopFallbackRunnable: Runnable? = null
    private var pendingRetryRunnable: Runnable? = null

    private val _state = MutableStateFlow<VoiceInputState>(VoiceInputState.Idle)
    val state: StateFlow<VoiceInputState> = _state.asStateFlow()

    fun hasAudioPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun isAvailable(): Boolean {
        val onDevice = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            runCatching { SpeechRecognizer.isOnDeviceRecognitionAvailable(context) }.getOrDefault(false)
        val standard = runCatching { SpeechRecognizer.isRecognitionAvailable(context) }.getOrDefault(false)
        return onDevice || standard
    }

    fun startListening(
        localeTag: String,
        preferOffline: Boolean = true,
        onFinalResult: (String) -> Unit
    ) {
        runOnMain {
            if (!hasAudioPermission()) {
                _state.value = VoiceInputState.Error("Microphone permission required for voice-to-text.")
                return@runOnMain
            }
            if (!isAvailable()) {
                _state.value = VoiceInputState.Error("No speech recognition engine found on this device.")
                return@runOnMain
            }
            beginSession(
                localeTag = localeTag,
                useOnDevice = preferOffline,
                preferOfflineExtra = preferOffline,
                retriesLeft = 2,
                onFinalResult = onFinalResult
            )
        }
    }

    private fun beginSession(
        localeTag: String,
        useOnDevice: Boolean,
        preferOfflineExtra: Boolean,
        retriesLeft: Int,
        onFinalResult: (String) -> Unit
    ) {
        cleanupRecognizerInternal()
        sessionCounter += 1L
        val mySession = sessionCounter
        lastPartialText = ""
        resultDelivered = false
        activeOnFinalResult = onFinalResult

        val canUseOnDevice = useOnDevice &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            runCatching { SpeechRecognizer.isOnDeviceRecognitionAvailable(context) }.getOrDefault(false)

        val recognizer = runCatching {
            if (canUseOnDevice && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
            } else {
                SpeechRecognizer.createSpeechRecognizer(context)
            }
        }.getOrElse {
            runCatching { SpeechRecognizer.createSpeechRecognizer(context) }.getOrNull()
        }

        if (recognizer == null) {
            _state.value = VoiceInputState.Error("Speech recognizer unavailable on this device.")
            return
        }

        speechRecognizer = recognizer
        _state.value = VoiceInputState.Listening("")

        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                if (mySession != sessionCounter) return
                _state.value = VoiceInputState.Listening(lastPartialText)
            }

            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}

            override fun onError(error: Int) {
                if (mySession != sessionCounter || resultDelivered) return
                cancelStopFallback()

                // Preserve already-heard partial dictation on end-of-speech / no-match / client cancel
                val capturedPartial = lastPartialText.trim()
                if (capturedPartial.isNotEmpty() && (
                        error == SpeechRecognizer.ERROR_NO_MATCH ||
                            error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT ||
                            error == SpeechRecognizer.ERROR_CLIENT
                        )
                ) {
                    deliverText(capturedPartial)
                    return
                }

                // Recover automatically when language pack or busy binder causes an initial failure
                if (retriesLeft > 0) {
                    val shouldRetryStandard = (canUseOnDevice || preferOfflineExtra) && (
                        error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED ||
                            error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ||
                            error == SpeechRecognizer.ERROR_CLIENT ||
                            error == 14 // ERROR_CANNOT_CHECK_SUPPORT
                        )
                    val shouldRetryBusy = error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY ||
                        error == SpeechRecognizer.ERROR_CLIENT
                    val shouldRetryOffline = !preferOfflineExtra && (
                        error == SpeechRecognizer.ERROR_NETWORK ||
                            error == SpeechRecognizer.ERROR_NETWORK_TIMEOUT ||
                            error == SpeechRecognizer.ERROR_SERVER
                        )

                    if (shouldRetryStandard || shouldRetryBusy || shouldRetryOffline) {
                        val nextLocale = if (error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED ||
                            error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE
                        ) {
                            Locale.getDefault().toLanguageTag().ifBlank { "en-US" }
                        } else {
                            localeTag
                        }
                        val nextPreferOffline = when {
                            shouldRetryOffline -> true
                            shouldRetryStandard -> false
                            else -> preferOfflineExtra
                        }
                        cleanupRecognizerInternal()
                        val retryTask = Runnable {
                            beginSession(
                                localeTag = nextLocale,
                                useOnDevice = false,
                                preferOfflineExtra = nextPreferOffline,
                                retriesLeft = retriesLeft - 1,
                                onFinalResult = onFinalResult
                            )
                        }
                        pendingRetryRunnable = retryTask
                        mainHandler.postDelayed(retryTask, 180L)
                        return
                    }
                }

                cleanupRecognizerInternal()
                val msg = when (error) {
                    SpeechRecognizer.ERROR_AUDIO -> "Audio recording error — check microphone access."
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission denied."
                    SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
                        "Offline speech pack not installed for $localeTag. Download it in Android Settings → Languages / Speech."
                    SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ->
                        "Offline voice pack for $localeTag unavailable on this device."
                    SpeechRecognizer.ERROR_NO_MATCH -> "Didn't catch that. Speak clearly and tap mic to retry."
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "No speech detected."
                    SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Speech engine busy — tap mic again."
                    else -> "Voice input error ($error)."
                }
                _state.value = VoiceInputState.Error(msg)
            }

            override fun onResults(results: Bundle?) {
                if (mySession != sessionCounter || resultDelivered) return
                cancelStopFallback()
                val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                val finalText = matches?.firstOrNull()?.trim().orEmpty()
                    .ifBlank { lastPartialText.trim() }
                deliverText(finalText)
            }

            override fun onPartialResults(partialResults: Bundle?) {
                if (mySession != sessionCounter || resultDelivered) return
                val partial = partialResults
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                    .orEmpty()
                if (partial.isNotEmpty()) {
                    lastPartialText = partial
                    _state.value = VoiceInputState.Listening(partial)
                }
            }

            override fun onEvent(eventType: Int, params: Bundle?) {}
        })

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, localeTag)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            if (preferOfflineExtra) {
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            }
        }

        try {
            recognizer.startListening(intent)
        } catch (t: Throwable) {
            cleanupRecognizerInternal()
            _state.value = VoiceInputState.Error(t.localizedMessage ?: "Failed to start voice input.")
        }
    }

    /**
     * Gracefully finishes the current dictation session when user taps Mic to stop early,
     * preserving any captured partial words even if the engine omits onResults().
     */
    fun finishListening() {
        runOnMain {
            val recognizer = speechRecognizer
            if (recognizer == null) {
                if (_state.value is VoiceInputState.Listening) {
                    _state.value = VoiceInputState.Idle
                }
                return@runOnMain
            }
            val currentSession = sessionCounter
            runCatching { recognizer.stopListening() }
            cancelStopFallback()
            val fallback = Runnable {
                if (currentSession == sessionCounter && !resultDelivered) {
                    val text = lastPartialText.trim()
                    if (text.isNotEmpty()) {
                        deliverText(text)
                    } else {
                        stopListening()
                    }
                }
            }
            stopFallbackRunnable = fallback
            mainHandler.postDelayed(fallback, 900L)
        }
    }

    fun stopListening() {
        runOnMain {
            sessionCounter += 1L
            cleanupRecognizerInternal()
            lastPartialText = ""
            activeOnFinalResult = null
            if (_state.value is VoiceInputState.Listening) {
                _state.value = VoiceInputState.Idle
            }
        }
    }

    fun clearError() {
        if (_state.value is VoiceInputState.Error) {
            _state.value = VoiceInputState.Idle
        }
    }

    private fun deliverText(text: String) {
        resultDelivered = true
        val callback = activeOnFinalResult
        activeOnFinalResult = null
        lastPartialText = ""
        cleanupRecognizerInternal()
        _state.value = VoiceInputState.Idle
        if (text.isNotBlank()) {
            callback?.invoke(text)
        }
    }

    private fun cleanupRecognizerInternal() {
        cancelStopFallback()
        pendingRetryRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingRetryRunnable = null
        speechRecognizer?.let { r ->
            runCatching { r.cancel() }
            runCatching { r.destroy() }
        }
        speechRecognizer = null
    }

    private fun cancelStopFallback() {
        stopFallbackRunnable?.let { mainHandler.removeCallbacks(it) }
        stopFallbackRunnable = null
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }
}
