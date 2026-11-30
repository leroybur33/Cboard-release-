package com.example.system

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

enum class ClipboardClearDuration(val seconds: Int, val label: String) {
    OFF(0, "Off"),
    SEC_30(30, "30s"),
    SEC_60(60, "60s"),
    MIN_2(120, "2m"),
    MIN_5(300, "5m");

    companion object {
        fun fromSeconds(seconds: Int?): ClipboardClearDuration {
            return entries.firstOrNull { it.seconds == seconds } ?: SEC_60
        }
    }
}

/**
 * Battery- and memory-efficient WorkManager background job that clears sensitive
 * Cboard items (encrypted ciphertexts, decrypted messages, or key bundles) from
 * the Android clipboard after the configured retention window.
 */
class ClipboardClearWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val expectedHash = inputData.getString(KEY_EXPECTED_HASH) ?: return Result.success()

        withContext(Dispatchers.Main.immediate) {
            try {
                val cm = applicationContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    ?: return@withContext
                val clip = cm.primaryClip ?: return@withContext
                if (clip.itemCount == 0) return@withContext

                val currentText = clip.getItemAt(0).coerceToText(applicationContext)?.toString().orEmpty()
                if (currentText.isEmpty()) return@withContext

                val currentHash = sha256Hex(currentText)
                val isSensitiveCboardPayload =
                    currentHash == expectedHash ||
                        currentText.contains("🔒CB1:") ||
                        currentText.contains("🔒CB2:") ||
                        currentText.startsWith("CBKEY1:")

                if (isSensitiveCboardPayload) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        cm.clearPrimaryClip()
                    } else {
                        cm.setPrimaryClip(ClipData.newPlainText("", ""))
                    }
                    Log.d(TAG, "Cleared sensitive clipboard content via WorkManager.")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to clear clipboard in worker", e)
            }
        }
        return Result.success()
    }

    companion object {
        private const val TAG = "ClipboardClearWorker"
        private const val UNIQUE_WORK_NAME = "cboard_clipboard_auto_clear"
        private const val KEY_EXPECTED_HASH = "expected_clipboard_hash"

        fun schedule(context: Context, sensitiveText: String, delaySeconds: Int) {
            val wm = WorkManager.getInstance(context.applicationContext)
            if (delaySeconds <= 0 || sensitiveText.isBlank()) {
                wm.cancelUniqueWork(UNIQUE_WORK_NAME)
                return
            }

            val request = OneTimeWorkRequestBuilder<ClipboardClearWorker>()
                .setInitialDelay(delaySeconds.toLong(), TimeUnit.SECONDS)
                .setInputData(workDataOf(KEY_EXPECTED_HASH to sha256Hex(sensitiveText)))
                .addTag(UNIQUE_WORK_NAME)
                .build()

            wm.enqueueUniqueWork(
                UNIQUE_WORK_NAME,
                ExistingWorkPolicy.REPLACE,
                request
            )
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context.applicationContext).cancelUniqueWork(UNIQUE_WORK_NAME)
        }

        fun sha256Hex(value: String): String {
            val bytes = MessageDigest.getInstance("SHA-256")
                .digest(value.toByteArray(StandardCharsets.UTF_8))
            return bytes.joinToString("") { "%02x".format(it) }
        }
    }
}
