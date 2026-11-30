package com.example.data

import android.util.Log
import com.example.crypto.DecryptionResult
import com.example.crypto.KeystoreCryptoEngine
import com.example.crypto.ParsedKeyBundle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import java.security.KeyPair
import java.util.UUID

data class VaultContact(
    val id: String,
    val pairTag: String,
    val alias: String,
    val publicKeyBase64: String,
    val fingerprint: String,
    val verifiedViaQr: Boolean,
    val isSandboxPeer: Boolean,
    val createdAt: Long,
    val lastUsedAt: Long
)

data class DictionaryWord(
    val id: Long,
    val word: String,
    val encryptedPreview: String,
    val languageCode: String,
    val frequency: Int,
    val updatedAt: Long
)

class CboardVaultRepository(
    private val db: CboardDatabase,
    val crypto: KeystoreCryptoEngine
) {
    private val keyVaultDao = db.keyVaultDao()
    private val dictionaryDao = db.personalDictionaryDao()

    // Ephemeral in-memory keypairs for local single-device sandbox testing
    private val sandboxPeerKeyPairs = mutableMapOf<String, KeyPair>()

    companion object {
        private const val TAG = "CboardVaultRepo"
    }

    val contacts: Flow<List<VaultContact>> = keyVaultDao.observeContacts().map { entities ->
        entities.mapNotNull { entity ->
            try {
                VaultContact(
                    id = entity.id,
                    pairTag = entity.pairTag,
                    alias = crypto.decryptLocalString(entity.encryptedAlias),
                    publicKeyBase64 = crypto.decryptLocalString(entity.encryptedPublicKey),
                    fingerprint = entity.fingerprint,
                    verifiedViaQr = entity.verifiedViaQr,
                    isSandboxPeer = entity.isSandboxPeer,
                    createdAt = entity.createdAt,
                    lastUsedAt = entity.lastUsedAt
                )
            } catch (e: Exception) {
                Log.e(TAG, "Failed to decrypt vault contact ${entity.id}", e)
                null
            }
        }
    }.flowOn(Dispatchers.IO)

    val dictionaryWords: Flow<List<DictionaryWord>> = dictionaryDao.observeAll().map { entities ->
        entities.mapNotNull { entity ->
            try {
                DictionaryWord(
                    id = entity.id,
                    word = crypto.decryptLocalString(entity.encryptedWord),
                    encryptedPreview = entity.encryptedWord.take(26) + "…",
                    languageCode = entity.languageCode,
                    frequency = entity.frequency,
                    updatedAt = entity.updatedAt
                )
            } catch (e: Exception) {
                Log.e(TAG, "Failed to decrypt dictionary entry ${entity.id}", e)
                null
            }
        }
    }.flowOn(Dispatchers.IO)

    suspend fun addContactFromBundle(
        rawBundle: String,
        customAlias: String? = null,
        verifiedViaQr: Boolean = false
    ): Result<VaultContact> {
        val parsed: ParsedKeyBundle = crypto.extractPublicKeyBundle(rawBundle)
            ?: return Result.failure(IllegalArgumentException("Invalid Cboard public key format. Expected CBKEY1:..."))

        if (parsed.publicKeyBase64 == crypto.getMyPublicKeyBase64()) {
            return Result.failure(IllegalArgumentException("Cannot add your own key as a remote contact."))
        }

        val alias = customAlias?.trim()?.takeIf { it.isNotEmpty() } ?: parsed.displayName
        val pairTag = crypto.computePairTag(parsed.publicKeyBase64)
        val now = System.currentTimeMillis()
        val existing = keyVaultDao.getByPairTag(pairTag)
        val id = existing?.id ?: UUID.randomUUID().toString()

        val entity = KeyVaultContactEntity(
            id = id,
            pairTag = pairTag,
            encryptedAlias = crypto.encryptLocalString(alias),
            encryptedPublicKey = crypto.encryptLocalString(parsed.publicKeyBase64),
            fingerprint = parsed.fingerprint,
            verifiedViaQr = verifiedViaQr || (existing?.verifiedViaQr == true),
            isSandboxPeer = existing?.isSandboxPeer ?: false,
            createdAt = existing?.createdAt ?: now,
            lastUsedAt = now
        )
        keyVaultDao.upsertContact(entity)

        return Result.success(
            VaultContact(
                id = id,
                pairTag = pairTag,
                alias = alias,
                publicKeyBase64 = parsed.publicKeyBase64,
                fingerprint = parsed.fingerprint,
                verifiedViaQr = entity.verifiedViaQr,
                isSandboxPeer = entity.isSandboxPeer,
                createdAt = entity.createdAt,
                lastUsedAt = now
            )
        )
    }

    /**
     * Creates a local ECDH sandbox contact so a user can test single-device E2E
     * encryption and decryption immediately without needing a second physical phone.
     */
    suspend fun createSandboxPeerContact(alias: String): VaultContact {
        val (peerKp, bundle) = crypto.generateLocalPeerBundle(alias)
        val parsed = crypto.parsePublicKeyBundle(bundle)!!
        val pairTag = crypto.computePairTag(parsed.publicKeyBase64)
        val id = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()

        val entity = KeyVaultContactEntity(
            id = id,
            pairTag = pairTag,
            encryptedAlias = crypto.encryptLocalString(alias),
            encryptedPublicKey = crypto.encryptLocalString(parsed.publicKeyBase64),
            fingerprint = parsed.fingerprint,
            verifiedViaQr = false,
            isSandboxPeer = true,
            createdAt = now,
            lastUsedAt = now
        )
        keyVaultDao.upsertContact(entity)
        sandboxPeerKeyPairs[id] = peerKp

        return VaultContact(
            id = id,
            pairTag = pairTag,
            alias = alias,
            publicKeyBase64 = parsed.publicKeyBase64,
            fingerprint = parsed.fingerprint,
            verifiedViaQr = false,
            isSandboxPeer = true,
            createdAt = now,
            lastUsedAt = now
        )
    }

    fun getSandboxPeerKeyPair(contactId: String): KeyPair? = sandboxPeerKeyPairs[contactId]

    suspend fun deleteContact(id: String) {
        sandboxPeerKeyPairs.remove(id)
        keyVaultDao.deleteById(id)
    }

    suspend fun encryptForContact(
        plaintext: String,
        contact: VaultContact,
        mode: EncryptionMode = EncryptionMode.HYPER
    ): String {
        keyVaultDao.touchContact(contact.id, System.currentTimeMillis())
        return if (mode == EncryptionMode.HYPER) {
            crypto.encryptMessageHyper(plaintext, contact.publicKeyBase64)
        } else {
            crypto.encryptMessage(plaintext, contact.publicKeyBase64)
        }
    }

    suspend fun autoDecrypt(rawText: String): DecryptionResult {
        val envelope = crypto.extractCipherEnvelope(rawText)
            ?: return DecryptionResult.Error("No encrypted 🔒CB1 or 🔒CB2 payload detected in text or clipboard.")

        val contactEntity = keyVaultDao.getByPairTag(envelope.pairTag)
            ?: return DecryptionResult.UnknownContact(envelope.pairTag)

        return try {
            val alias = crypto.decryptLocalString(contactEntity.encryptedAlias)
            val peerPub = crypto.decryptLocalString(contactEntity.encryptedPublicKey)
            val plaintext = crypto.decryptMessageWithPeerKey(rawText, peerPub)
            keyVaultDao.touchContact(contactEntity.id, System.currentTimeMillis())
            DecryptionResult.Success(
                plaintext = plaintext,
                contactId = contactEntity.id,
                contactAlias = alias,
                pairTag = envelope.pairTag
            )
        } catch (e: Exception) {
            Log.e(TAG, "Decryption failed", e)
            DecryptionResult.Error("Authentication failed: ciphertext tampered or wrong key.")
        }
    }

    suspend fun learnWord(word: String, languageCode: String) {
        val clean = word.trim()
        if (clean.length < 2 || clean.length > 40) return
        if (!clean.any { it.isLetter() }) return

        val normalized = clean.lowercase()
        val hash = crypto.sha256Hex("$languageCode:$normalized")
        val existing = dictionaryDao.findByHash(hash, languageCode)
        val now = System.currentTimeMillis()
        if (existing != null) {
            dictionaryDao.upsertEntry(
                existing.copy(
                    frequency = existing.frequency + 1,
                    updatedAt = now
                )
            )
        } else {
            dictionaryDao.upsertEntry(
                PersonalDictionaryEntity(
                    wordHash = hash,
                    encryptedWord = crypto.encryptLocalString(clean),
                    languageCode = languageCode,
                    frequency = 1,
                    updatedAt = now
                )
            )
        }
    }

    suspend fun deleteDictionaryWord(id: Long) {
        dictionaryDao.deleteById(id)
    }

    suspend fun wipeAllZeroKnowledgeData() {
        sandboxPeerKeyPairs.clear()
        keyVaultDao.clearAll()
        dictionaryDao.clearAll()
        crypto.rotateIdentityKeyPair()
    }

    suspend fun exportEncryptedBackup(
        passphrase: String,
        prefs: CboardPreferences
    ): String = kotlinx.coroutines.withContext(Dispatchers.IO) {
        val (privB64, pubB64) = crypto.exportIdentityKeyPairB64()
        val contactEntities = keyVaultDao.getAllOnce()
        val wordEntities = dictionaryDao.getAllOnce()

        val contactsArr = org.json.JSONArray()
        for (entity in contactEntities) {
            val alias = runCatching { crypto.decryptLocalString(entity.encryptedAlias) }.getOrNull() ?: continue
            val pub = runCatching { crypto.decryptLocalString(entity.encryptedPublicKey) }.getOrNull() ?: continue
            contactsArr.put(org.json.JSONObject().apply {
                put("id", entity.id)
                put("pairTag", entity.pairTag)
                put("alias", alias)
                put("publicKeyBase64", pub)
                put("fingerprint", entity.fingerprint)
                put("verifiedViaQr", entity.verifiedViaQr)
                put("isSandboxPeer", entity.isSandboxPeer)
                put("createdAt", entity.createdAt)
                put("lastUsedAt", entity.lastUsedAt)
            })
        }

        val wordsArr = org.json.JSONArray()
        for (entity in wordEntities) {
            val word = runCatching { crypto.decryptLocalString(entity.encryptedWord) }.getOrNull() ?: continue
            wordsArr.put(org.json.JSONObject().apply {
                put("word", word)
                put("languageCode", entity.languageCode)
                put("frequency", entity.frequency)
                put("updatedAt", entity.updatedAt)
            })
        }

        val prefsObj = org.json.JSONObject().apply {
            put("themeMode", prefs.themeMode.name)
            put("activeLanguage", prefs.activeLanguage.code)
            put("showNumberRow", prefs.showNumberRow)
            put("hapticFeedback", prefs.hapticFeedback)
            put("gestureTypingEnabled", prefs.gestureTypingEnabled)
            put("autoCorrectEnabled", prefs.autoCorrectEnabled)
            put("autoDecryptClipboard", prefs.autoDecryptClipboard)
            put("encryptionMode", prefs.encryptionMode.code)
            put("activeContactId", prefs.activeContactId ?: org.json.JSONObject.NULL)
            put("myDisplayName", prefs.myDisplayName)
            put("updateManifestUrl", prefs.updateManifestUrl)
            put("clipboardClearSeconds", prefs.clipboardClearSeconds)
            put("lowRamGoMode", prefs.lowRamGoMode)
            put("screenPrivacyLockEnabled", prefs.screenPrivacyLockEnabled)
            put("vaultLockEnabled", prefs.vaultLockEnabled)
            put("autoHideDecryptedPopup", prefs.autoHideDecryptedPopup)
        }

        val payloadJson = org.json.JSONObject().apply {
            put("version", 1)
            put("exportedAt", System.currentTimeMillis())
            put("identityPrivateB64", privB64)
            put("identityPublicB64", pubB64)
            put("prefs", prefsObj)
            put("contacts", contactsArr)
            put("dictionary", wordsArr)
        }.toString()

        crypto.encryptVaultBackup(payloadJson, passphrase)
    }

    suspend fun restoreEncryptedBackup(
        backupText: String,
        passphrase: String,
        prefsRepo: CboardPreferencesRepository
    ): Result<Int> = kotlinx.coroutines.withContext(Dispatchers.IO) {
        try {
            val plain = crypto.decryptVaultBackup(backupText, passphrase)
            val root = org.json.JSONObject(plain)
            val privB64 = root.getString("identityPrivateB64")
            val pubB64 = root.getString("identityPublicB64")

            crypto.restoreIdentityKeyPair(privB64, pubB64)

            val contactsArr = root.optJSONArray("contacts") ?: org.json.JSONArray()
            var restoredContacts = 0
            for (i in 0 until contactsArr.length()) {
                val c = contactsArr.optJSONObject(i) ?: continue
                val id = c.getString("id")
                val alias = c.getString("alias")
                val peerPub = c.getString("publicKeyBase64")
                val pairTag = crypto.computePairTag(peerPub, pubB64)
                val fingerprint = c.optString("fingerprint").ifBlank { crypto.computeFingerprint(peerPub) }
                val entity = KeyVaultContactEntity(
                    id = id,
                    pairTag = pairTag,
                    encryptedAlias = crypto.encryptLocalString(alias),
                    encryptedPublicKey = crypto.encryptLocalString(peerPub),
                    fingerprint = fingerprint,
                    verifiedViaQr = c.optBoolean("verifiedViaQr", false),
                    isSandboxPeer = c.optBoolean("isSandboxPeer", false),
                    createdAt = c.optLong("createdAt", System.currentTimeMillis()),
                    lastUsedAt = c.optLong("lastUsedAt", System.currentTimeMillis())
                )
                keyVaultDao.upsertContact(entity)
                restoredContacts++
            }

            val wordsArr = root.optJSONArray("dictionary") ?: org.json.JSONArray()
            for (i in 0 until wordsArr.length()) {
                val w = wordsArr.optJSONObject(i) ?: continue
                val word = w.getString("word")
                val lang = w.optString("languageCode", "en")
                val freq = w.optInt("frequency", 1)
                val updated = w.optLong("updatedAt", System.currentTimeMillis())
                val hash = crypto.sha256Hex("$lang:${word.trim().lowercase()}")
                val existing = dictionaryDao.findByHash(hash, lang)
                if (existing == null) {
                    dictionaryDao.upsertEntry(
                        PersonalDictionaryEntity(
                            wordHash = hash,
                            encryptedWord = crypto.encryptLocalString(word),
                            languageCode = lang,
                            frequency = freq,
                            updatedAt = updated
                        )
                    )
                }
            }

            root.optJSONObject("prefs")?.let { p ->
                val theme = com.example.ui.theme.CboardThemeMode.entries
                    .firstOrNull { it.name == p.optString("themeMode") }
                    ?: com.example.ui.theme.CboardThemeMode.SYSTEM
                val restoredPrefs = CboardPreferences(
                    themeMode = theme,
                    offlinePrivacyMode = true,
                    activeLanguage = KeyboardLanguage.fromCode(p.optString("activeLanguage")),
                    showNumberRow = p.optBoolean("showNumberRow", false),
                    hapticFeedback = p.optBoolean("hapticFeedback", true),
                    gestureTypingEnabled = p.optBoolean("gestureTypingEnabled", true),
                    autoCorrectEnabled = p.optBoolean("autoCorrectEnabled", true),
                    autoDecryptClipboard = p.optBoolean("autoDecryptClipboard", true),
                    encryptionMode = EncryptionMode.fromCode(p.optString("encryptionMode")),
                    activeContactId = p.optString("activeContactId").takeIf { it.isNotBlank() && it != "null" },
                    myDisplayName = p.optString("myDisplayName", "My Cboard Device"),
                    updateManifestUrl = p.optString("updateManifestUrl", "https://github.com/lburaczewski/cboard"),
                    clipboardClearSeconds = p.optInt("clipboardClearSeconds", 60),
                    lowRamGoMode = p.optBoolean("lowRamGoMode", false),
                    screenPrivacyLockEnabled = p.optBoolean("screenPrivacyLockEnabled", false),
                    vaultLockEnabled = p.optBoolean("vaultLockEnabled", false),
                    autoHideDecryptedPopup = p.optBoolean("autoHideDecryptedPopup", true)
                )
                prefsRepo.applyRestoredPreferences(restoredPrefs)
            }

            Result.success(restoredContacts)
        } catch (e: javax.crypto.AEADBadTagException) {
            Result.failure(IllegalArgumentException("Incorrect backup passphrase or damaged backup file."))
        } catch (e: Exception) {
            Log.e(TAG, "Backup restore failed", e)
            Result.failure(IllegalArgumentException(e.localizedMessage ?: "Failed to restore Cboard Vault backup."))
        }
    }
}
