package com.example.crypto

import android.annotation.TargetApi
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import android.security.KeyPairGeneratorSpec
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import java.io.File
import java.math.BigInteger
import java.nio.charset.StandardCharsets
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Calendar
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.security.auth.x500.X500Principal

data class ParsedKeyBundle(
    val displayName: String,
    val fingerprint: String,
    val publicKeyBase64: String
)

enum class CipherVersion {
    CB1_STANDARD,
    CB2_HYPER
}

data class CipherEnvelope(
    val version: CipherVersion,
    val fullToken: String,
    val pairTag: String,
    val ephPubBase64: String? = null,
    val ivBase64: String,
    val cipherBase64: String
)

sealed interface DecryptionResult {
    data class Success(
        val plaintext: String,
        val contactId: String,
        val contactAlias: String,
        val pairTag: String
    ) : DecryptionResult

    data class UnknownContact(val pairTag: String) : DecryptionResult
    data class Error(val message: String) : DecryptionResult
}

/**
 * Zero-knowledge cryptographic engine backed by AndroidKeyStore AES-256-GCM
 * and ECDH (secp256r1) + HKDF-SHA256 for single-handshake forever E2E messaging.
 */
class KeystoreCryptoEngine(private val context: Context) {

    private val secureRandom = SecureRandom()
    private val identityFile = File(context.filesDir, "cboard_identity_v1.enc")
    private val legacyWrappedKeyFile = File(context.filesDir, "cboard_master_v1.wrap")
    private var cachedKeyPair: KeyPair? = null

    companion object {
        private const val TAG = "KeystoreCrypto"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val MASTER_KEY_ALIAS = "cboard_master_aes256"
        private const val LEGACY_RSA_ALIAS = "cboard_master_rsa_v1"
        private const val AES_GCM_TRANSFORM = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128
        private const val GCM_IV_BYTES = 12
        private const val KEY_BUNDLE_PREFIX = "CBKEY1:"
        private val KEY_BUNDLE_REGEX = Regex("CBKEY1:[A-Za-z0-9_-]+:[A-Za-z0-9]+:[A-Za-z0-9_-]+")
        private const val CIPHER_PREFIX = "🔒CB1:"
        private val CIPHER_REGEX = Regex("🔒CB1:([0-9a-fA-F]{8}):([A-Za-z0-9_-]+):([A-Za-z0-9_-]+)")
        private const val CIPHER_PREFIX_HYPER = "🔒CB2:"
        private val CIPHER_REGEX_HYPER = Regex("🔒CB2:([0-9a-fA-F]{8}):([A-Za-z0-9_-]+):([A-Za-z0-9_-]+):([A-Za-z0-9_-]+)")
        private val HKDF_INFO = "cboard-e2e-aes256-gcm-v1".toByteArray(StandardCharsets.UTF_8)
        private val HKDF_HYPER_CHACHA_INFO = "cboard-hyper-chacha-v2".toByteArray(StandardCharsets.UTF_8)
        private val HKDF_HYPER_MAC_INFO = "cboard-hyper-mac-v2".toByteArray(StandardCharsets.UTF_8)
        private val HKDF_HYPER_AES_INFO = "cboard-hyper-aes-v2".toByteArray(StandardCharsets.UTF_8)
    }

    private fun getOrCreateMasterKey(): SecretKey {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try {
                getOrCreateMasterKeyApi23()
            } catch (e: Exception) {
                Log.w(TAG, "AndroidKeyStore AES unavailable; using sandboxed key", e)
                getOrCreateSandboxedAesFallbackKey()
            }
        } else {
            getOrCreateLegacyMasterKeyApi21()
        }
    }

    @TargetApi(Build.VERSION_CODES.M)
    private fun getOrCreateMasterKeyApi23(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = keyStore.getKey(MASTER_KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing

        val keyGen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            MASTER_KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .build()
        keyGen.init(spec)
        return keyGen.generateKey()
    }

    @Suppress("DEPRECATION")
    private fun getOrCreateLegacyMasterKeyApi21(): SecretKey {
        return try {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            if (!keyStore.containsAlias(LEGACY_RSA_ALIAS)) {
                val start = Calendar.getInstance()
                val end = Calendar.getInstance().apply { add(Calendar.YEAR, 25) }
                val spec = KeyPairGeneratorSpec.Builder(context)
                    .setAlias(LEGACY_RSA_ALIAS)
                    .setSubject(X500Principal("CN=CboardLocalKey"))
                    .setSerialNumber(BigInteger.ONE)
                    .setStartDate(start.time)
                    .setEndDate(end.time)
                    .build()
                val kpg = KeyPairGenerator.getInstance("RSA", ANDROID_KEYSTORE)
                kpg.initialize(spec)
                kpg.generateKeyPair()
            }
            val entry = keyStore.getEntry(LEGACY_RSA_ALIAS, null) as KeyStore.PrivateKeyEntry
            if (legacyWrappedKeyFile.exists()) {
                val wrapped = legacyWrappedKeyFile.readBytes()
                val cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding")
                cipher.init(Cipher.DECRYPT_MODE, entry.privateKey)
                val raw = cipher.doFinal(wrapped)
                SecretKeySpec(raw, "AES")
            } else {
                val raw = ByteArray(32).also { secureRandom.nextBytes(it) }
                val cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding")
                cipher.init(Cipher.ENCRYPT_MODE, entry.certificate.publicKey)
                legacyWrappedKeyFile.writeBytes(cipher.doFinal(raw))
                SecretKeySpec(raw, "AES")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Legacy Keystore RSA unavailable on API 21-22; using sandboxed key", e)
            getOrCreateSandboxedAesFallbackKey()
        }
    }

    private fun getOrCreateSandboxedAesFallbackKey(): SecretKey {
        val fallbackFile = File(context.filesDir, "cboard_master_v1.bin")
        val raw = if (fallbackFile.exists()) {
            fallbackFile.readBytes()
        } else {
            ByteArray(32).also {
                secureRandom.nextBytes(it)
                fallbackFile.writeBytes(it)
            }
        }
        return SecretKeySpec(raw, "AES")
    }

    fun encryptLocalString(plaintext: String): String {
        val masterKey = getOrCreateMasterKey()
        val cipher = Cipher.getInstance(AES_GCM_TRANSFORM)
        val iv: ByteArray
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && masterKey !is SecretKeySpec) {
            cipher.init(Cipher.ENCRYPT_MODE, masterKey)
            iv = cipher.iv
        } else {
            iv = ByteArray(GCM_IV_BYTES).also { secureRandom.nextBytes(it) }
            cipher.init(Cipher.ENCRYPT_MODE, masterKey, GCMParameterSpec(GCM_TAG_BITS, iv))
        }
        val ciphertext = cipher.doFinal(plaintext.toByteArray(StandardCharsets.UTF_8))
        return "${b64UrlEncode(iv)}:${b64UrlEncode(ciphertext)}"
    }

    fun decryptLocalString(sealed: String): String {
        val parts = sealed.split(":")
        require(parts.size == 2) { "Malformed sealed payload" }
        val iv = b64UrlDecode(parts[0])
        val ciphertext = b64UrlDecode(parts[1])
        val masterKey = getOrCreateMasterKey()
        val cipher = Cipher.getInstance(AES_GCM_TRANSFORM)
        cipher.init(Cipher.DECRYPT_MODE, masterKey, GCMParameterSpec(GCM_TAG_BITS, iv))
        val plain = cipher.doFinal(ciphertext)
        return String(plain, StandardCharsets.UTF_8)
    }

    @Synchronized
    fun getOrCreateIdentityKeyPair(): KeyPair {
        cachedKeyPair?.let { return it }

        if (identityFile.exists()) {
            val sealed = identityFile.readText(StandardCharsets.UTF_8).trim()
            if (sealed.isNotEmpty()) {
                try {
                    val decrypted = decryptLocalString(sealed)
                    val parts = decrypted.split("|")
                    if (parts.size == 2) {
                        val privBytes = b64UrlDecode(parts[0])
                        val pubBytes = b64UrlDecode(parts[1])
                        val kf = KeyFactory.getInstance("EC")
                        val priv = kf.generatePrivate(PKCS8EncodedKeySpec(privBytes))
                        val pub = kf.generatePublic(X509EncodedKeySpec(pubBytes))
                        return KeyPair(pub, priv).also { cachedKeyPair = it }
                    }
                } catch (e: Exception) {
                    // Never overwrite an existing non-empty identity keypair on transient KeyStore errors
                    Log.e(TAG, "Failed to unlock existing identity keypair", e)
                    throw IllegalStateException("Key Vault identity is temporarily locked; unlock device and retry.", e)
                }
            }
        }

        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"), secureRandom)
        val kp = kpg.generateKeyPair()
        writeIdentityFileAtomic(kp)
        cachedKeyPair = kp
        return kp
    }

    private fun writeIdentityFileAtomic(kp: KeyPair) {
        val serialized = "${b64UrlEncode(kp.private.encoded)}|${b64UrlEncode(kp.public.encoded)}"
        val encrypted = encryptLocalString(serialized)
        val tmp = File(context.filesDir, "cboard_identity_v1.enc.tmp")
        tmp.writeText(encrypted, StandardCharsets.UTF_8)
        if (!tmp.renameTo(identityFile)) {
            identityFile.writeText(encrypted, StandardCharsets.UTF_8)
            tmp.delete()
        }
    }

    @Synchronized
    fun exportIdentityKeyPairB64(): Pair<String, String> {
        val kp = getOrCreateIdentityKeyPair()
        return b64UrlEncode(kp.private.encoded) to b64UrlEncode(kp.public.encoded)
    }

    @Synchronized
    fun restoreIdentityKeyPair(privB64: String, pubB64: String): KeyPair {
        val kf = KeyFactory.getInstance("EC")
        val priv = kf.generatePrivate(PKCS8EncodedKeySpec(b64UrlDecode(privB64)))
        val pub = kf.generatePublic(X509EncodedKeySpec(b64UrlDecode(pubB64)))
        val kp = KeyPair(pub, priv)
        writeIdentityFileAtomic(kp)
        cachedKeyPair = kp
        return kp
    }

    @Synchronized
    fun rotateIdentityKeyPair(): KeyPair {
        if (identityFile.exists()) identityFile.delete()
        cachedKeyPair = null
        return getOrCreateIdentityKeyPair()
    }

    fun getMyPublicKeyBase64(): String {
        return b64UrlEncode(getOrCreateIdentityKeyPair().public.encoded)
    }

    fun getMyFingerprint(): String {
        return computeFingerprint(getMyPublicKeyBase64())
    }

    fun computeFingerprint(publicKeyBase64: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(b64UrlDecode(publicKeyBase64))
        return digest.take(6).joinToString("") { "%02X".format(it) }
            .chunked(4).joinToString("-")
    }

    fun getMyPublicKeyBundle(displayName: String): String {
        val cleanName = displayName.trim().ifBlank { "Cboard User" }.take(32)
        val nameB64 = b64UrlEncode(cleanName.toByteArray(StandardCharsets.UTF_8))
        val pubB64 = getMyPublicKeyBase64()
        val fp = computeFingerprint(pubB64).replace("-", "")
        return "$KEY_BUNDLE_PREFIX$nameB64:$fp:$pubB64"
    }

    fun extractPublicKeyBundle(raw: String): ParsedKeyBundle? {
        val match = KEY_BUNDLE_REGEX.find(raw) ?: return null
        return parsePublicKeyBundle(match.value)
    }

    fun parsePublicKeyBundle(raw: String): ParsedKeyBundle? {
        return try {
            val trimmed = raw.trim()
            if (!trimmed.startsWith(KEY_BUNDLE_PREFIX)) return null
            val body = trimmed.removePrefix(KEY_BUNDLE_PREFIX)
            val parts = body.split(":")
            if (parts.size != 3) return null
            val name = String(b64UrlDecode(parts[0]), StandardCharsets.UTF_8)
            val pubB64 = parts[2]
            // Validate EC public key structure
            decodeEcPublicKey(pubB64)
            val fp = computeFingerprint(pubB64)
            ParsedKeyBundle(
                displayName = name,
                fingerprint = fp,
                publicKeyBase64 = pubB64
            )
        } catch (e: Exception) {
            Log.w(TAG, "Invalid public key bundle", e)
            null
        }
    }

    /**
     * Generates a real ephemeral ECDH P-256 keypair for local testing or external simulation.
     */
    fun generateLocalPeerBundle(alias: String): Pair<KeyPair, String> {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"), secureRandom)
        val kp = kpg.generateKeyPair()
        val pubB64 = b64UrlEncode(kp.public.encoded)
        val fp = computeFingerprint(pubB64).replace("-", "")
        val nameB64 = b64UrlEncode(alias.toByteArray(StandardCharsets.UTF_8))
        return kp to "$KEY_BUNDLE_PREFIX$nameB64:$fp:$pubB64"
    }

    /**
     * Deterministic 8-hex-char tag shared symmetrically by both Alice and Bob.
     * Reveals zero identity metadata to third parties.
     */
    fun computePairTag(peerPublicKeyBase64: String, myPublicKeyBase64: String = getMyPublicKeyBase64()): String {
        val ordered = if (myPublicKeyBase64 <= peerPublicKeyBase64) {
            "$myPublicKeyBase64:$peerPublicKeyBase64"
        } else {
            "$peerPublicKeyBase64:$myPublicKeyBase64"
        }
        val hash = MessageDigest.getInstance("SHA-256")
            .digest(ordered.toByteArray(StandardCharsets.UTF_8))
        return hash.take(4).joinToString("") { "%02x".format(it) }
    }

    private fun decodeEcPublicKey(pubBase64: String): PublicKey {
        val bytes = b64UrlDecode(pubBase64)
        val kf = KeyFactory.getInstance("EC")
        return kf.generatePublic(X509EncodedKeySpec(bytes))
    }

    private fun deriveSharedAes256Key(
        myPrivateKey: PrivateKey,
        myPublicKeyBase64: String,
        peerPublicKeyBase64: String
    ): SecretKeySpec {
        val peerPublicKey = decodeEcPublicKey(peerPublicKeyBase64)
        val agreement = KeyAgreement.getInstance("ECDH")
        agreement.init(myPrivateKey)
        agreement.doPhase(peerPublicKey, true)
        val rawSharedSecret = agreement.generateSecret()

        // Symmetric salt derived from sorted public keys
        val saltInput = if (myPublicKeyBase64 <= peerPublicKeyBase64) {
            "$myPublicKeyBase64|$peerPublicKeyBase64"
        } else {
            "$peerPublicKeyBase64|$myPublicKeyBase64"
        }
        val salt = MessageDigest.getInstance("SHA-256")
            .digest(saltInput.toByteArray(StandardCharsets.UTF_8))

        // HKDF-Extract (HMAC-SHA256)
        val extractMac = Mac.getInstance("HmacSHA256")
        extractMac.init(SecretKeySpec(salt, "HmacSHA256"))
        val prk = extractMac.doFinal(rawSharedSecret)

        // HKDF-Expand (32 bytes = AES-256)
        val expandMac = Mac.getInstance("HmacSHA256")
        expandMac.init(SecretKeySpec(prk, "HmacSHA256"))
        expandMac.update(HKDF_INFO)
        expandMac.update(0x01.toByte())
        val okm = expandMac.doFinal().copyOf(32)

        return SecretKeySpec(okm, "AES")
    }

    // --- RFC 8439 ChaCha20 Pure-Kotlin Implementation (API 24+ Universal) ---
    private object ChaCha20Engine {
        private val SIGMA = intArrayOf(
            0x61707865, 0x3320646e, 0x79622d32, 0x6b206574 // "expand 32-byte k"
        )

        private fun quarterRound(state: IntArray, a: Int, b: Int, c: Int, d: Int) {
            state[a] += state[b]; state[d] = (state[d] xor state[a]).rotateLeft(16)
            state[c] += state[d]; state[b] = (state[b] xor state[c]).rotateLeft(12)
            state[a] += state[b]; state[d] = (state[d] xor state[a]).rotateLeft(8)
            state[c] += state[d]; state[b] = (state[b] xor state[c]).rotateLeft(7)
        }

        private fun chachaBlock(key: ByteArray, nonce: ByteArray, counter: Int): ByteArray {
            val state = IntArray(16)
            state[0] = SIGMA[0]
            state[1] = SIGMA[1]
            state[2] = SIGMA[2]
            state[3] = SIGMA[3]
            for (i in 0 until 8) {
                val offset = i * 4
                state[4 + i] = (key[offset].toInt() and 0xFF) or
                        ((key[offset + 1].toInt() and 0xFF) shl 8) or
                        ((key[offset + 2].toInt() and 0xFF) shl 16) or
                        ((key[offset + 3].toInt() and 0xFF) shl 24)
            }
            state[12] = counter
            for (i in 0 until 3) {
                val offset = i * 4
                state[13 + i] = (nonce[offset].toInt() and 0xFF) or
                        ((nonce[offset + 1].toInt() and 0xFF) shl 8) or
                        ((nonce[offset + 2].toInt() and 0xFF) shl 16) or
                        ((nonce[offset + 3].toInt() and 0xFF) shl 24)
            }

            val working = state.clone()
            for (i in 0 until 10) {
                quarterRound(working, 0, 4, 8, 12)
                quarterRound(working, 1, 5, 9, 13)
                quarterRound(working, 2, 6, 10, 14)
                quarterRound(working, 3, 7, 11, 15)
                quarterRound(working, 0, 5, 10, 15)
                quarterRound(working, 1, 6, 11, 12)
                quarterRound(working, 2, 7, 8, 13)
                quarterRound(working, 3, 4, 9, 14)
            }

            val output = ByteArray(64)
            for (i in 0 until 16) {
                val value = working[i] + state[i]
                val offset = i * 4
                output[offset] = (value and 0xFF).toByte()
                output[offset + 1] = ((value ushr 8) and 0xFF).toByte()
                output[offset + 2] = ((value ushr 16) and 0xFF).toByte()
                output[offset + 3] = ((value ushr 24) and 0xFF).toByte()
            }
            return output
        }

        fun process(input: ByteArray, key: ByteArray, nonce: ByteArray, initialCounter: Int = 1): ByteArray {
            require(key.size == 32) { "ChaCha20 key must be 32 bytes" }
            require(nonce.size == 12) { "ChaCha20 nonce must be 12 bytes" }
            val output = ByteArray(input.size)
            var counter = initialCounter
            var offset = 0
            while (offset < input.size) {
                val keyStream = chachaBlock(key, nonce, counter)
                val take = minOf(64, input.size - offset)
                for (i in 0 until take) {
                    output[offset + i] = (input[offset + i].toInt() xor keyStream[i].toInt()).toByte()
                }
                offset += take
                counter++
            }
            return output
        }
    }

    private fun padPlaintextTo64ByteBuckets(plaintextBytes: ByteArray): ByteArray {
        val len = plaintextBytes.size
        val rawSize = 4 + len
        val paddedSize = if (rawSize % 64 == 0) rawSize else ((rawSize / 64) + 1) * 64
        val result = ByteArray(paddedSize)
        result[0] = ((len ushr 24) and 0xFF).toByte()
        result[1] = ((len ushr 16) and 0xFF).toByte()
        result[2] = ((len ushr 8) and 0xFF).toByte()
        result[3] = (len and 0xFF).toByte()
        System.arraycopy(plaintextBytes, 0, result, 4, len)
        val paddingBytes = paddedSize - rawSize
        if (paddingBytes > 0) {
            val rand = ByteArray(paddingBytes)
            secureRandom.nextBytes(rand)
            System.arraycopy(rand, 0, result, 4 + len, paddingBytes)
        }
        return result
    }

    private fun unpadPlaintextFrom64ByteBuckets(paddedBytes: ByteArray): ByteArray {
        require(paddedBytes.size >= 4) { "Malformed padded frame" }
        val len = ((paddedBytes[0].toInt() and 0xFF) shl 24) or
                ((paddedBytes[1].toInt() and 0xFF) shl 16) or
                ((paddedBytes[2].toInt() and 0xFF) shl 8) or
                (paddedBytes[3].toInt() and 0xFF)
        require(len >= 0 && len <= paddedBytes.size - 4) { "Corrupted padding length header" }
        val out = ByteArray(len)
        System.arraycopy(paddedBytes, 4, out, 0, len)
        return out
    }

    private data class HyperKeys(
        val chachaKey: ByteArray,
        val chachaNonce: ByteArray,
        val innerMacKey: ByteArray,
        val outerAesKey: SecretKeySpec
    )

    private fun deriveHyperKeys(
        ephemeralSharedSecret: ByteArray,
        staticSharedSecret: ByteArray,
        pairTag: String,
        ephPubBase64: String
    ): HyperKeys {
        val combinedSecret = ByteArray(ephemeralSharedSecret.size + staticSharedSecret.size)
        System.arraycopy(ephemeralSharedSecret, 0, combinedSecret, 0, ephemeralSharedSecret.size)
        System.arraycopy(staticSharedSecret, 0, combinedSecret, ephemeralSharedSecret.size, staticSharedSecret.size)

        val saltInput = "$pairTag|$ephPubBase64|cboard-hyper-v2".toByteArray(StandardCharsets.UTF_8)
        val salt = MessageDigest.getInstance("SHA-256").digest(saltInput)

        // HKDF-Extract (HMAC-SHA512)
        val extractMac = Mac.getInstance("HmacSHA512")
        extractMac.init(SecretKeySpec(salt, "HmacSHA512"))
        val prk = extractMac.doFinal(combinedSecret)

        // Expand ChaCha20 key (32 bytes) + nonce (12 bytes)
        val mac1 = Mac.getInstance("HmacSHA512").apply {
            init(SecretKeySpec(prk, "HmacSHA512"))
            update(HKDF_HYPER_CHACHA_INFO)
            update(0x01.toByte())
        }
        val okm1 = mac1.doFinal()
        val chachaKey = okm1.copyOf(32)
        val chachaNonce = okm1.copyOfRange(32, 44)

        // Expand Inner MAC key (32 bytes)
        val mac2 = Mac.getInstance("HmacSHA512").apply {
            init(SecretKeySpec(prk, "HmacSHA512"))
            update(HKDF_HYPER_MAC_INFO)
            update(0x01.toByte())
        }
        val innerMacKey = mac2.doFinal().copyOf(32)

        // Expand Outer AES key (32 bytes)
        val mac3 = Mac.getInstance("HmacSHA512").apply {
            init(SecretKeySpec(prk, "HmacSHA512"))
            update(HKDF_HYPER_AES_INFO)
            update(0x01.toByte())
        }
        val outerAesKey = SecretKeySpec(mac3.doFinal().copyOf(32), "AES")

        return HyperKeys(
            chachaKey = chachaKey,
            chachaNonce = chachaNonce,
            innerMacKey = innerMacKey,
            outerAesKey = outerAesKey
        )
    }

    fun encryptMessage(plaintext: String, peerPublicKeyBase64: String): String {
        val myKp = getOrCreateIdentityKeyPair()
        val myPubB64 = b64UrlEncode(myKp.public.encoded)
        return encryptMessageWithKeyPair(plaintext, myKp, myPubB64, peerPublicKeyBase64)
    }

    fun encryptMessageWithKeyPair(
        plaintext: String,
        senderKeyPair: KeyPair,
        senderPublicKeyBase64: String,
        recipientPublicKeyBase64: String
    ): String {
        val aesKey = deriveSharedAes256Key(
            senderKeyPair.private,
            senderPublicKeyBase64,
            recipientPublicKeyBase64
        )
        val iv = ByteArray(GCM_IV_BYTES).also { secureRandom.nextBytes(it) }
        val cipher = Cipher.getInstance(AES_GCM_TRANSFORM)
        cipher.init(Cipher.ENCRYPT_MODE, aesKey, GCMParameterSpec(GCM_TAG_BITS, iv))
        val pairTag = computePairTag(recipientPublicKeyBase64, senderPublicKeyBase64)
        // Bind pairTag as AAD so envelope tampering fails authentication
        cipher.updateAAD(pairTag.toByteArray(StandardCharsets.UTF_8))
        val ciphertext = cipher.doFinal(plaintext.toByteArray(StandardCharsets.UTF_8))
        return "$CIPHER_PREFIX$pairTag:${b64UrlEncode(iv)}:${b64UrlEncode(ciphertext)}"
    }

    fun encryptMessageHyper(plaintext: String, peerPublicKeyBase64: String): String {
        val myKp = getOrCreateIdentityKeyPair()
        val myPubB64 = b64UrlEncode(myKp.public.encoded)
        return encryptMessageHyperWithKeyPair(plaintext, myKp, myPubB64, peerPublicKeyBase64)
    }

    fun encryptMessageHyperWithKeyPair(
        plaintext: String,
        senderKeyPair: KeyPair,
        senderPublicKeyBase64: String,
        recipientPublicKeyBase64: String
    ): String {
        // 1. Fresh ephemeral EC keypair for forward secrecy per message
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"), secureRandom)
        val ephemeralKeyPair = kpg.generateKeyPair()
        val ephPubB64 = b64UrlEncode(ephemeralKeyPair.public.encoded)
        val peerPublicKey = decodeEcPublicKey(recipientPublicKeyBase64)

        // 2. Hybrid Dual ECDH: Ephemeral secret + Static secret
        val agreeEph = KeyAgreement.getInstance("ECDH").apply {
            init(ephemeralKeyPair.private)
            doPhase(peerPublicKey, true)
        }
        val ephSecret = agreeEph.generateSecret()

        val agreeStat = KeyAgreement.getInstance("ECDH").apply {
            init(senderKeyPair.private)
            doPhase(peerPublicKey, true)
        }
        val statSecret = agreeStat.generateSecret()

        val pairTag = computePairTag(recipientPublicKeyBase64, senderPublicKeyBase64)
        val keys = deriveHyperKeys(ephSecret, statSecret, pairTag, ephPubB64)

        // 3. Length-bucket padding (64-byte blocks) to defeat length fingerprinting
        val padded = padPlaintextTo64ByteBuckets(plaintext.toByteArray(StandardCharsets.UTF_8))

        // 4. Layer 1 (Inner): RFC 8439 ChaCha20 stream cipher + HMAC-SHA512
        val innerCiphertext = ChaCha20Engine.process(padded, keys.chachaKey, keys.chachaNonce)
        val innerMac = Mac.getInstance("HmacSHA512").apply {
            init(SecretKeySpec(keys.innerMacKey, "HmacSHA512"))
        }
        innerMac.update(innerCiphertext)
        val macTag = innerMac.doFinal() // 64 bytes
        val innerBundle = ByteArray(innerCiphertext.size + macTag.size)
        System.arraycopy(innerCiphertext, 0, innerBundle, 0, innerCiphertext.size)
        System.arraycopy(macTag, 0, innerBundle, innerCiphertext.size, macTag.size)

        // 5. Layer 2 (Outer): AES-256-GCM authenticated with AAD binding
        val outerIv = ByteArray(GCM_IV_BYTES).also { secureRandom.nextBytes(it) }
        val outerCipher = Cipher.getInstance(AES_GCM_TRANSFORM)
        outerCipher.init(Cipher.ENCRYPT_MODE, keys.outerAesKey, GCMParameterSpec(GCM_TAG_BITS, outerIv))
        val aad = "$CIPHER_PREFIX_HYPER$pairTag:$ephPubB64".toByteArray(StandardCharsets.UTF_8)
        outerCipher.updateAAD(aad)
        val outerCiphertext = outerCipher.doFinal(innerBundle)

        return "$CIPHER_PREFIX_HYPER$pairTag:$ephPubB64:${b64UrlEncode(outerIv)}:${b64UrlEncode(outerCiphertext)}"
    }

    fun extractCipherEnvelope(text: String): CipherEnvelope? {
        val hyperMatch = CIPHER_REGEX_HYPER.find(text)
        if (hyperMatch != null) {
            return CipherEnvelope(
                version = CipherVersion.CB2_HYPER,
                fullToken = hyperMatch.value,
                pairTag = hyperMatch.groupValues[1].lowercase(),
                ephPubBase64 = hyperMatch.groupValues[2],
                ivBase64 = hyperMatch.groupValues[3],
                cipherBase64 = hyperMatch.groupValues[4]
            )
        }
        val stdMatch = CIPHER_REGEX.find(text) ?: return null
        return CipherEnvelope(
            version = CipherVersion.CB1_STANDARD,
            fullToken = stdMatch.value,
            pairTag = stdMatch.groupValues[1].lowercase(),
            ephPubBase64 = null,
            ivBase64 = stdMatch.groupValues[2],
            cipherBase64 = stdMatch.groupValues[3]
        )
    }

    fun decryptMessageWithPeerKey(
        rawText: String,
        peerPublicKeyBase64: String
    ): String {
        val envelope = extractCipherEnvelope(rawText)
            ?: throw IllegalArgumentException("No Cboard encrypted payload found.")
        val myKp = getOrCreateIdentityKeyPair()
        return decryptMessageWithKeyPair(rawText, myKp, peerPublicKeyBase64)
    }

    fun decryptMessageWithKeyPair(
        rawText: String,
        recipientKeyPair: KeyPair,
        senderStaticPublicKeyBase64: String
    ): String {
        val envelope = extractCipherEnvelope(rawText)
            ?: throw IllegalArgumentException("No Cboard encrypted payload found.")
        return when (envelope.version) {
            CipherVersion.CB1_STANDARD -> {
                val myPubB64 = b64UrlEncode(recipientKeyPair.public.encoded)
                val aesKey = deriveSharedAes256Key(recipientKeyPair.private, myPubB64, senderStaticPublicKeyBase64)
                val iv = b64UrlDecode(envelope.ivBase64)
                val cipherBytes = b64UrlDecode(envelope.cipherBase64)
                val cipher = Cipher.getInstance(AES_GCM_TRANSFORM)
                cipher.init(Cipher.DECRYPT_MODE, aesKey, GCMParameterSpec(GCM_TAG_BITS, iv))
                cipher.updateAAD(envelope.pairTag.toByteArray(StandardCharsets.UTF_8))
                val plainBytes = cipher.doFinal(cipherBytes)
                String(plainBytes, StandardCharsets.UTF_8)
            }
            CipherVersion.CB2_HYPER -> {
                decryptMessageHyperWithKeyPair(envelope, recipientKeyPair, senderStaticPublicKeyBase64)
            }
        }
    }

    fun decryptMessageHyperWithKeyPair(
        envelope: CipherEnvelope,
        recipientKeyPair: KeyPair,
        senderStaticPublicKeyBase64: String
    ): String {
        val ephPubB64 = envelope.ephPubBase64
            ?: throw IllegalArgumentException("Missing ephemeral public key in Hyper Encrypt envelope.")
        val peerStaticPublicKey = decodeEcPublicKey(senderStaticPublicKeyBase64)
        val ephemeralPublicKey = decodeEcPublicKey(ephPubB64)

        // 1. Recompute hybrid dual secrets
        val agreeEph = KeyAgreement.getInstance("ECDH").apply {
            init(recipientKeyPair.private)
            doPhase(ephemeralPublicKey, true)
        }
        val ephSecret = agreeEph.generateSecret()

        val agreeStat = KeyAgreement.getInstance("ECDH").apply {
            init(recipientKeyPair.private)
            doPhase(peerStaticPublicKey, true)
        }
        val statSecret = agreeStat.generateSecret()

        val keys = deriveHyperKeys(ephSecret, statSecret, envelope.pairTag, ephPubB64)

        // 2. Decrypt Layer 2 (Outer AES-256-GCM)
        val outerIv = b64UrlDecode(envelope.ivBase64)
        val outerCipherBytes = b64UrlDecode(envelope.cipherBase64)
        val outerCipher = Cipher.getInstance(AES_GCM_TRANSFORM)
        outerCipher.init(Cipher.DECRYPT_MODE, keys.outerAesKey, GCMParameterSpec(GCM_TAG_BITS, outerIv))
        val aad = "$CIPHER_PREFIX_HYPER${envelope.pairTag}:$ephPubB64".toByteArray(StandardCharsets.UTF_8)
        outerCipher.updateAAD(aad)
        val innerBundle = outerCipher.doFinal(outerCipherBytes)

        require(innerBundle.size >= 64 + 4) { "Malformed Hyper Encrypt inner bundle." }
        val macTag = innerBundle.copyOfRange(innerBundle.size - 64, innerBundle.size)
        val innerCiphertext = innerBundle.copyOfRange(0, innerBundle.size - 64)

        // 3. Verify Layer 1 HMAC-SHA512
        val innerMac = Mac.getInstance("HmacSHA512").apply {
            init(SecretKeySpec(keys.innerMacKey, "HmacSHA512"))
        }
        innerMac.update(innerCiphertext)
        val expectedMac = innerMac.doFinal()
        if (!MessageDigest.isEqual(expectedMac, macTag)) {
            throw SecurityException("Hyper Encrypt inner HMAC authentication failed: payload tampered.")
        }

        // 4. Decrypt Layer 1 (ChaCha20)
        val padded = ChaCha20Engine.process(innerCiphertext, keys.chachaKey, keys.chachaNonce)

        // 5. Unpad length header
        val plainBytes = unpadPlaintextFrom64ByteBuckets(padded)
        return String(plainBytes, StandardCharsets.UTF_8)
    }

    fun sha256Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(input.toByteArray(StandardCharsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun generateQrBitmap(content: String, sizePx: Int = 512): Bitmap {
        val hints = mapOf(
            EncodeHintType.MARGIN to 1
        )
        val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx, hints)
        val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        for (x in 0 until sizePx) {
            for (y in 0 until sizePx) {
                bmp.setPixel(x, y, if (matrix[x, y]) Color.BLACK else Color.WHITE)
            }
        }
        return bmp
    }

    fun encryptVaultBackup(plainJson: String, passphrase: String): String {
        require(passphrase.length >= 4) { "Backup passphrase must be at least 4 characters." }
        val salt = ByteArray(16).also { secureRandom.nextBytes(it) }
        val iterations = 100_000
        val aesKey = deriveBackupKey(passphrase, salt, iterations)
        val iv = ByteArray(GCM_IV_BYTES).also { secureRandom.nextBytes(it) }
        val cipher = Cipher.getInstance(AES_GCM_TRANSFORM)
        cipher.init(Cipher.ENCRYPT_MODE, aesKey, GCMParameterSpec(GCM_TAG_BITS, iv))
        cipher.updateAAD("CBBACKUP1".toByteArray(StandardCharsets.UTF_8))
        val ct = cipher.doFinal(plainJson.toByteArray(StandardCharsets.UTF_8))
        return org.json.JSONObject().apply {
            put("format", "CBBACKUP1")
            put("kdf", "pbkdf2-hmac-sha256")
            put("iterations", iterations)
            put("salt", b64UrlEncode(salt))
            put("iv", b64UrlEncode(iv))
            put("ct", b64UrlEncode(ct))
        }.toString(2)
    }

    fun decryptVaultBackup(backupText: String, passphrase: String): String {
        val obj = org.json.JSONObject(backupText.trim())
        require(obj.optString("format") == "CBBACKUP1") { "Unrecognized Cboard backup file." }
        val iterations = obj.optInt("iterations", 100_000).coerceIn(10_000, 500_000)
        val salt = b64UrlDecode(obj.getString("salt"))
        val iv = b64UrlDecode(obj.getString("iv"))
        val ct = b64UrlDecode(obj.getString("ct"))
        val aesKey = deriveBackupKey(passphrase, salt, iterations)
        val cipher = Cipher.getInstance(AES_GCM_TRANSFORM)
        cipher.init(Cipher.DECRYPT_MODE, aesKey, GCMParameterSpec(GCM_TAG_BITS, iv))
        cipher.updateAAD("CBBACKUP1".toByteArray(StandardCharsets.UTF_8))
        val plain = cipher.doFinal(ct)
        return String(plain, StandardCharsets.UTF_8)
    }

    private fun deriveBackupKey(passphrase: String, salt: ByteArray, iterations: Int): SecretKeySpec {
        // Pure PBKDF2-HMAC-SHA256 using HmacSHA256 so Android 7.0 (API 24+) and all JVMs work identically
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(passphrase.toByteArray(StandardCharsets.UTF_8), "HmacSHA256"))
        val u = ByteArray(32)
        val t = ByteArray(32)
        mac.update(salt)
        mac.update(byteArrayOf(0, 0, 0, 1))
        mac.doFinal(u, 0)
        System.arraycopy(u, 0, t, 0, 32)
        for (i in 2..iterations) {
            mac.update(u)
            mac.doFinal(u, 0)
            for (j in 0 until 32) {
                t[j] = (t[j].toInt() xor u[j].toInt()).toByte()
            }
        }
        return SecretKeySpec(t, "AES")
    }

    private fun b64UrlEncode(bytes: ByteArray): String {
        return Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

    private fun b64UrlDecode(encoded: String): ByteArray {
        return Base64.decode(encoded, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }
}
