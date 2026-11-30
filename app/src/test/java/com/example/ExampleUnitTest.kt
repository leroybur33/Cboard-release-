package com.example

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import com.example.data.KeyboardLanguage
import com.example.keyboard.DoubleSpacePeriodTracker
import com.example.keyboard.GestureTypingEngine
import com.example.keyboard.KeyboardDictionaries
import com.example.keyboard.KeyboardHitTester
import com.example.keyboard.TouchKeyDebouncer
import com.example.keyboard.TypingPredictionDebouncer
import com.example.system.ClipboardClearDuration
import com.example.system.ClipboardClearWorker
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class ExampleUnitTest {

    @Test
    fun `gesture typing decodes swiped word and predicts contextual emojis`() {
        val bounds = mapOf(
            "h" to Rect(50f, 50f, 60f, 60f),
            "e" to Rect(20f, 10f, 30f, 20f),
            "l" to Rect(80f, 50f, 90f, 60f),
            "o" to Rect(90f, 10f, 100f, 20f)
        )
        val path = listOf(
            Offset(55f, 55f),
            Offset(25f, 15f),
            Offset(85f, 55f),
            Offset(95f, 15f)
        )
        val decoded = GestureTypingEngine.decodeGlidePath(
            points = path,
            keyBounds = bounds,
            language = KeyboardLanguage.EN_US,
            personalWords = emptyMap(),
            capitalizeFirst = false
        )
        assertTrue("Expected 'hello' in $decoded", decoded.contains("hello"))

        val enEmojis = KeyboardDictionaries.predictEmojis("secret", "")
        assertTrue(enEmojis.contains("🔒") || enEmojis.contains("🔐"))

        val esEmojis = KeyboardDictionaries.predictEmojis("gracias", "")
        assertTrue(esEmojis.contains("🙏"))
    }

    @Test
    fun `ECDH + HKDF-SHA256 + AES-256-GCM derives identical shared key on both sides`() {
        val kpg = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }
        val alice = kpg.generateKeyPair()
        val bob = kpg.generateKeyPair()

        val agreementA = KeyAgreement.getInstance("ECDH").apply {
            init(alice.private)
            doPhase(bob.public, true)
        }
        val agreementB = KeyAgreement.getInstance("ECDH").apply {
            init(bob.private)
            doPhase(alice.public, true)
        }
        val secretA = agreementA.generateSecret()
        val secretB = agreementB.generateSecret()
        assertTrue(secretA.contentEquals(secretB))

        // HKDF-SHA256 -> 256-bit AES key
        val salt = MessageDigest.getInstance("SHA-256").digest("cboard-salt".toByteArray())
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(salt, "HmacSHA256")) }
        val prk = mac.doFinal(secretA)
        val keyBytes = Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(prk, "HmacSHA256"))
            update("cboard-e2e-aes256-gcm-v1".toByteArray())
            update(0x01.toByte())
            doFinal().copyOf(32)
        }
        val aesKey = SecretKeySpec(keyBytes, "AES")

        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val plaintext = "Zero-knowledge AES-256-GCM test message 🔒"
        val encCipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, aesKey, GCMParameterSpec(128, iv))
            updateAAD("abcd1234".toByteArray(StandardCharsets.UTF_8))
        }
        val ciphertext = encCipher.doFinal(plaintext.toByteArray(StandardCharsets.UTF_8))

        val decCipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, aesKey, GCMParameterSpec(128, iv))
            updateAAD("abcd1234".toByteArray(StandardCharsets.UTF_8))
        }
        val decrypted = String(decCipher.doFinal(ciphertext), StandardCharsets.UTF_8)
        assertEquals(plaintext, decrypted)
    }

    @Test
    fun `clipboard clear durations and SHA-256 verification hash are consistent`() {
        assertEquals(60, ClipboardClearDuration.fromSeconds(null).seconds)
        assertEquals(30, ClipboardClearDuration.fromSeconds(30).seconds)
        assertEquals(0, ClipboardClearDuration.fromSeconds(0).seconds)

        val h1 = ClipboardClearWorker.sha256Hex("🔒CB1:abcd1234:iv:ct")
        val h2 = ClipboardClearWorker.sha256Hex("🔒CB1:abcd1234:iv:ct")
        assertEquals(64, h1.length)
        assertEquals(h1, h2)
    }

    @Test
    fun `screenshot layout key hints match rows 1 2 and 3`() {
        assertEquals("1", com.example.keyboard.CboardLayouts.hintForKey("q", 0, 0, showNumberRow = false))
        assertEquals("0", com.example.keyboard.CboardLayouts.hintForKey("p", 0, 9, showNumberRow = false))
        assertEquals(null, com.example.keyboard.CboardLayouts.hintForKey("q", 0, 0, showNumberRow = true))
        assertEquals("@", com.example.keyboard.CboardLayouts.hintForKey("a", 1, 0, showNumberRow = false))
        assertEquals(")", com.example.keyboard.CboardLayouts.hintForKey("l", 1, 8, showNumberRow = false))
        assertEquals("*", com.example.keyboard.CboardLayouts.hintForKey("z", 2, 0, showNumberRow = false))
        assertEquals("?", com.example.keyboard.CboardLayouts.hintForKey("m", 2, 6, showNumberRow = false))
    }

    @Test
    fun `touch debouncer filters capacitive micro-bounce while allowing distinct keys and fast doubles`() {
        val debouncer = TouchKeyDebouncer(sameKeyBounceWindowMs = 28L)
        assertTrue(debouncer.shouldAcceptKeyDown("r0_e", 1000L))
        debouncer.recordKeyCommit("r0_e", 1015L)

        // Immediate hardware bounce 10ms later on same key is rejected
        assertFalse(debouncer.shouldAcceptKeyDown("r0_e", 1025L))
        // Different key rollover at exact same timestamp is accepted immediately
        assertTrue(debouncer.shouldAcceptKeyDown("r1_l", 1025L))
        // Deliberate double letter >= 28ms later is accepted cleanly
        assertTrue(debouncer.shouldAcceptKeyDown("r0_e", 1045L))
    }

    @Test
    fun `row-weighted hit tester prefers same-row horizontal gap over adjacent row`() {
        val keys = listOf(
            "q" to Rect(0f, 0f, 90f, 100f),
            "w" to Rect(102f, 0f, 192f, 100f),
            "a" to Rect(35f, 114f, 125f, 214f)
        )
        // Touch lands slightly in inter-key gap between q/w near top of row 2:
        // horizontal gap from 'q' is 6px, vertical gap from 'a' is 10px -> weighted 1.6x keeps row 1
        val hit = KeyboardHitTester.findNearest(
            pos = Offset(96f, 104f),
            candidates = keys,
            tolerancePx = 40f,
            rectOf = { it.second }
        )
        assertEquals("q", hit?.first)
    }

    @Test
    fun `typing prediction debouncer coalesces rapid burst into single execution`() = runTest {
        var executions = 0
        val dispatcher = StandardTestDispatcher(testScheduler)
        val debouncer = TypingPredictionDebouncer(
            scope = this,
            dispatcher = dispatcher,
            debounceMs = 40L,
            maxWaitMs = 180L
        )
        debouncer.submit(100L) { executions++ }
        advanceTimeBy(10L)
        debouncer.submit(110L) { executions++ }
        advanceTimeBy(10L)
        debouncer.submit(120L) { executions++ }
        advanceTimeBy(90L)
        assertEquals(1, executions)
    }

    @Test
    fun `double space period tracker detects quick double tap and suppresses third space`() {
        val tracker = DoubleSpacePeriodTracker(windowMs = 450L)
        assertFalse(tracker.isDoubleSpaceCandidate(1000L))

        tracker.recordNormalSpace(1000L)
        assertTrue(tracker.isDoubleSpaceCandidate(1180L))

        tracker.recordConvertedPeriod()
        // 3rd rapid space should not convert again
        assertFalse(tracker.isDoubleSpaceCandidate(1300L))

        // Slow second space outside 450ms window does not convert
        tracker.recordNormalSpace(2000L)
        assertFalse(tracker.isDoubleSpaceCandidate(2600L))

        // Reset clears pending double-space state
        tracker.recordNormalSpace(3000L)
        tracker.reset()
        assertFalse(tracker.isDoubleSpaceCandidate(3120L))
    }

    @Test
    fun `auto-correct identifies common English typos, transpositions, and preserves capitalization`() {
        val lang = KeyboardLanguage.EN_US
        val personal = emptyMap<String, Int>()

        assertEquals("I", KeyboardDictionaries.findAutoCorrection("i", lang, personal))
        assertEquals(null, KeyboardDictionaries.findAutoCorrection("I", lang, personal))
        assertEquals("the", KeyboardDictionaries.findAutoCorrection("teh", lang, personal))
        assertEquals("The", KeyboardDictionaries.findAutoCorrection("Teh", lang, personal))
        assertEquals("THE", KeyboardDictionaries.findAutoCorrection("TEH", lang, personal))
        assertEquals("what", KeyboardDictionaries.findAutoCorrection("waht", lang, personal))
        assertEquals("this", KeyboardDictionaries.findAutoCorrection("thsi", lang, personal))
        assertEquals("just", KeyboardDictionaries.findAutoCorrection("jsut", lang, personal))
        assertEquals("word", KeyboardDictionaries.findAutoCorrection("wrod", lang, personal))
        assertEquals("hello", KeyboardDictionaries.findAutoCorrection("helo", lang, personal))
        assertEquals("don't", KeyboardDictionaries.findAutoCorrection("dont", lang, personal))
        assertEquals("Don't", KeyboardDictionaries.findAutoCorrection("Dont", lang, personal))
        assertEquals("I'm", KeyboardDictionaries.findAutoCorrection("im", lang, personal))
        assertEquals("I'm", KeyboardDictionaries.findAutoCorrection("Im", lang, personal))
        assertEquals("would", KeyboardDictionaries.findAutoCorrection("woudl", lang, personal))
        assertEquals("receive", KeyboardDictionaries.findAutoCorrection("recieve", lang, personal))
        assertEquals("truly", KeyboardDictionaries.findAutoCorrection("truely", lang, personal))
        assertEquals("that's", KeyboardDictionaries.findAutoCorrection("thats", lang, personal))

        // Short ALL-CAPS acronyms not in COMMON_TYPOS should not be mangled
        assertEquals(null, KeyboardDictionaries.findAutoCorrection("APK", lang, personal))

        // Known words return null (no unnecessary auto-correction)
        assertEquals(null, KeyboardDictionaries.findAutoCorrection("the", lang, personal))
        assertEquals(null, KeyboardDictionaries.findAutoCorrection("hello", lang, personal))
        assertEquals(null, KeyboardDictionaries.findAutoCorrection("keyboard", lang, personal))
        assertEquals(null, KeyboardDictionaries.findAutoCorrection("thought", lang, personal))
        assertEquals(null, KeyboardDictionaries.findAutoCorrection("truly", lang, personal))

        // Clean dictionary: recognizes real English, rejects synthetic fake words
        assertTrue(KeyboardDictionaries.isKnownWord("encryption", lang, personal))
        assertTrue(KeyboardDictionaries.isKnownWord("privacy", lang, personal))
        assertTrue(KeyboardDictionaries.isKnownWord("yesterday", lang, personal))
        assertTrue(KeyboardDictionaries.isKnownWord("thought", lang, personal))
        assertTrue(KeyboardDictionaries.isKnownWord("children", lang, personal))
        assertFalse(KeyboardDictionaries.isKnownWord("teh", lang, personal))
        assertFalse(KeyboardDictionaries.isKnownWord("thinked", lang, personal))
        assertFalse(KeyboardDictionaries.isKnownWord("writed", lang, personal))
        assertFalse(KeyboardDictionaries.isKnownWord("truely", lang, personal))
        assertFalse(KeyboardDictionaries.isKnownWord("bigly", lang, personal))
        assertFalse(KeyboardDictionaries.isKnownWord("thats", lang, personal))
    }

    @Test
    fun `Hyper Encrypt envelope regex parses CB2 tokens and distinguishes from CB1`() {
        val cb2Token = "🔒CB2:1234abcd:ephPubB64UrlHere:ivB64UrlHere:cipherB64UrlHere"
        val regexHyper = Regex("🔒CB2:([0-9a-fA-F]{8}):([A-Za-z0-9_-]+):([A-Za-z0-9_-]+):([A-Za-z0-9_-]+)")
        val match2 = regexHyper.find(cb2Token)
        org.junit.Assert.assertNotNull(match2)
        assertEquals("1234abcd", match2!!.groupValues[1])
        assertEquals("ephPubB64UrlHere", match2.groupValues[2])
        assertEquals("ivB64UrlHere", match2.groupValues[3])
        assertEquals("cipherB64UrlHere", match2.groupValues[4])

        val cb1Token = "🔒CB1:abcd1234:ivB64:cipherB64"
        val regexStd = Regex("🔒CB1:([0-9a-fA-F]{8}):([A-Za-z0-9_-]+):([A-Za-z0-9_-]+)")
        val match1 = regexStd.find(cb1Token)
        org.junit.Assert.assertNotNull(match1)
        assertEquals("abcd1234", match1!!.groupValues[1])
        assertEquals("ivB64", match1.groupValues[2])
        assertEquals("cipherB64", match1.groupValues[3])

        // CB2 does not match CB1 regex
        org.junit.Assert.assertNull(regexStd.find(cb2Token))

        assertEquals(com.example.data.EncryptionMode.HYPER, com.example.data.EncryptionMode.fromCode(null))
        assertEquals(com.example.data.EncryptionMode.STANDARD, com.example.data.EncryptionMode.fromCode("standard"))
    }
}
