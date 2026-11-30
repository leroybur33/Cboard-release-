package com.example.ui.screens

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.BuildConfig
import com.example.data.EncryptionMode
import com.example.data.KeyboardLanguage
import com.example.system.UpdateCheckResult
import com.example.system.VaultAuthenticator
import com.example.ui.CboardViewModel
import com.example.ui.theme.CboardThemeMode

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    viewModel: CboardViewModel,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val prefs by viewModel.preferences.collectAsStateWithLifecycle()
    val apkMetadata by viewModel.apkMetadata.collectAsStateWithLifecycle()
    val updateResult by viewModel.updateResult.collectAsStateWithLifecycle()
    val lastSavedApk by viewModel.lastSavedApk.collectAsStateWithLifecycle()
    val isExportingApk by viewModel.isExportingApk.collectAsStateWithLifecycle()
    var showPreDownloadUpdateDialog by remember { mutableStateOf(false) }
    var showGoSideloadDialog by remember { mutableStateOf(false) }
    var updateUrlInput by remember(prefs.updateManifestUrl) {
        mutableStateOf(prefs.updateManifestUrl)
    }

    val saveApkLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("*/*")
    ) { uri ->
        uri?.let { viewModel.saveApkToUri(it, lowRamGoEdition = false) }
    }

    val saveGoApkLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("*/*")
    ) { uri ->
        uri?.let { viewModel.saveApkToUri(it, lowRamGoEdition = true) }
    }

    if (showGoSideloadDialog) {
        AlertDialog(
            onDismissRequest = { showGoSideloadDialog = false },
            title = { Text("Sideload Low-RAM (Android Go)") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            val meta = apkMetadata
                            val minSdkLabel = meta?.minSdkVersion ?: 24
                            val standaloneLabel = if (meta?.isStandaloneUniversalApk != false) {
                                "Single-File Universal APK (Ready)"
                            } else {
                                "Single-File APK Export"
                            }
                            val abiLabel = if (meta == null || meta.supportedAbis.isEmpty()) {
                                "All ABIs (ARMv7 / ARM64 / x86)"
                            } else {
                                meta.supportedAbis.joinToString(", ")
                            }
                            Text(
                                text = "minSdk $minSdkLabel (Android 7.0+ / Go) · $standaloneLabel",
                                style = MaterialTheme.typography.labelLarge
                            )
                            Text(
                                text = "ABIs: $abiLabel",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            if (meta?.isSystemLowRamDevice == true) {
                                Text(
                                    text = "✓ Android Go / Low-RAM hardware detected on this device.",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.secondary
                                )
                            }
                            if (meta?.isPlayIntegrityLocked == true) {
                                Text(
                                    text = "⚠ Play Automatic Protection detected in this Play Store copy — sideloading it to another device will prompt for Google Play. Turn off Automatic Integrity Protection in Play Console or export a direct APK from AI Studio.",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.error
                                )
                            }
                        }
                    }

                    SettingsToggleRow(
                        title = "Low-RAM Android Go Engine",
                        subtitle = "Uses a single RGB_565 bitmap layer (~8x less RAM) and disables key decay animations.",
                        checked = prefs.lowRamGoMode,
                        onCheckedChange = { viewModel.setLowRamGoMode(it) },
                        testTag = "dialog_low_ram_go_toggle"
                    )

                    val sdk = apkMetadata?.minSdkVersion ?: 24
                    Text(
                        text = "Saves a single Cboard Android Go APK (minSdk $sdk) directly to Downloads so you can tap it in Files to install.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    val avail = updateResult as? UpdateCheckResult.UpdateAvailable
                    if (avail != null) {
                        OutlinedButton(
                            onClick = {
                                val targetUrl = avail.goDownloadUrl ?: avail.downloadUrl
                                runCatching {
                                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(targetUrl)))
                                }
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Download Online v${avail.latestVersionName} Go Build")
                        }
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        showGoSideloadDialog = false
                        viewModel.saveApkDirectly(lowRamGoEdition = true) { suggestedName ->
                            saveGoApkLauncher.launch(suggestedName)
                        }
                    },
                    modifier = Modifier.testTag("confirm_save_go_apk_button")
                ) {
                    Text("Save Go APK")
                }
            },
            dismissButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    TextButton(
                        onClick = {
                            showGoSideloadDialog = false
                            viewModel.shareApk(lowRamGoEdition = true) { chooser ->
                                context.startActivity(chooser)
                            }
                        },
                        modifier = Modifier.testTag("share_go_apk_button")
                    ) {
                        Text("Share to Go")
                    }
                    TextButton(onClick = { showGoSideloadDialog = false }) {
                        Text("Close")
                    }
                }
            }
        )
    }

    if (showPreDownloadUpdateDialog) {
        AlertDialog(
            onDismissRequest = { showPreDownloadUpdateDialog = false },
            title = { Text("APK Backup & Version Check") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "Checking for the latest Cboard release before exporting your sideload APK…",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    when (val res = updateResult) {
                        UpdateCheckResult.Idle, UpdateCheckResult.Checking -> {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                                Text("Checking release manifest…", style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                        is UpdateCheckResult.UpToDate -> {
                            Text(
                                text = "✓ You are on the latest version (v${res.currentVersion}). Ready to save APK.",
                                color = MaterialTheme.colorScheme.secondary,
                                style = MaterialTheme.typography.bodyMedium
                            )
                        }
                        is UpdateCheckResult.UpdateAvailable -> {
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = MaterialTheme.colorScheme.secondaryContainer
                            ) {
                                Column(
                                    modifier = Modifier.padding(10.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Text(
                                        text = "Newer version available: v${res.latestVersionName}",
                                        style = MaterialTheme.typography.titleMedium
                                    )
                                    Text(res.releaseNotes, style = MaterialTheme.typography.bodyMedium)
                                }
                            }
                        }
                        is UpdateCheckResult.OfflineBlocked -> {
                            Text(
                                text = "${res.message} You can still export your installed v${BuildConfig.VERSION_NAME} APK offline.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                        is UpdateCheckResult.Error -> {
                            Text(
                                text = "${res.message} You can still save your current v${BuildConfig.VERSION_NAME} APK for sideloading or backup.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            },
            confirmButton = {
                val avail = updateResult as? UpdateCheckResult.UpdateAvailable
                if (avail != null) {
                    Button(
                        onClick = {
                            showPreDownloadUpdateDialog = false
                            runCatching {
                                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(avail.downloadUrl)))
                            }
                        }
                    ) {
                        Text("Download v${avail.latestVersionName}")
                    }
                } else {
                    Button(
                        onClick = {
                            showPreDownloadUpdateDialog = false
                            viewModel.saveApkDirectly(lowRamGoEdition = false) { suggestedName ->
                                saveApkLauncher.launch(suggestedName)
                            }
                        },
                        modifier = Modifier.testTag("confirm_save_apk_button")
                    ) {
                        Text("Save APK File")
                    }
                }
            },
            dismissButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (updateResult is UpdateCheckResult.UpdateAvailable) {
                        TextButton(
                            onClick = {
                                showPreDownloadUpdateDialog = false
                                viewModel.saveApkDirectly(lowRamGoEdition = false) { suggestedName ->
                                    saveApkLauncher.launch(suggestedName)
                                }
                            }
                        ) {
                            Text("Save Current")
                        }
                    }
                    TextButton(
                        onClick = {
                            showPreDownloadUpdateDialog = false
                            saveApkLauncher.launch(viewModel.recommendedExportFileName(lowRamGoEdition = false))
                        }
                    ) {
                        Text("Choose Folder")
                    }
                    TextButton(onClick = { showPreDownloadUpdateDialog = false }) {
                        Text("Cancel")
                    }
                }
            }
        )
    }

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
        contentPadding = PaddingValues(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // 1. Appearance & Dark Mode
        item {
            SettingsCard(
                icon = Icons.Default.Palette,
                title = "Appearance & Eye Comfort"
            ) {
                Text(
                    text = "Applies across both the Cboard app and the system-wide keyboard.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    CboardThemeMode.entries.forEach { mode ->
                        FilterChip(
                            selected = prefs.themeMode == mode,
                            onClick = { viewModel.setThemeMode(mode) },
                            label = { Text(mode.label) },
                            modifier = Modifier.testTag("theme_chip_${mode.name.lowercase()}")
                        )
                    }
                }
            }
        }

        // 2. Multi-Language Support
        item {
            SettingsCard(
                icon = Icons.Default.Language,
                title = "Keyboard Language"
            ) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    KeyboardLanguage.entries.forEach { lang ->
                        FilterChip(
                            selected = prefs.activeLanguage == lang,
                            onClick = { viewModel.setLanguage(lang) },
                            label = { Text(lang.displayName) },
                            modifier = Modifier.testTag("lang_chip_${lang.code}")
                        )
                    }
                }
            }
        }

        // 3. Privacy, Offline Mode & Typing Engine
        item {
            SettingsCard(
                icon = Icons.Default.Security,
                title = "Privacy & Typing Engine"
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = "Always-Offline Keyboard (Active)",
                        style = MaterialTheme.typography.titleMedium
                    )
                    Text(
                        text = "Keyboard typing, dictionary, encryption, and EN↔ES translation run 100% locally with zero network access.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.secondary
                    )
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))
                SettingsToggleRow(
                    title = "Gesture / Glide Typing",
                    subtitle = "Swipe continuously across letters to decode words.",
                    checked = prefs.gestureTypingEnabled,
                    onCheckedChange = { viewModel.setGestureTyping(it) },
                    testTag = "setting_gesture_typing"
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))
                SettingsToggleRow(
                    title = "Auto-Correction",
                    subtitle = "Automatically correct misspelled words when tapping the spacebar.",
                    checked = prefs.autoCorrectEnabled,
                    onCheckedChange = { viewModel.setAutoCorrect(it) },
                    testTag = "setting_auto_correct"
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))
                SettingsToggleRow(
                    title = "Number Row",
                    subtitle = "Show dedicated 1–0 row above QWERTY keys.",
                    checked = prefs.showNumberRow,
                    onCheckedChange = { viewModel.setShowNumberRow(it) },
                    testTag = "setting_number_row"
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))
                SettingsToggleRow(
                    title = "Tactile Haptic Feedback",
                    subtitle = "Subtle keycap vibration on tap and glide.",
                    checked = prefs.hapticFeedback,
                    onCheckedChange = { viewModel.setHapticFeedback(it) },
                    testTag = "setting_haptics"
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "Automated Encryption Engine",
                        style = MaterialTheme.typography.titleMedium
                    )
                    Text(
                        text = "Hyper Encrypt (🔒CB2:) cascades ChaCha20 + HMAC-SHA512 + AES-256-GCM with fresh per-message ephemeral forward secrecy and 64-byte bucket padding. Standard (🔒CB1:) produces shorter tokens. Both unlock automatically on tap.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        EncryptionMode.entries.forEach { mode ->
                            FilterChip(
                                selected = prefs.encryptionMode == mode,
                                onClick = { viewModel.setEncryptionMode(mode) },
                                label = { Text(mode.label) },
                                modifier = Modifier.testTag("encryption_mode_${mode.code}")
                            )
                        }
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))
                SettingsToggleRow(
                    title = "Auto-Detect Clipboard Ciphertexts",
                    subtitle = "Highlight 🔓 Unlock when a 🔒CB1 or 🔒CB2 payload is copied.",
                    checked = prefs.autoDecryptClipboard,
                    onCheckedChange = { viewModel.setAutoDecryptClipboard(it) },
                    testTag = "setting_clipboard_detect"
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))
                SettingsToggleRow(
                    title = "Low-RAM Android Go Mode",
                    subtitle = "Reduces keyboard bitmap memory ~8x (RGB_565 single cache) for 1–2 GB RAM devices.",
                    checked = prefs.lowRamGoMode,
                    onCheckedChange = { viewModel.setLowRamGoMode(it) },
                    testTag = "setting_low_ram_go"
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))
                SettingsToggleRow(
                    title = "Screen & Screenshot Lock (FLAG_SECURE)",
                    subtitle = "Blocks screenshots, screen recording, and recent-apps thumbnails inside Cboard.",
                    checked = prefs.screenPrivacyLockEnabled,
                    onCheckedChange = { viewModel.setScreenPrivacyLock(it) },
                    testTag = "setting_screen_privacy_lock"
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))
                SettingsToggleRow(
                    title = "Biometric / PIN Vault Lock",
                    subtitle = "Requires fingerprint, face, or device PIN before opening Key Vault.",
                    checked = prefs.vaultLockEnabled,
                    onCheckedChange = { wantEnable ->
                        if (wantEnable && !VaultAuthenticator.isDeviceLockConfigured(context)) {
                            viewModel.showFeedback("Set a PIN, pattern, or fingerprint in Android Settings first.")
                        } else {
                            viewModel.setVaultLockEnabled(wantEnable)
                        }
                    },
                    testTag = "setting_vault_lock"
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))
                SettingsToggleRow(
                    title = "Auto-Hide Decrypted Popup (15s)",
                    subtitle = "Automatically closes the decrypted message preview after 15 seconds.",
                    checked = prefs.autoHideDecryptedPopup,
                    onCheckedChange = { viewModel.setAutoHideDecryptedPopup(it) },
                    testTag = "setting_auto_hide_popup"
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "Auto-Clear Sensitive Clipboard",
                        style = MaterialTheme.typography.titleMedium
                    )
                    Text(
                        text = "Keyboard countdown + background WorkManager wipes copied keys or ciphertexts after delay (or use the 1-tap Wipe button in the keyboard drawer).",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        com.example.system.ClipboardClearDuration.entries.forEach { duration ->
                            FilterChip(
                                selected = prefs.clipboardClearSeconds == duration.seconds,
                                onClick = { viewModel.setClipboardClearSeconds(duration.seconds) },
                                label = { Text(duration.label) },
                                modifier = Modifier.testTag("clipboard_clear_${duration.seconds}")
                            )
                        }
                    }
                }
            }
        }

        // 4. APK Export, Sideloading, Sharing & Auto-Update Checker
        item {
            SettingsCard(
                icon = Icons.Default.SystemUpdate,
                title = "APK Backup, Sideload & Auto-Updater"
            ) {
                apkMetadata?.let { meta ->
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                text = "Installed Build: v${meta.versionName} (Code ${meta.versionCode}) · ${meta.apkSizeMb} · minSdk ${meta.minSdkVersion}",
                                style = MaterialTheme.typography.labelLarge
                            )
                            Text(
                                text = "Package: ${meta.packageName}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                text = "APK SHA-256: ${meta.sha256Checksum.take(24)}…",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.secondary
                            )
                            if (meta.isPlayIntegrityLocked) {
                                Text(
                                    text = "⚠ Play Automatic Protection active on this Play-installed copy: sideloading this export to another device will ask for Google Play. Disable Automatic Protection in Play Console or install from a direct APK build.",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.error
                                )
                            }
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = {
                            viewModel.checkForUpdates()
                            showPreDownloadUpdateDialog = true
                        },
                        modifier = Modifier
                            .weight(1f)
                            .testTag("download_apk_button")
                    ) {
                        Icon(Icons.Default.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.size(6.dp))
                        Text("Download APK")
                    }

                    OutlinedButton(
                        onClick = {
                            viewModel.shareApk(lowRamGoEdition = false) { chooser ->
                                context.startActivity(chooser)
                            }
                        },
                        modifier = Modifier
                            .weight(1f)
                            .testTag("share_apk_button")
                    ) {
                        Icon(Icons.Default.Share, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.size(6.dp))
                        Text("Share APK")
                    }
                }

                FilledTonalButton(
                    onClick = {
                        if (updateResult == UpdateCheckResult.Idle) {
                            viewModel.checkForUpdates()
                        }
                        showGoSideloadDialog = true
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("sideload_go_apk_button")
                ) {
                    Icon(Icons.Default.Memory, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.size(8.dp))
                    Text("Sideload Low-RAM (Android Go)")
                }

                if (isExportingApk) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                        Text("Preparing & saving APK package…", style = MaterialTheme.typography.bodyMedium)
                    }
                }

                lastSavedApk?.let { saved ->
                    val mb = String.format("%.2f MB", saved.bytesWritten / (1024.0 * 1024.0))
                    val locationLabel = if (saved.savedToDownloads) "Saved to Downloads" else "Saved to chosen folder"
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("saved_apk_status_card")
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                text = "✓ $locationLabel: ${saved.fileName}",
                                style = MaterialTheme.typography.labelLarge
                            )
                            Text(
                                text = if (saved.lowRamGoEdition) {
                                    "$mb · Low-RAM Android Go single-file APK — tap in Files to install."
                                } else {
                                    "$mb · Single-file APK — tap in Files to install."
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSecondaryContainer
                            )
                            if (saved.hadSplitConfigs) {
                                Text(
                                    text = "Note: If your current Play install used legacy splits, update to v15+ from Play so universal single-file APKs export with all resources.",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer
                                )
                            }
                        }
                    }
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))

                OutlinedTextField(
                    value = updateUrlInput,
                    onValueChange = { updateUrlInput = it },
                    label = { Text("GitHub Repo or Update Feed URL") },
                    placeholder = { Text("https://github.com/lburaczewski/cboard") },
                    supportingText = {
                        Text("Default: https://github.com/lburaczewski/cboard — tap Check Updates to pull latest unlocked builds.")
                    },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("update_manifest_url_input")
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedButton(
                        onClick = {
                            viewModel.setUpdateManifestUrl(updateUrlInput)
                            viewModel.showFeedback("Saved update URL.")
                        },
                        modifier = Modifier.testTag("save_update_url_button")
                    ) {
                        Text("Save URL")
                    }

                    Button(
                        onClick = { viewModel.checkForUpdates(updateUrlInput) },
                        enabled = updateResult !is UpdateCheckResult.Checking,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("check_updates_button")
                    ) {
                        if (updateResult is UpdateCheckResult.Checking) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.onPrimary
                            )
                            Spacer(modifier = Modifier.size(8.dp))
                        }
                        Text("Check Updates")
                    }

                    OutlinedButton(
                        onClick = {
                            val link = updateUrlInput.trim().takeIf { it.startsWith("https://") }
                                ?: "https://ais-pre-agrq6hya6n7psxdboysbkd-300696030601.us-east1.run.app"
                            runCatching {
                                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(link)))
                            }
                        },
                        modifier = Modifier.testTag("open_release_link_button")
                    ) {
                        Icon(Icons.AutoMirrored.Filled.OpenInNew, contentDescription = "Open Release Link", modifier = Modifier.size(18.dp))
                    }
                }

                when (val res = updateResult) {
                    UpdateCheckResult.Idle -> Unit
                    UpdateCheckResult.Checking -> Text(
                        text = "Checking release manifest…",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    is UpdateCheckResult.UpToDate -> Text(
                        text = "Up to date (v${res.currentVersion}).",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.secondary
                    )
                    is UpdateCheckResult.UpdateAvailable -> {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.secondaryContainer,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier.padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    text = "Update Available: v${res.latestVersionName} (Code ${res.latestVersionCode})",
                                    style = MaterialTheme.typography.titleMedium
                                )
                                Text(text = res.releaseNotes, style = MaterialTheme.typography.bodyMedium)
                                Button(
                                    onClick = {
                                        runCatching {
                                            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(res.downloadUrl)))
                                        }
                                    }
                                ) {
                                    Text("Open Update Download")
                                }
                            }
                        }
                    }
                    is UpdateCheckResult.OfflineBlocked -> Text(
                        text = res.message,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                    is UpdateCheckResult.Error -> Text(
                        text = res.message,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        }
    }
}

@Composable
private fun SettingsCard(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    content: @Composable () -> Unit
) {
    Card(
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        modifier = Modifier
            .widthIn(max = 680.dp)
            .fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(imageVector = icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                Text(text = title, style = MaterialTheme.typography.titleLarge)
            }
            content()
        }
    }
}

@Composable
private fun SettingsToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    testTag: String
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) }
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(text = title, style = MaterialTheme.typography.titleMedium)
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = Modifier.testTag(testTag)
        )
    }
}
