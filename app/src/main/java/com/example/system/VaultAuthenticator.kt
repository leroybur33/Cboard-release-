package com.example.system

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import androidx.core.content.ContextCompat

/**
 * Zero-dependency native Android authentication helper for Key Vault Lock.
 * Supports Fingerprint / Face / Device PIN / Pattern across Android 7.0+ (API 24–36),
 * including Android Go devices.
 */
object VaultAuthenticator {

    fun isDeviceLockConfigured(context: Context): Boolean {
        val km = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager ?: return false
        return km.isDeviceSecure
    }

    fun supportsPlatformBiometricPrompt(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        val bm = context.getSystemService(Context.BIOMETRIC_SERVICE) as? BiometricManager ?: return false
        val allowed = BiometricManager.Authenticators.BIOMETRIC_WEAK or
            BiometricManager.Authenticators.DEVICE_CREDENTIAL
        return bm.canAuthenticate(allowed) == BiometricManager.BIOMETRIC_SUCCESS
    }

    @Suppress("DEPRECATION")
    fun createDeviceCredentialIntent(
        context: Context,
        title: String = "Unlock Cboard Key Vault",
        description: String = "Verify your fingerprint, PIN, or pattern to access encrypted keys."
    ): Intent? {
        val km = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager ?: return null
        if (!km.isDeviceSecure) return null
        return km.createConfirmDeviceCredentialIntent(title, description)
    }

    fun authenticateWithBiometricPrompt(
        context: Context,
        title: String = "Unlock Cboard Key Vault",
        subtitle: String = "Confirm fingerprint, face, or device PIN",
        onSuccess: () -> Unit,
        onError: (String) -> Unit
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            onError("Use device credential launcher on Android 10 or below.")
            return
        }
        try {
            val allowed = BiometricManager.Authenticators.BIOMETRIC_WEAK or
                BiometricManager.Authenticators.DEVICE_CREDENTIAL
            val prompt = BiometricPrompt.Builder(context)
                .setTitle(title)
                .setSubtitle(subtitle)
                .setAllowedAuthenticators(allowed)
                .build()

            val cancellationSignal = CancellationSignal()
            prompt.authenticate(
                cancellationSignal,
                ContextCompat.getMainExecutor(context),
                object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult?) {
                        onSuccess()
                    }

                    override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) {
                        if (errorCode != BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED &&
                            errorCode != BiometricPrompt.BIOMETRIC_ERROR_CANCELED
                        ) {
                            onError(errString?.toString()?.takeIf { it.isNotBlank() } ?: "Authentication failed.")
                        }
                    }

                    override fun onAuthenticationFailed() {
                        // System prompt already gives retry feedback; keep prompt open
                    }
                }
            )
        } catch (t: Throwable) {
            onError(t.localizedMessage ?: "Biometric prompt unavailable.")
        }
    }
}
