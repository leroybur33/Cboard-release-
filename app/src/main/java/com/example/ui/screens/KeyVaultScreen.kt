package com.example.ui.screens

import android.app.Activity
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Backup
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material.icons.filled.Science
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.data.VaultContact
import com.example.system.VaultAuthenticator
import com.example.ui.CboardViewModel

@Composable
fun KeyVaultScreen(
    viewModel: CboardViewModel,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val prefs by viewModel.preferences.collectAsStateWithLifecycle()
    val contacts by viewModel.contacts.collectAsStateWithLifecycle()
    val myKeyBundle by viewModel.myKeyBundle.collectAsStateWithLifecycle()
    val myFingerprint by viewModel.myFingerprint.collectAsStateWithLifecycle()
    val qrBitmap by viewModel.myQrBitmap.collectAsStateWithLifecycle()
    val isVaultUnlocked by viewModel.isVaultUnlocked.collectAsStateWithLifecycle()

    var showScanner by remember { mutableStateOf(false) }
    var showPasteDialog by remember { mutableStateOf(false) }
    var showSandboxPeerDialog by remember { mutableStateOf(false) }
    var backupPassphraseMode by remember { mutableStateOf<String?>(null) } // "export" or "import"
    var pendingBackupPassphrase by remember { mutableStateOf("") }
    var editingName by remember(prefs.myDisplayName) { mutableStateOf(prefs.myDisplayName) }

    val exportBackupLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        val pass = pendingBackupPassphrase
        pendingBackupPassphrase = ""
        if (uri != null && pass.length >= 4) {
            viewModel.exportVaultBackupToUri(uri, pass)
        }
    }

    val importBackupLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        val pass = pendingBackupPassphrase
        pendingBackupPassphrase = ""
        if (uri != null && pass.length >= 4) {
            viewModel.importVaultBackupFromUri(uri, pass)
        }
    }

    val deviceCredentialLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            viewModel.unlockVault()
        } else {
            viewModel.showFeedback("Vault remains locked.")
        }
    }

    fun launchVaultAuth() {
        if (!VaultAuthenticator.isDeviceLockConfigured(context)) {
            viewModel.setVaultLockEnabled(false)
            viewModel.unlockVault()
            viewModel.showFeedback("No system PIN or biometric lock found — Vault Lock turned off.")
            return
        }
        if (VaultAuthenticator.supportsPlatformBiometricPrompt(context)) {
            VaultAuthenticator.authenticateWithBiometricPrompt(
                context = context,
                onSuccess = { viewModel.unlockVault() },
                onError = { err ->
                    val fallbackIntent = VaultAuthenticator.createDeviceCredentialIntent(context)
                    if (fallbackIntent != null) {
                        deviceCredentialLauncher.launch(fallbackIntent)
                    } else {
                        viewModel.showFeedback(err)
                    }
                }
            )
        } else {
            val intent = VaultAuthenticator.createDeviceCredentialIntent(context)
            if (intent != null) {
                deviceCredentialLauncher.launch(intent)
            } else {
                viewModel.showFeedback("Device credential prompt unavailable.")
            }
        }
    }

    if (prefs.vaultLockEnabled && !isVaultUnlocked) {
        Box(
            modifier = modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .padding(24.dp),
            contentAlignment = Alignment.Center
        ) {
            Card(
                shape = RoundedCornerShape(24.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                modifier = Modifier
                    .widthIn(max = 460.dp)
                    .fillMaxWidth()
                    .testTag("vault_locked_card")
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(28.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    Surface(
                        shape = RoundedCornerShape(18.dp),
                        color = MaterialTheme.colorScheme.primaryContainer,
                        modifier = Modifier.size(64.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.Default.Lock,
                                contentDescription = "Locked Key Vault",
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(32.dp)
                            )
                        }
                    }
                    Text(
                        text = "Key Vault Locked",
                        style = MaterialTheme.typography.headlineSmall,
                        textAlign = TextAlign.Center
                    )
                    Text(
                        text = "Confirm your fingerprint, face, or device PIN to view private handshake keys, QR codes, and paired contacts.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )
                    Button(
                        onClick = ::launchVaultAuth,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("unlock_vault_button")
                    ) {
                        Text("Unlock Key Vault")
                    }
                }
            }
        }
        return
    }

    if (showScanner) {
        QrScannerDialog(
            onQrScanned = { scanned ->
                showScanner = false
                viewModel.importKeyBundle(scanned, customAlias = null, verifiedViaQr = true)
            },
            onDismiss = { showScanner = false }
        )
    }

    if (showPasteDialog) {
        PasteKeyDialog(
            onImport = { bundle, alias ->
                viewModel.importKeyBundle(bundle, customAlias = alias, verifiedViaQr = false) { ok ->
                    if (ok) showPasteDialog = false
                }
            },
            onDismiss = { showPasteDialog = false }
        )
    }

    if (showSandboxPeerDialog) {
        CreateSandboxPeerDialog(
            onCreate = { alias ->
                viewModel.createSandboxPeer(alias)
                showSandboxPeerDialog = false
            },
            onDismiss = { showSandboxPeerDialog = false }
        )
    }

    backupPassphraseMode?.let { mode ->
        VaultBackupPassphraseDialog(
            isExport = mode == "export",
            onConfirm = { pass ->
                pendingBackupPassphrase = pass
                backupPassphraseMode = null
                if (mode == "export") {
                    exportBackupLauncher.launch("cboard-vault-backup.cbvault")
                } else {
                    importBackupLauncher.launch(arrayOf("*/*"))
                }
            },
            onDismiss = { backupPassphraseMode = null }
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
        // Hero Card with Bundled Illustration
        item {
            Card(
                shape = RoundedCornerShape(22.dp),
                modifier = Modifier
                    .widthIn(max = 680.dp)
                    .fillMaxWidth()
            ) {
                Box(modifier = Modifier.height(146.dp).fillMaxWidth()) {
                    Image(
                        painter = painterResource(id = R.drawable.img_cboard_hero),
                        contentDescription = "Cboard Zero-Knowledge Vault",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(
                                Brush.verticalGradient(
                                    colors = listOf(
                                        Color.Black.copy(alpha = 0.25f),
                                        Color.Black.copy(alpha = 0.82f)
                                    )
                                )
                            )
                    )
                    Column(
                        modifier = Modifier
                            .align(Alignment.BottomStart)
                            .padding(16.dp)
                    ) {
                        Text(
                            text = "Zero-Knowledge Key Vault",
                            style = MaterialTheme.typography.headlineSmall,
                            color = Color.White
                        )
                        Text(
                            text = "Swap public keys once via QR or paste. Cboard derives a shared AES-256-GCM secret forever and auto-identifies senders.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = Color.White.copy(alpha = 0.88f)
                        )
                    }
                }
            }
        }

        // My Public Identity & QR Share Card
        item {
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
                    Text("My Public Handshake Identity", style = MaterialTheme.typography.titleLarge)

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        qrBitmap?.let { bmp ->
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = Color.White,
                                modifier = Modifier.size(124.dp)
                            ) {
                                Image(
                                    bitmap = bmp.asImageBitmap(),
                                    contentDescription = "My Cboard Public Key QR Code",
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .padding(6.dp)
                                )
                            }
                        }

                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedTextField(
                                value = editingName,
                                onValueChange = {
                                    editingName = it
                                    viewModel.setDisplayName(it)
                                },
                                label = { Text("Display Name") },
                                singleLine = true,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("my_display_name_input")
                            )
                            Text(
                                text = "ECDH P-256 Fingerprint:",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                text = myFingerprint,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = { viewModel.copyText("Public Key Bundle", myKeyBundle) },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("copy_my_key_button")
                        ) {
                            Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.size(6.dp))
                            Text("Copy Key")
                        }
                        Button(
                            onClick = {
                                val sendIntent = Intent(Intent.ACTION_SEND).apply {
                                    type = "text/plain"
                                    putExtra(Intent.EXTRA_SUBJECT, "My Cboard Public Key")
                                    putExtra(Intent.EXTRA_TEXT, myKeyBundle)
                                }
                                context.startActivity(Intent.createChooser(sendIntent, "Share Cboard Public Key"))
                            },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("share_my_key_button")
                        ) {
                            Icon(Icons.Default.Share, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.size(6.dp))
                            Text("Share Key")
                        }
                    }
                }
            }
        }

        // Add Peer Key Actions
        item {
            Row(
                modifier = Modifier
                    .widthIn(max = 680.dp)
                    .fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = { showScanner = true },
                    modifier = Modifier
                        .weight(1f)
                        .testTag("scan_qr_button")
                ) {
                    Icon(Icons.Default.QrCodeScanner, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.size(6.dp))
                    Text("Scan QR")
                }
                OutlinedButton(
                    onClick = { showPasteDialog = true },
                    modifier = Modifier
                        .weight(1f)
                        .testTag("paste_key_button")
                ) {
                    Icon(Icons.Default.ContentPaste, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.size(6.dp))
                    Text("Paste Key")
                }
                OutlinedButton(
                    onClick = { showSandboxPeerDialog = true },
                    modifier = Modifier.testTag("add_test_peer_button")
                ) {
                    Icon(Icons.Default.Science, contentDescription = "Add local test peer", modifier = Modifier.size(18.dp))
                }
            }
        }

        // Portable Encrypted Backup & Restore Card (protects keys/contacts/settings across device moves or fresh installs)
        item {
            Card(
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                modifier = Modifier
                    .widthIn(max = 680.dp)
                    .fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "Encrypted Vault Backup & Restore",
                        style = MaterialTheme.typography.titleMedium
                    )
                    Text(
                        text = "In-place APK updates keep all keys & settings automatically. Export a passphrase-locked .cbvault file before switching phones or uninstalling.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = { backupPassphraseMode = "export" },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("export_vault_backup_button")
                        ) {
                            Icon(Icons.Default.Backup, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.size(6.dp))
                            Text("Export Backup")
                        }
                        OutlinedButton(
                            onClick = { backupPassphraseMode = "import" },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("import_vault_backup_button")
                        ) {
                            Icon(Icons.Default.Restore, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.size(6.dp))
                            Text("Restore Backup")
                        }
                    }
                }
            }
        }

        // Saved Contacts Header
        item {
            Row(
                modifier = Modifier
                    .widthIn(max = 680.dp)
                    .fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "Paired Contacts (${contacts.size})",
                    style = MaterialTheme.typography.titleLarge
                )
                Text(
                    text = "AES-256 Encrypted at Rest",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.secondary
                )
            }
        }

        if (contacts.isEmpty()) {
            item {
                Card(
                    shape = RoundedCornerShape(18.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                    modifier = Modifier
                        .widthIn(max = 680.dp)
                        .fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Key,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(36.dp)
                        )
                        Text("No Paired Contacts Yet", style = MaterialTheme.typography.titleMedium)
                        Text(
                            text = "Scan a friend's QR code, paste their CBKEY1 bundle, or add a local test peer to try instant auto-decrypt.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        } else {
            items(contacts, key = { it.id }) { contact ->
                ContactVaultCard(
                    contact = contact,
                    isActive = contact.id == prefs.activeContactId,
                    onSelect = {
                        viewModel.keyboardController.selectContact(contact)
                        viewModel.showFeedback("Active encrypt recipient: ${contact.alias}")
                    },
                    onDelete = { viewModel.deleteContact(contact.id) },
                    modifier = Modifier
                        .widthIn(max = 680.dp)
                        .fillMaxWidth()
                )
            }
        }
    }
}

@Composable
private fun ContactVaultCard(
    contact: VaultContact,
    isActive: Boolean,
    onSelect: () -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier
) {
    Card(
        onClick = onSelect,
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (isActive) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface
        ),
        modifier = modifier
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.secondaryContainer,
                modifier = Modifier.size(44.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Default.VerifiedUser,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.secondary
                    )
                }
            }
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = contact.alias,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (contact.verifiedViaQr) {
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = MaterialTheme.colorScheme.secondary
                        ) {
                            Text(
                                text = "QR",
                                color = MaterialTheme.colorScheme.onSecondary,
                                style = MaterialTheme.typography.labelSmall,
                                modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                            )
                        }
                    }
                    if (contact.isSandboxPeer) {
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = MaterialTheme.colorScheme.tertiaryContainer
                        ) {
                            Text(
                                text = "TEST PEER",
                                color = MaterialTheme.colorScheme.onTertiaryContainer,
                                style = MaterialTheme.typography.labelSmall,
                                modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                            )
                        }
                    }
                }
                Text(
                    text = "Pair Tag #${contact.pairTag} · ${contact.fingerprint}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            IconButton(onClick = onDelete) {
                Icon(
                    imageVector = Icons.Default.DeleteOutline,
                    contentDescription = "Delete contact ${contact.alias}",
                    tint = MaterialTheme.colorScheme.error
                )
            }
        }
    }
}

@Composable
private fun PasteKeyDialog(
    onImport: (String, String?) -> Unit,
    onDismiss: () -> Unit
) {
    var bundle by remember { mutableStateOf("") }
    var alias by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Paste Cboard Public Key") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = bundle,
                    onValueChange = { bundle = it },
                    label = { Text("CBKEY1:... bundle") },
                    minLines = 3,
                    maxLines = 5,
                    modifier = Modifier.testTag("paste_bundle_field")
                )
                OutlinedTextField(
                    value = alias,
                    onValueChange = { alias = it },
                    label = { Text("Contact Alias (optional)") },
                    singleLine = true
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onImport(bundle, alias.ifBlank { null }) },
                modifier = Modifier.testTag("confirm_paste_key_button")
            ) {
                Text("Save to Vault")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}

@Composable
private fun CreateSandboxPeerDialog(
    onCreate: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var alias by remember { mutableStateOf("Alex (Test Peer)") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Create Local Test Peer") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "Generates a real secondary ECDH P-256 identity on-device so you can test single-device E2E encryption and auto-decrypt.",
                    style = MaterialTheme.typography.bodyMedium
                )
                OutlinedTextField(
                    value = alias,
                    onValueChange = { alias = it },
                    label = { Text("Peer Name") },
                    singleLine = true
                )
            }
        },
        confirmButton = {
            Button(onClick = { onCreate(alias) }) {
                Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.size(4.dp))
                Text("Create Peer")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}

@Composable
private fun VaultBackupPassphraseDialog(
    isExport: Boolean,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var passphrase by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(if (isExport) "Encrypt Vault Backup" else "Restore Vault Backup")
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = if (isExport) {
                        "Choose a passphrase (4+ characters) to encrypt your ECDH identity key, paired contacts, personal dictionary, and settings."
                    } else {
                        "Enter the passphrase used when creating your .cbvault backup file."
                    },
                    style = MaterialTheme.typography.bodyMedium
                )
                OutlinedTextField(
                    value = passphrase,
                    onValueChange = { passphrase = it },
                    label = { Text("Backup Passphrase") },
                    singleLine = true,
                    visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                    modifier = Modifier.testTag("vault_backup_passphrase_input")
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(passphrase) },
                enabled = passphrase.length >= 4,
                modifier = Modifier.testTag("confirm_vault_backup_button")
            ) {
                Text(if (isExport) "Choose File & Save" else "Pick .cbvault File")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}
