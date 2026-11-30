package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.ai.GeminiTranslationService
import com.example.ai.TranslationDirection
import com.example.ai.TranslationResult
import com.example.crypto.KeystoreCryptoEngine
import com.example.data.KeyboardLanguage
import com.example.keyboard.CboardKeyboardController
import com.example.keyboard.CboardTextTarget
import com.example.keyboard.GestureTypingEngine
import com.example.keyboard.KeyboardDictionaries
import com.example.keyboard.ShiftState
import com.example.voice.VoiceInputController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import android.util.Base64

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ExampleRobolectricTest {

    @Test
    fun `app name is Cboard`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val appName = context.getString(R.string.app_name)
        assertEquals("Cboard", appName)
    }

    @Test
    fun `gesture typing decodes swiped word and predicts emojis`() {
        val bounds = mapOf(
            "h" to Rect(50f, 50f, 60f, 60f),
            "e" to Rect(20f, 10f, 30f, 20f),
            "l" to Rect(80f, 50f, 90f, 60f),
            "o" to Rect(90f, 10f, 100f, 20f)
        )
        val path = listOf(
            Offset(55f, 55f), // h
            Offset(25f, 15f), // e
            Offset(85f, 55f), // l
            Offset(95f, 15f)  // o
        )
        val decoded = GestureTypingEngine.decodeGlidePath(
            points = path,
            keyBounds = bounds,
            language = KeyboardLanguage.EN_US,
            personalWords = emptyMap(),
            capitalizeFirst = false
        )
        assertTrue("Expected 'hello' in $decoded", decoded.contains("hello"))

        val emojis = KeyboardDictionaries.predictEmojis("secret", "")
        assertTrue(emojis.contains("🔒") || emojis.contains("🔐"))
    }

    @Test
    fun `offline EN to ES and ES to EN translation works with zero network`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val translator = GeminiTranslationService(context)

        val enToEs = translator.translate(
            text = "good morning",
            direction = TranslationDirection.EN_TO_ES,
            offlinePrivacyMode = true
        )
        assertTrue(enToEs is TranslationResult.Success)
        assertEquals("buenos días", (enToEs as TranslationResult.Success).translatedText)

        val esToEn = translator.translate(
            text = "gracias",
            direction = TranslationDirection.ES_TO_EN,
            offlinePrivacyMode = true
        )
        assertTrue(esToEn is TranslationResult.Success)
        assertEquals("thank you", (esToEn as TranslationResult.Success).translatedText)
    }

    @Test
    fun `ECDH single handshake produces symmetric pairTag and QR bundle parses`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val crypto = KeystoreCryptoEngine(context)

        val kpg = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }
        val alice = kpg.generateKeyPair()
        val bob = kpg.generateKeyPair()

        val alicePub = Base64.encodeToString(alice.public.encoded, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        val bobPub = Base64.encodeToString(bob.public.encoded, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

        val tagAB = crypto.computePairTag(bobPub, alicePub)
        val tagBA = crypto.computePairTag(alicePub, bobPub)
        assertEquals(8, tagAB.length)
        assertEquals(tagAB, tagBA)

        val cipher = crypto.encryptMessageWithKeyPair(
            plaintext = "Top secret Cboard test",
            senderKeyPair = alice,
            senderPublicKeyBase64 = alicePub,
            recipientPublicKeyBase64 = bobPub
        )
        assertTrue(cipher.startsWith("🔒CB1:$tagAB:"))
        val envelope = crypto.extractCipherEnvelope(cipher)
        assertNotNull(envelope)
        assertEquals(tagAB, envelope!!.pairTag)

        val (_, peerBundle) = crypto.generateLocalPeerBundle("Alice")
        val parsed = crypto.parsePublicKeyBundle(peerBundle)
        assertNotNull(parsed)
        assertEquals("Alice", parsed!!.displayName)

        val qr = crypto.generateQrBitmap(peerBundle, 256)
        assertEquals(256, qr.width)
        assertEquals(256, qr.height)
    }

    @Test
    fun `clipboard clear duration and SHA-256 verification hash work cleanly`() {
        assertEquals(60, com.example.system.ClipboardClearDuration.fromSeconds(null).seconds)
        assertEquals(0, com.example.system.ClipboardClearDuration.fromSeconds(0).seconds)
        val h1 = com.example.system.ClipboardClearWorker.sha256Hex("🔒CB1:abcd1234:iv:ct")
        val h2 = com.example.system.ClipboardClearWorker.sha256Hex("🔒CB1:abcd1234:iv:ct")
        assertEquals(64, h1.length)
        assertEquals(h1, h2)
    }

    @Test
    fun `double spacebar inserts period and arms shift for next sentence`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val deps = CboardDependencies.get(context)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val buffer = StringBuilder()
        var clip: String? = null

        val target = object : CboardTextTarget {
            override fun getCurrentText(): String = buffer.toString()
            override fun getCurrentWordPrefix(): String = buffer.toString().takeLastWhile { it.isLetter() || it == '\'' || it == '-' }
            override fun getLastWord(): String = buffer.toString().trimEnd().takeLastWhile { it.isLetter() }
            override fun commitText(text: String) { buffer.append(text) }
            override fun replaceCurrentWord(replacement: String) {
                val len = getCurrentWordPrefix().length
                if (len > 0) buffer.delete(buffer.length - len, buffer.length)
                buffer.append(replacement)
            }
            override fun replaceAllText(newText: String) {
                buffer.clear()
                buffer.append(newText)
            }
            override fun deleteBack() {
                if (buffer.isNotEmpty()) buffer.deleteCharAt(buffer.length - 1)
            }
            override fun sendEnterOrSubmit() { buffer.append('\n') }
            override fun getClipboardText(): String? = clip
            override fun copyToClipboard(label: String, text: String) { clip = text }
        }

        val controller = CboardKeyboardController(
            scope = scope,
            vaultRepo = deps.vaultRepository,
            prefsRepo = deps.preferencesRepository,
            translator = deps.translationService,
            voiceController = VoiceInputController(context),
            textTarget = target
        )

        "hello".forEach { controller.onKeyPressed(it.toString()) }
        assertEquals("Hello", buffer.toString())
        assertEquals(ShiftState.OFF, controller.uiState.value.shift)

        controller.onSpacePressed(nowMs = 1000L)
        assertEquals("Hello ", buffer.toString())

        controller.onSpacePressed(nowMs = 1180L)
        assertEquals("Hello. ", buffer.toString())
        assertEquals(ShiftState.ONCE, controller.uiState.value.shift)

        // Third space right after stays a normal space
        controller.onSpacePressed(nowMs = 1320L)
        assertEquals("Hello.  ", buffer.toString())

        // Next word starts capitalized cleanly
        "world".forEach { controller.onKeyPressed(it.toString()) }
        assertEquals("Hello.  World", buffer.toString())

        scope.cancel()
    }

    @Test
    fun `auto-correct automatically corrects typos on space and undoes on immediate backspace`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val deps = CboardDependencies.get(context)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val buffer = StringBuilder()
        var clip: String? = null

        val target = object : CboardTextTarget {
            override fun getCurrentText(): String = buffer.toString()
            override fun getCurrentWordPrefix(): String = buffer.toString().takeLastWhile { it.isLetter() || it == '\'' || it == '-' }
            override fun getLastWord(): String = buffer.toString().trimEnd().takeLastWhile { it.isLetter() }
            override fun commitText(text: String) { buffer.append(text) }
            override fun replaceCurrentWord(replacement: String) {
                val len = getCurrentWordPrefix().length
                if (len > 0) buffer.delete(buffer.length - len, buffer.length)
                buffer.append(replacement)
            }
            override fun replaceAllText(newText: String) {
                buffer.clear()
                buffer.append(newText)
            }
            override fun deleteBack() {
                if (buffer.isNotEmpty()) buffer.deleteCharAt(buffer.length - 1)
            }
            override fun sendEnterOrSubmit() { buffer.append('\n') }
            override fun getClipboardText(): String? = clip
            override fun copyToClipboard(label: String, text: String) { clip = text }
        }

        val controller = CboardKeyboardController(
            scope = scope,
            vaultRepo = deps.vaultRepository,
            prefsRepo = deps.preferencesRepository,
            translator = deps.translationService,
            voiceController = VoiceInputController(context),
            textTarget = target
        )

        // Type 'teh'
        "teh".forEach { controller.onKeyPressed(it.toString()) }
        assertEquals("Teh", buffer.toString())

        // Press spacebar -> auto-corrects to "The "
        controller.onSpacePressed(nowMs = 1000L)
        assertEquals("The ", buffer.toString())

        // Immediate backspace -> reverts back to "Teh"
        controller.onBackspacePressed()
        assertEquals("Teh", buffer.toString())

        // Pressing space right after undo keeps "Teh " (does not re-auto-correct in a loop)
        controller.onSpacePressed(nowMs = 1500L)
        assertEquals("Teh ", buffer.toString())

        // Clear and test punctuation trigger ('dont' + ',') and atomic undo
        target.replaceAllText("")
        controller.refreshSuggestions()
        "dont".forEach { controller.onKeyPressed(it.toString()) }
        assertEquals("Dont", buffer.toString())

        controller.onKeyPressed(",")
        assertEquals("Don't,", buffer.toString())

        // Immediate backspace reverts cleanly to "Dont"
        controller.onBackspacePressed()
        assertEquals("Dont", buffer.toString())

        // Next backspace deletes the 't'
        controller.onBackspacePressed()
        assertEquals("Don", buffer.toString())

        // Test multi-word correction ("alot" -> "a lot ") & atomic undo + lowercase "i" -> "I"
        target.replaceAllText("hello ")
        controller.refreshSuggestions()
        "i".forEach { controller.onKeyPressed(it.toString()) }
        controller.onSpacePressed(nowMs = 3000L)
        assertEquals("hello I ", buffer.toString())

        "alot".forEach { controller.onKeyPressed(it.toString()) }
        controller.onSpacePressed(nowMs = 4000L)
        assertEquals("hello I a lot ", buffer.toString())
        controller.onBackspacePressed()
        assertEquals("hello I alot", buffer.toString())

        scope.cancel()
    }

    @Test
    fun `apk exporter writes valid single-file APK for regular and Go editions`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val tempDir = java.io.File(context.cacheDir, "apk_export_test").apply {
            deleteRecursively()
            mkdirs()
        }
        val fakeBaseApk = java.io.File(tempDir, "base.apk").apply {
            writeBytes(byteArrayOf('P'.code.toByte(), 'K'.code.toByte(), 3, 4, 10, 20, 30, 40))
        }

        val prevSource = context.applicationInfo.sourceDir
        val prevSplits = context.applicationInfo.splitSourceDirs
        try {
            val exporter = com.example.system.ApkExportAndUpdater(context)
            assertEquals("Cboard-v${BuildConfig.VERSION_NAME}.apk", exporter.recommendedExportFileName(false))
            assertEquals("Cboard-AndroidGo-LowRam-v${BuildConfig.VERSION_NAME}.apk", exporter.recommendedExportFileName(true))

            context.applicationInfo.sourceDir = fakeBaseApk.absolutePath
            context.applicationInfo.splitSourceDirs = null
            val outStandalone = java.io.File(tempDir, "out_standalone.apk")
            val resStandalone = exporter.writeApkToUri(android.net.Uri.fromFile(outStandalone), lowRamGoEdition = false)
            assertTrue("Regular single APK export should succeed", resStandalone.isSuccess)
            assertEquals(fakeBaseApk.length(), resStandalone.getOrThrow().bytesWritten)
            assertTrue(outStandalone.readBytes().contentEquals(fakeBaseApk.readBytes()))

            val outGo = java.io.File(tempDir, "out_go.apk")
            val resGo = exporter.writeApkToUri(android.net.Uri.fromFile(outGo), lowRamGoEdition = true)
            assertTrue("Go single APK export should succeed", resGo.isSuccess)
            assertTrue(resGo.getOrThrow().lowRamGoEdition)
            assertTrue(outGo.readBytes().contentEquals(fakeBaseApk.readBytes()))
        } finally {
            context.applicationInfo.sourceDir = prevSource
            context.applicationInfo.splitSourceDirs = prevSplits
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `1-tap wipe clears clipboard and decrypted popup auto-hides after 15 seconds`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val deps = CboardDependencies.get(context)
        val dispatcher = StandardTestDispatcher(testScheduler)
        val testScope = TestScope(dispatcher)
        var clip: String? = "sensitive-cipher-text"
        var wipeCalled = 0

        val target = object : CboardTextTarget {
            override fun getCurrentText(): String = ""
            override fun getCurrentWordPrefix(): String = ""
            override fun getLastWord(): String = ""
            override fun commitText(text: String) {}
            override fun replaceCurrentWord(replacement: String) {}
            override fun replaceAllText(newText: String) {}
            override fun deleteBack() {}
            override fun sendEnterOrSubmit() {}
            override fun getClipboardText(): String? = clip
            override fun copyToClipboard(label: String, text: String) { clip = text }
            override fun clearClipboard() {
                clip = null
                wipeCalled += 1
            }
        }

        val controller = CboardKeyboardController(
            scope = testScope,
            vaultRepo = deps.vaultRepository,
            prefsRepo = deps.preferencesRepository,
            translator = deps.translationService,
            voiceController = VoiceInputController(context),
            textTarget = target
        )

        controller.onWipeClipboardPressed()
        assertEquals(1, wipeCalled)
        assertNull(clip)

        controller.showDecryptedBlip("Secret meeting at 5pm", "Alex", "1a2b3c4d")
        assertNotNull(controller.uiState.value.decryptedBlip)
        assertEquals(15, controller.uiState.value.decryptedBlip?.autoHideSeconds)

        testScope.advanceTimeBy(14_000L)
        testScope.runCurrent()
        assertNotNull("Blip should stay visible before 15s", controller.uiState.value.decryptedBlip)

        testScope.advanceTimeBy(1_100L)
        testScope.runCurrent()
        assertNull("Blip should auto-hide after 15s", controller.uiState.value.decryptedBlip)
    }

    @Test
    fun `GitHub repo URLs normalize and release feeds parse unlocked APK updates`() {
        val updater = com.example.system.ApkExportAndUpdater
        assertEquals(
            "https://api.github.com/repos/alice/cboard-app/releases/latest",
            updater.normalizeUpdateUrl("https://github.com/alice/cboard-app")
        )
        assertEquals(
            "https://api.github.com/repos/alice/cboard-app/releases/latest",
            updater.normalizeUpdateUrl("https://github.com/alice/cboard-app/releases/latest")
        )
        assertEquals(
            "https://github.com/alice/cboard-app/releases/latest/download/release.json",
            updater.normalizeUpdateUrl("https://github.com/alice/cboard-app/releases/latest/download/release.json")
        )

        val githubReleaseJson = """
            {
              "tag_name": "latest",
              "name": "Cboard v19.0 (Code 19)",
              "body": "Unlocked release.\nversionCode: 19",
              "assets": [
                {
                  "name": "Cboard-v19.0-unlocked.apk",
                  "browser_download_url": "https://github.com/alice/cboard-app/releases/download/latest/Cboard-v19.0-unlocked.apk"
                },
                {
                  "name": "release.json",
                  "browser_download_url": "https://github.com/alice/cboard-app/releases/download/latest/release.json"
                }
              ]
            }
        """.trimIndent()

        assertEquals(
            "https://github.com/alice/cboard-app/releases/download/latest/release.json",
            updater.extractReleaseJsonAssetUrl(githubReleaseJson)
        )

        val ghResult = updater.parseUpdateJson(
            body = githubReleaseJson,
            fallbackUrl = "https://api.github.com/repos/alice/cboard-app/releases/latest",
            currentVersionCode = 18,
            currentVersionName = "18.0"
        )
        assertTrue(ghResult is com.example.system.UpdateCheckResult.UpdateAvailable)
        val avail = ghResult as com.example.system.UpdateCheckResult.UpdateAvailable
        assertEquals(19, avail.latestVersionCode)
        assertEquals("https://github.com/alice/cboard-app/releases/download/latest/Cboard-v19.0-unlocked.apk", avail.downloadUrl)

        val manifestJson = """
            {
              "versionCode": 17,
              "versionName": "17.0",
              "downloadUrl": "https://github.com/alice/cboard-app/releases/latest/download/Cboard-v17.0-unlocked.apk",
              "releaseNotes": "Current build"
            }
        """.trimIndent()
        val upToDate = updater.parseUpdateJson(
            body = manifestJson,
            fallbackUrl = "https://github.com/alice/cboard-app/releases/latest/download/release.json",
            currentVersionCode = 17,
            currentVersionName = "17.0"
        )
        assertTrue(upToDate is com.example.system.UpdateCheckResult.UpToDate)
    }

    @Test
    fun `offline EN-ES translation handles contractions, multi-clause sentences, and reverse ES-EN`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val translator = GeminiTranslationService(context)

        val enMulti = translator.translate(
            text = "Hello friend, I don't know! See you tomorrow.",
            direction = TranslationDirection.EN_TO_ES,
            offlinePrivacyMode = true
        )
        assertTrue("Expected Success but got $enMulti", enMulti is TranslationResult.Success)
        val outEs = (enMulti as TranslationResult.Success).translatedText.lowercase()
        assertTrue("Expected 'hola' and 'amigo' in: $outEs", outEs.contains("hola") && outEs.contains("amigo"))
        assertTrue("Expected 'no sé' in: $outEs", outEs.contains("no sé"))
        assertTrue("Expected 'hasta mañana' in: $outEs", outEs.contains("hasta mañana"))

        val questionEn = translator.translate(
            text = "Can you help me?",
            direction = TranslationDirection.EN_TO_ES,
            offlinePrivacyMode = true
        )
        assertTrue(questionEn is TranslationResult.Success)
        assertTrue(
            "Expected ayudarme in ${(questionEn as TranslationResult.Success).translatedText}",
            questionEn.translatedText.lowercase().contains("ayudar")
        )

        val esMulti = translator.translate(
            text = "Buenos días amigo, ¿dónde estás?",
            direction = TranslationDirection.ES_TO_EN,
            offlinePrivacyMode = true
        )
        assertTrue("Expected Success for ES->EN but got $esMulti", esMulti is TranslationResult.Success)
        val outEn = (esMulti as TranslationResult.Success).translatedText.lowercase()
        assertTrue("Expected 'good morning' and 'friend' in: $outEn", outEn.contains("good morning") && outEn.contains("friend"))
        assertTrue("Expected 'where are you' in: $outEn", outEn.contains("where are you"))
    }

    @Test
    fun `offline EN-ES translation produces grammatically correct natural Spanish with gender agreement and post-nominal adjectives`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val translator = GeminiTranslationService(context)

        // 1. Post-nominal adjective + determiner agreement: "the encrypted message" -> "el mensaje cifrado"
        val encMsg = translator.translate(
            text = "Can you send me the encrypted message?",
            direction = TranslationDirection.EN_TO_ES,
            offlinePrivacyMode = true
        )
        assertTrue(encMsg is TranslationResult.Success)
        val encMsgText = (encMsg as TranslationResult.Success).translatedText
        assertTrue("Expected 'mensaje cifrado' in $encMsgText", encMsgText.contains("mensaje cifrado"))
        assertTrue("Expected Spanish question mark ¿ in $encMsgText", encMsgText.startsWith("¿"))

        // 2. Feminine noun + feminine adjective: "the public key in the house" -> "la clave pública en la casa"
        val pubKey = translator.translate(
            text = "I have the public key in the house",
            direction = TranslationDirection.EN_TO_ES,
            offlinePrivacyMode = true
        )
        assertTrue(pubKey is TranslationResult.Success)
        val pubKeyText = (pubKey as TranslationResult.Success).translatedText
        assertTrue("Expected 'clave pública' in $pubKeyText", pubKeyText.contains("clave pública"))
        assertTrue("Expected 'la clave' in $pubKeyText", pubKeyText.contains("la clave"))
        assertTrue("Expected 'la casa' in $pubKeyText", pubKeyText.contains("la casa"))

        // 3. Feminine plural: "the keys are ready" -> "las claves están listas"
        val keysReady = translator.translate(
            text = "The keys are ready",
            direction = TranslationDirection.EN_TO_ES,
            offlinePrivacyMode = true
        )
        assertTrue(keysReady is TranslationResult.Success)
        val keysReadyText = (keysReady as TranslationResult.Success).translatedText
        assertTrue("Expected 'las claves' in $keysReadyText", keysReadyText.lowercase().contains("las claves"))

        // 4. Everyday phrases & locations: "cold water please", "coffee shop"
        val water = translator.translate(
            text = "Cold water please",
            direction = TranslationDirection.EN_TO_ES,
            offlinePrivacyMode = true
        )
        assertTrue(water is TranslationResult.Success)
        val waterText = (water as TranslationResult.Success).translatedText
        assertTrue("Expected 'agua fría' in $waterText", waterText.lowercase().contains("agua fría"))

        // 5. Questions with auxiliary & secret code
        val secretCode = translator.translate(
            text = "Do you have the secret code?",
            direction = TranslationDirection.EN_TO_ES,
            offlinePrivacyMode = true
        )
        assertTrue(secretCode is TranslationResult.Success)
        val secretCodeText = (secretCode as TranslationResult.Success).translatedText
        assertTrue("Expected 'código secreto' in $secretCodeText", secretCodeText.lowercase().contains("código secreto"))
        assertTrue("Expected ¿ at start in $secretCodeText", secretCodeText.startsWith("¿"))

        // 6. Conversational: "I don't know where you are" -> "No sé dónde estás"
        val whereAreYou = translator.translate(
            text = "I don't know where you are",
            direction = TranslationDirection.EN_TO_ES,
            offlinePrivacyMode = true
        )
        assertTrue(whereAreYou is TranslationResult.Success)
        val whereAreYouText = (whereAreYou as TranslationResult.Success).translatedText
        assertTrue("Expected 'no sé' in $whereAreYouText", whereAreYouText.lowercase().contains("no sé"))
        assertTrue("Expected 'dónde estás' in $whereAreYouText", whereAreYouText.lowercase().contains("dónde estás"))
    }

    @Test
    fun `keyboard auto-detects encryption keys from clipboard cipher, CBKEY1 bundle, and draft alias offline`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = androidx.room.Room.inMemoryDatabaseBuilder(context, com.example.data.CboardDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val testScope = TestScope(dispatcher)
        try {
            val crypto = KeystoreCryptoEngine(context)
            val vaultRepo = com.example.data.CboardVaultRepository(db, crypto)
            val prefsRepo = com.example.data.CboardPreferencesRepository(context)

            val (_, aliceBundle) = crypto.generateLocalPeerBundle("Alice")
            val (bobKp, bobBundle) = crypto.generateLocalPeerBundle("Bob")
            val (_, charlieBundle) = crypto.generateLocalPeerBundle("Charlie")

            val alice = vaultRepo.addContactFromBundle(aliceBundle, "Alice").getOrThrow()
            val bob = vaultRepo.addContactFromBundle(bobBundle, "Bob").getOrThrow()
            prefsRepo.setActiveContactId(alice.id)

            val buffer = StringBuilder()
            var clip: String? = null

            val target = object : CboardTextTarget {
                override fun getCurrentText(): String = buffer.toString()
                override fun getCurrentWordPrefix(): String = buffer.toString().takeLastWhile { it.isLetter() }
                override fun getLastWord(): String = buffer.toString().trimEnd().takeLastWhile { it.isLetter() }
                override fun commitText(text: String) { buffer.append(text) }
                override fun replaceCurrentWord(replacement: String) {}
                override fun replaceAllText(newText: String) {
                    buffer.clear()
                    buffer.append(newText)
                }
                override fun deleteBack() {
                    if (buffer.isNotEmpty()) buffer.deleteCharAt(buffer.length - 1)
                }
                override fun sendEnterOrSubmit() {}
                override fun getClipboardText(): String? = clip
                override fun copyToClipboard(label: String, text: String) { clip = text }
                override fun clearClipboard() { clip = null }
            }

            val controller = CboardKeyboardController(
                scope = testScope,
                vaultRepo = vaultRepo,
                prefsRepo = prefsRepo,
                translator = GeminiTranslationService(context),
                voiceController = VoiceInputController(context),
                textTarget = target
            )
            testScope.runCurrent()
            kotlinx.coroutines.withContext(Dispatchers.Default) {
                val deadline = System.currentTimeMillis() + 3000L
                while (controller.contacts.value.size < 2 && System.currentTimeMillis() < deadline) {
                    Thread.sleep(20)
                }
            }
            testScope.runCurrent()

            suspend fun awaitCipherEnvelope(): com.example.crypto.CipherEnvelope? {
                val deadline = System.currentTimeMillis() + 3000L
                while (System.currentTimeMillis() < deadline) {
                    testScope.runCurrent()
                    crypto.extractCipherEnvelope(buffer.toString())?.let { return it }
                    kotlinx.coroutines.withContext(Dispatchers.Default) { Thread.sleep(15) }
                }
                testScope.runCurrent()
                return crypto.extractCipherEnvelope(buffer.toString())
            }

            // 1) Clipboard has Bob's ciphertext -> refreshSuggestions detects Bob as Lock recipient
            val bobCipher = crypto.encryptMessageWithKeyPair(
                plaintext = "Meet me at 7",
                senderKeyPair = bobKp,
                senderPublicKeyBase64 = bob.publicKeyBase64,
                recipientPublicKeyBase64 = crypto.getMyPublicKeyBase64()
            )
            clip = bobCipher
            target.replaceAllText("Sounds good Bob-free text")
            controller.refreshSuggestions()
            assertEquals("Bob", controller.uiState.value.detectedEncryptAlias)

            // Tapping Lock encrypts with Bob's pairTag automatically (not Alice's!)
            controller.onLockEncryptPressed()
            val replyEnv = awaitCipherEnvelope()
            assertNotNull(replyEnv)
            assertEquals(bob.pairTag, replyEnv!!.pairTag)

            // 2) Clipboard has brand-new Charlie's CBKEY1 bundle -> Lock auto-imports & encrypts for Charlie in 1 tap
            clip = "Here is my key $charlieBundle"
            target.replaceAllText("Welcome Charlie-less text")
            controller.refreshSuggestions()
            assertEquals("Charlie", controller.uiState.value.detectedEncryptAlias)
            controller.onLockEncryptPressed()
            val charlieParsed = crypto.parsePublicKeyBundle(charlieBundle)!!
            val charliePairTag = crypto.computePairTag(charlieParsed.publicKeyBase64)
            val charlieEnv = awaitCipherEnvelope()
            assertNotNull(charlieEnv)
            assertEquals(charliePairTag, charlieEnv!!.pairTag)

            // 3) Draft mention @Alice overrides default/recent contact when clipboard has plain text
            clip = "just normal text"
            target.replaceAllText("Hey @Alice check this")
            controller.refreshSuggestions()
            assertEquals("Alice", controller.uiState.value.detectedEncryptAlias)
            controller.onLockEncryptPressed()
            val aliceEnv = awaitCipherEnvelope()
            assertNotNull(aliceEnv)
            assertEquals(alice.pairTag, aliceEnv!!.pairTag)
        } finally {
            testScope.cancel()
            db.close()
        }
    }

    @Test
    fun `encrypted cbvault backup restores identity key, contacts, settings, and old message decryption after wipe`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = androidx.room.Room.inMemoryDatabaseBuilder(context, com.example.data.CboardDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val crypto = KeystoreCryptoEngine(context)
            val vaultRepo = com.example.data.CboardVaultRepository(db, crypto)
            val prefsRepo = com.example.data.CboardPreferencesRepository(context)

            val originalFp = crypto.getMyFingerprint()
            val (bobKp, bobBundle) = crypto.generateLocalPeerBundle("Bob")
            val bob = vaultRepo.addContactFromBundle(bobBundle, "Bob", verifiedViaQr = true).getOrThrow()
            vaultRepo.learnWord("CboardSecret", "en")

            // Bob encrypts a message BEFORE backup/wipe
            val preBackupCipher = crypto.encryptMessageWithKeyPair(
                plaintext = "Old message still readable after restore",
                senderKeyPair = bobKp,
                senderPublicKeyBase64 = bob.publicKeyBase64,
                recipientPublicKeyBase64 = crypto.getMyPublicKeyBase64()
            )

            val savedPrefs = com.example.data.CboardPreferences(
                myDisplayName = "Leo Secure",
                clipboardClearSeconds = 30,
                screenPrivacyLockEnabled = true,
                vaultLockEnabled = true,
                activeLanguage = KeyboardLanguage.ES_ES
            )
            val encryptedBackup = vaultRepo.exportEncryptedBackup("hunter2pass!", savedPrefs)
            assertTrue(encryptedBackup.contains("CBBACKUP1"))

            // Wipe everything (simulating fresh install / phone switch)
            vaultRepo.wipeAllZeroKnowledgeData()
            assertTrue(crypto.getMyFingerprint() != originalFp)

            // Wrong passphrase fails cleanly
            val wrongRes = vaultRepo.restoreEncryptedBackup(encryptedBackup, "wrongpass", prefsRepo)
            assertTrue(wrongRes.isFailure)

            // Correct passphrase restores identity key, contacts, dictionary & settings
            val restoreRes = vaultRepo.restoreEncryptedBackup(encryptedBackup, "hunter2pass!", prefsRepo)
            assertTrue("Expected restore success but got $restoreRes", restoreRes.isSuccess)
            assertEquals(1, restoreRes.getOrThrow())
            assertEquals(originalFp, crypto.getMyFingerprint())

            // Pre-backup cipher decrypts cleanly after full restore!
            val decRes = vaultRepo.autoDecrypt(preBackupCipher)
            assertTrue(decRes is com.example.crypto.DecryptionResult.Success)
            assertEquals("Old message still readable after restore", (decRes as com.example.crypto.DecryptionResult.Success).plaintext)
        } finally {
            db.close()
        }
    }

    @Test
    fun `regular clipboard drawer supports copy, paste, history management, and wipe`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val deps = CboardDependencies.get(context)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val buffer = StringBuilder("Hello clipboard")
        var selected: String? = null
        var clip: String? = null
        var sensitiveCopied = 0
        var plainCopied = 0

        val target = object : CboardTextTarget {
            override fun getCurrentText(): String = buffer.toString()
            override fun getSelectedText(): String? = selected
            override fun getCurrentWordPrefix(): String = buffer.toString().takeLastWhile { it.isLetter() }
            override fun getLastWord(): String = buffer.toString().trimEnd().takeLastWhile { it.isLetter() }
            override fun commitText(text: String) { buffer.append(text) }
            override fun replaceCurrentWord(replacement: String) {}
            override fun replaceAllText(newText: String) {
                buffer.clear()
                buffer.append(newText)
            }
            override fun deleteBack() {
                if (buffer.isNotEmpty()) buffer.deleteCharAt(buffer.length - 1)
            }
            override fun sendEnterOrSubmit() { buffer.append('\n') }
            override fun getClipboardText(): String? = clip
            override fun copyToClipboard(label: String, text: String) {
                clip = text
                sensitiveCopied += 1
            }
            override fun copyPlainToClipboard(label: String, text: String) {
                clip = text
                plainCopied += 1
            }
            override fun clearClipboard() { clip = null }
        }

        val controller = CboardKeyboardController(
            scope = scope,
            vaultRepo = deps.vaultRepository,
            prefsRepo = deps.preferencesRepository,
            translator = deps.translationService,
            voiceController = VoiceInputController(context),
            textTarget = target
        )

        // 1) Copy selected text via regular Copy (uses plain copy, does not trigger sensitive counter)
        selected = "clipboard"
        controller.copyCurrentTextToClipboard()
        assertEquals("clipboard", clip)
        assertEquals(1, plainCopied)
        assertEquals(0, sensitiveCopied)
        assertTrue(controller.uiState.value.clipboardHistory.contains("clipboard"))

        // 2) Copy full field when nothing is selected
        selected = null
        target.replaceAllText("Second clip item")
        controller.copyCurrentTextToClipboard()
        assertEquals("Second clip item", clip)
        assertEquals(listOf("Second clip item", "clipboard"), controller.uiState.value.clipboardHistory.take(2))

        // 3) Paste current or specific history item into input field
        target.replaceAllText("")
        controller.pasteFromClipboard("clipboard")
        assertEquals("clipboard", buffer.toString())

        // 4) Remove single item and wipe all
        controller.removeClipboardHistoryItem("clipboard")
        assertEquals(listOf("Second clip item"), controller.uiState.value.clipboardHistory)

        controller.onWipeClipboardPressed()
        assertNull(clip)
        assertTrue(controller.uiState.value.clipboardHistory.isEmpty())

        scope.cancel()
    }

    @Test
    fun `Hyper Encrypt dual-layer cascade provides per-message forward secrecy, length padding, and auto-decrypts`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = androidx.room.Room.inMemoryDatabaseBuilder(context, com.example.data.CboardDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val crypto = KeystoreCryptoEngine(context)
            val vaultRepo = com.example.data.CboardVaultRepository(db, crypto)

            val kpg = KeyPairGenerator.getInstance("EC").apply {
                initialize(ECGenParameterSpec("secp256r1"))
            }
            val alice = kpg.generateKeyPair()
            val bob = kpg.generateKeyPair()

            val alicePub = Base64.encodeToString(alice.public.encoded, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
            val bobPub = Base64.encodeToString(bob.public.encoded, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

            val tag = crypto.computePairTag(bobPub, alicePub)

            // 1. Encrypt message from Alice to Bob with Hyper Encrypt
            val secretText = "Hyper Encrypt dual-cipher cascade test 🔒⚡"
            val hyperCipher1 = crypto.encryptMessageHyperWithKeyPair(
                plaintext = secretText,
                senderKeyPair = alice,
                senderPublicKeyBase64 = alicePub,
                recipientPublicKeyBase64 = bobPub
            )
            assertTrue("Expected 🔒CB2 prefix in $hyperCipher1", hyperCipher1.startsWith("🔒CB2:$tag:"))

            val envelope1 = crypto.extractCipherEnvelope(hyperCipher1)
            assertNotNull(envelope1)
            assertEquals(com.example.crypto.CipherVersion.CB2_HYPER, envelope1!!.version)
            assertEquals(tag, envelope1.pairTag)
            assertNotNull(envelope1.ephPubBase64)

            // 2. Encrypt exact same plaintext a second time: ephemeral key & ciphertext MUST differ (forward secrecy)
            val hyperCipher2 = crypto.encryptMessageHyperWithKeyPair(
                plaintext = secretText,
                senderKeyPair = alice,
                senderPublicKeyBase64 = alicePub,
                recipientPublicKeyBase64 = bobPub
            )
            val envelope2 = crypto.extractCipherEnvelope(hyperCipher2)
            assertNotNull(envelope2)
            assertTrue(
                "Fresh ephemeral public key required per message",
                envelope1.ephPubBase64 != envelope2!!.ephPubBase64
            )
            assertTrue("Ciphertexts must be distinct", hyperCipher1 != hyperCipher2)

            // 3. Bob decrypts Alice's Hyper Encrypt message
            val decrypted1 = crypto.decryptMessageWithKeyPair(
                rawText = hyperCipher1,
                recipientKeyPair = bob,
                senderStaticPublicKeyBase64 = alicePub
            )
            assertEquals(secretText, decrypted1)

            val decrypted2 = crypto.decryptMessageWithKeyPair(
                rawText = hyperCipher2,
                recipientKeyPair = bob,
                senderStaticPublicKeyBase64 = alicePub
            )
            assertEquals(secretText, decrypted2)

            // 4. Auto-decrypt via VaultRepository works automatically for both CB1 and CB2
            val (bobKp, bobBundle) = crypto.generateLocalPeerBundle("Bob")
            val parsedBob = crypto.parsePublicKeyBundle(bobBundle)!!
            vaultRepo.addContactFromBundle(bobBundle, "Bob").getOrThrow()

            // Bob encrypts incoming Hyper message for Alice
            val vaultHyperCipher = crypto.encryptMessageHyperWithKeyPair(
                plaintext = "Automated Hyper message in Vault",
                senderKeyPair = bobKp,
                senderPublicKeyBase64 = parsedBob.publicKeyBase64,
                recipientPublicKeyBase64 = crypto.getMyPublicKeyBase64()
            )
            val autoRes = vaultRepo.autoDecrypt(vaultHyperCipher)
            assertTrue("Expected DecryptionResult.Success but got $autoRes", autoRes is com.example.crypto.DecryptionResult.Success)
            assertEquals("Automated Hyper message in Vault", (autoRes as com.example.crypto.DecryptionResult.Success).plaintext)

            // 5. Tampering with ciphertext fails authentication cleanly
            val tampered = hyperCipher1.dropLast(4) + "AAAA"
            val failRes = runCatching {
                crypto.decryptMessageWithKeyPair(
                    rawText = tampered,
                    recipientKeyPair = bob,
                    senderStaticPublicKeyBase64 = alicePub
                )
            }
            assertTrue("Tampered Hyper Encrypt payload must fail decryption", failRes.isFailure)
        } finally {
            db.close()
        }
    }
}


