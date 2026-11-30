package com.example.data

import android.app.ActivityManager
import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.BuildConfig
import com.example.ui.theme.CboardThemeMode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.cboardDataStore: DataStore<Preferences> by preferencesDataStore(name = "cboard_prefs")

enum class KeyboardLanguage(
    val code: String,
    val displayName: String,
    val shortCode: String,
    val spaceLabel: String,
    val localeTag: String
) {
    EN_US("en", "English (US)", "EN", "English", "en-US"),
    ES_ES("es", "Español", "ES", "Español", "es-ES"),
    FR_FR("fr", "Français", "FR", "Français", "fr-FR"),
    DE_DE("de", "Deutsch", "DE", "Deutsch", "de-DE"),
    PT_BR("pt", "Português", "PT", "Português", "pt-BR");

    companion object {
        fun fromCode(code: String?): KeyboardLanguage {
            return entries.firstOrNull { it.code == code } ?: EN_US
        }
    }
}

enum class EncryptionMode(
    val code: String,
    val label: String,
    val badge: String
) {
    HYPER("hyper", "Hyper Encrypt (🔒CB2:)", "🔒⚡ Hyper"),
    STANDARD("standard", "Standard AES-256 (🔒CB1:)", "🔒 Standard");

    companion object {
        fun fromCode(code: String?): EncryptionMode {
            return entries.firstOrNull { it.code == code || it.name.equals(code, ignoreCase = true) } ?: HYPER
        }
    }
}

data class CboardPreferences(
    val themeMode: CboardThemeMode = CboardThemeMode.SYSTEM,
    val offlinePrivacyMode: Boolean = true,
    val activeLanguage: KeyboardLanguage = KeyboardLanguage.EN_US,
    val showNumberRow: Boolean = false,
    val hapticFeedback: Boolean = true,
    val gestureTypingEnabled: Boolean = true,
    val autoCorrectEnabled: Boolean = true,
    val autoDecryptClipboard: Boolean = true,
    val encryptionMode: EncryptionMode = EncryptionMode.HYPER,
    val activeContactId: String? = null,
    val myDisplayName: String = "My Cboard Device",
    val updateManifestUrl: String = "https://github.com/lburaczewski/cboard",
    val clipboardClearSeconds: Int = 60,
    val lowRamGoMode: Boolean = false,
    val screenPrivacyLockEnabled: Boolean = false,
    val vaultLockEnabled: Boolean = false,
    val autoHideDecryptedPopup: Boolean = true
)

class CboardPreferencesRepository(private val context: Context) {

    private object Keys {
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val OFFLINE_PRIVACY_MODE = booleanPreferencesKey("offline_privacy_mode")
        val ACTIVE_LANGUAGE = stringPreferencesKey("active_language")
        val SHOW_NUMBER_ROW = booleanPreferencesKey("show_number_row")
        val HAPTIC_FEEDBACK = booleanPreferencesKey("haptic_feedback")
        val GESTURE_TYPING = booleanPreferencesKey("gesture_typing")
        val AUTO_CORRECT = booleanPreferencesKey("auto_correct")
        val AUTO_DECRYPT_CLIPBOARD = booleanPreferencesKey("auto_decrypt_clipboard")
        val ENCRYPTION_MODE = stringPreferencesKey("encryption_mode")
        val ACTIVE_CONTACT_ID = stringPreferencesKey("active_contact_id")
        val MY_DISPLAY_NAME = stringPreferencesKey("my_display_name")
        val UPDATE_MANIFEST_URL = stringPreferencesKey("update_manifest_url")
        val CLIPBOARD_CLEAR_SECONDS = androidx.datastore.preferences.core.intPreferencesKey("clipboard_clear_seconds")
        val LOW_RAM_GO_MODE = booleanPreferencesKey("low_ram_go_mode")
        val SCREEN_PRIVACY_LOCK = booleanPreferencesKey("screen_privacy_lock")
        val VAULT_LOCK_ENABLED = booleanPreferencesKey("vault_lock_enabled")
        val AUTO_HIDE_DECRYPTED_POPUP = booleanPreferencesKey("auto_hide_decrypted_popup")
    }

    private fun detectSystemLowRamDevice(): Boolean {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return false
        return am.isLowRamDevice
    }

    val preferences: Flow<CboardPreferences> = context.cboardDataStore.data.map { prefs ->
        val themeStr = prefs[Keys.THEME_MODE]
        val theme = CboardThemeMode.entries.firstOrNull { it.name == themeStr } ?: CboardThemeMode.SYSTEM
        CboardPreferences(
            themeMode = theme,
            offlinePrivacyMode = true,
            activeLanguage = KeyboardLanguage.fromCode(prefs[Keys.ACTIVE_LANGUAGE]),
            showNumberRow = prefs[Keys.SHOW_NUMBER_ROW] ?: false,
            hapticFeedback = prefs[Keys.HAPTIC_FEEDBACK] ?: true,
            gestureTypingEnabled = prefs[Keys.GESTURE_TYPING] ?: true,
            autoCorrectEnabled = prefs[Keys.AUTO_CORRECT] ?: true,
            autoDecryptClipboard = prefs[Keys.AUTO_DECRYPT_CLIPBOARD] ?: true,
            encryptionMode = EncryptionMode.fromCode(prefs[Keys.ENCRYPTION_MODE]),
            activeContactId = prefs[Keys.ACTIVE_CONTACT_ID],
            myDisplayName = prefs[Keys.MY_DISPLAY_NAME] ?: "My Cboard Device",
            updateManifestUrl = prefs[Keys.UPDATE_MANIFEST_URL]
                ?.takeIf { it.isNotBlank() && !it.endsWith("/cboard-release.json") && !it.contains("run.app") }
                ?: "https://github.com/lburaczewski/cboard",
            clipboardClearSeconds = prefs[Keys.CLIPBOARD_CLEAR_SECONDS] ?: 60,
            lowRamGoMode = prefs[Keys.LOW_RAM_GO_MODE] ?: detectSystemLowRamDevice(),
            screenPrivacyLockEnabled = prefs[Keys.SCREEN_PRIVACY_LOCK] ?: false,
            vaultLockEnabled = prefs[Keys.VAULT_LOCK_ENABLED] ?: false,
            autoHideDecryptedPopup = prefs[Keys.AUTO_HIDE_DECRYPTED_POPUP] ?: true
        )
    }

    suspend fun setThemeMode(mode: CboardThemeMode) {
        context.cboardDataStore.edit { it[Keys.THEME_MODE] = mode.name }
    }

    suspend fun setOfflinePrivacyMode(enabled: Boolean) {
        context.cboardDataStore.edit { it[Keys.OFFLINE_PRIVACY_MODE] = enabled }
    }

    suspend fun setActiveLanguage(language: KeyboardLanguage) {
        context.cboardDataStore.edit { it[Keys.ACTIVE_LANGUAGE] = language.code }
    }

    suspend fun setShowNumberRow(enabled: Boolean) {
        context.cboardDataStore.edit { it[Keys.SHOW_NUMBER_ROW] = enabled }
    }

    suspend fun setHapticFeedback(enabled: Boolean) {
        context.cboardDataStore.edit { it[Keys.HAPTIC_FEEDBACK] = enabled }
    }

    suspend fun setGestureTypingEnabled(enabled: Boolean) {
        context.cboardDataStore.edit { it[Keys.GESTURE_TYPING] = enabled }
    }

    suspend fun setAutoCorrectEnabled(enabled: Boolean) {
        context.cboardDataStore.edit { it[Keys.AUTO_CORRECT] = enabled }
    }

    suspend fun setAutoDecryptClipboard(enabled: Boolean) {
        context.cboardDataStore.edit { it[Keys.AUTO_DECRYPT_CLIPBOARD] = enabled }
    }

    suspend fun setActiveContactId(contactId: String?) {
        context.cboardDataStore.edit {
            if (contactId == null) it.remove(Keys.ACTIVE_CONTACT_ID)
            else it[Keys.ACTIVE_CONTACT_ID] = contactId
        }
    }

    suspend fun setMyDisplayName(name: String) {
        context.cboardDataStore.edit { it[Keys.MY_DISPLAY_NAME] = name.trim().take(32).ifBlank { "My Cboard Device" } }
    }

    suspend fun setUpdateManifestUrl(url: String) {
        context.cboardDataStore.edit { it[Keys.UPDATE_MANIFEST_URL] = url.trim() }
    }

    suspend fun setClipboardClearSeconds(seconds: Int) {
        context.cboardDataStore.edit { it[Keys.CLIPBOARD_CLEAR_SECONDS] = seconds }
    }

    suspend fun setLowRamGoMode(enabled: Boolean) {
        context.cboardDataStore.edit { it[Keys.LOW_RAM_GO_MODE] = enabled }
    }

    suspend fun setScreenPrivacyLock(enabled: Boolean) {
        context.cboardDataStore.edit { it[Keys.SCREEN_PRIVACY_LOCK] = enabled }
    }

    suspend fun setVaultLockEnabled(enabled: Boolean) {
        context.cboardDataStore.edit { it[Keys.VAULT_LOCK_ENABLED] = enabled }
    }

    suspend fun setAutoHideDecryptedPopup(enabled: Boolean) {
        context.cboardDataStore.edit { it[Keys.AUTO_HIDE_DECRYPTED_POPUP] = enabled }
    }

    suspend fun setEncryptionMode(mode: EncryptionMode) {
        context.cboardDataStore.edit { it[Keys.ENCRYPTION_MODE] = mode.code }
    }

    suspend fun applyRestoredPreferences(restored: CboardPreferences) {
        context.cboardDataStore.edit {
            it[Keys.THEME_MODE] = restored.themeMode.name
            it[Keys.ACTIVE_LANGUAGE] = restored.activeLanguage.code
            it[Keys.SHOW_NUMBER_ROW] = restored.showNumberRow
            it[Keys.HAPTIC_FEEDBACK] = restored.hapticFeedback
            it[Keys.GESTURE_TYPING] = restored.gestureTypingEnabled
            it[Keys.AUTO_CORRECT] = restored.autoCorrectEnabled
            it[Keys.AUTO_DECRYPT_CLIPBOARD] = restored.autoDecryptClipboard
            it[Keys.ENCRYPTION_MODE] = restored.encryptionMode.code
            it[Keys.MY_DISPLAY_NAME] = restored.myDisplayName
            it[Keys.UPDATE_MANIFEST_URL] = restored.updateManifestUrl
            it[Keys.CLIPBOARD_CLEAR_SECONDS] = restored.clipboardClearSeconds
            it[Keys.LOW_RAM_GO_MODE] = restored.lowRamGoMode
            it[Keys.SCREEN_PRIVACY_LOCK] = restored.screenPrivacyLockEnabled
            it[Keys.VAULT_LOCK_ENABLED] = restored.vaultLockEnabled
            it[Keys.AUTO_HIDE_DECRYPTED_POPUP] = restored.autoHideDecryptedPopup
            if (restored.activeContactId != null) {
                it[Keys.ACTIVE_CONTACT_ID] = restored.activeContactId
            }
        }
    }
}
