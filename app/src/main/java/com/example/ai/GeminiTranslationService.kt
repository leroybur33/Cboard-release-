package com.example.ai

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.util.Log
import android.util.LruCache
import com.google.firebase.Firebase
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.generationConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout

enum class TranslationDirection(val label: String, val sourceLabel: String, val targetLabel: String) {
    EN_TO_ES("EN → ES", "English", "Spanish"),
    ES_TO_EN("ES → EN", "Spanish", "English")
}

sealed interface TranslationResult {
    data class Success(
        val translatedText: String,
        val engineLabel: String,
        val isOfflineFallback: Boolean = false,
        val notice: String? = null
    ) : TranslationResult

    data class Error(
        val message: String,
        val partialOfflineTranslation: String? = null
    ) : TranslationResult
}

/**
 * Intelligent offline-first English <-> Spanish translator powered by:
 * - Post-nominal Spanish adjective ordering ([Adjective] [Noun] -> [Noun] [Adjective])
 * - Adjective gender and number inflection (-o, -a, -os, -as, -es)
 * - Determiner agreement for masculine/feminine and singular/plural (el, la, los, las, un, una, etc.)
 * - Contextual pronoun-verb conjugation mapping (you have -> tienes, can you -> puedes)
 * - Contraction and chat slang expansion (i'm, you're, can't, don't, wanna, gonna, pls)
 * - Spanish grammatical polish (¿...?, ¡...!, al, del, dropping redundant pronouns)
 * - Zero network latency (0ms), completely private and offline.
 * - Optional Firebase AI Logic (gemini-3.5-flash-lite) fallback when online privacy mode is off.
 */
class GeminiTranslationService(private val context: Context) {

    companion object {
        private const val TAG = "GeminiTranslator"
        private const val MODEL_NAME = "gemini-3.5-flash-lite"
        private const val TRANSLATION_TIMEOUT_MS = 30_000L
    }

    private val cache = LruCache<String, String>(256)

    private val model by lazy {
        Firebase.ai.generativeModel(
            modelName = MODEL_NAME,
            generationConfig = generationConfig {
                temperature = 0.2f
                maxOutputTokens = 256
            }
        )
    }

    @Suppress("DEPRECATION")
    fun isNetworkConnected(): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val network = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(network) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } else {
            cm.activeNetworkInfo?.isConnected == true
        }
    }

    suspend fun translate(
        text: String,
        direction: TranslationDirection,
        offlinePrivacyMode: Boolean
    ): TranslationResult {
        val trimmed = text.trim()
        if (trimmed.isBlank()) {
            return TranslationResult.Error("Enter text to translate.")
        }

        val cacheKey = "${direction.name}:$trimmed"
        cache.get(cacheKey)?.let { cached ->
            return TranslationResult.Success(
                translatedText = cached,
                engineLabel = "Offline Cache",
                isOfflineFallback = offlinePrivacyMode
            )
        }

        // Strict zero-network offline engine (always runs in Privacy Offline Mode or when offline)
        if (offlinePrivacyMode || !isNetworkConnected()) {
            val offlineResult = translateOffline(trimmed, direction)
            return if (offlineResult != null) {
                cache.put(cacheKey, offlineResult)
                TranslationResult.Success(
                    translatedText = offlineResult,
                    engineLabel = "Offline EN↔ES Engine",
                    isOfflineFallback = true
                )
            } else {
                TranslationResult.Error(
                    "Could not translate this phrase offline — try shorter everyday words or sentences."
                )
            }
        }

        val exactPhraseOffline = translateExactPhraseOffline(trimmed, direction)
        if (exactPhraseOffline != null) {
            cache.put(cacheKey, exactPhraseOffline)
            return TranslationResult.Success(
                translatedText = exactPhraseOffline,
                engineLabel = "Instant Offline Engine",
                isOfflineFallback = true
            )
        }

        return try {
            val prompt = buildString {
                append("Translate the following text from ${direction.sourceLabel} to ${direction.targetLabel}. ")
                append("Return ONLY the natural translated text with matching punctuation and no explanations or quotes:\n\n")
                append(trimmed)
            }
            val response = withTimeout(TRANSLATION_TIMEOUT_MS) {
                model.generateContent(prompt)
            }
            val translated = response.text?.trim()
            if (!translated.isNullOrBlank()) {
                cache.put(cacheKey, translated)
                TranslationResult.Success(
                    translatedText = translated,
                    engineLabel = "Gemini Flash-Lite"
                )
            } else {
                val offline = translateOffline(trimmed, direction)
                if (offline != null) {
                    TranslationResult.Success(offline, "Offline Fallback", isOfflineFallback = true)
                } else {
                    TranslationResult.Error("Translation returned an empty response.")
                }
            }
        } catch (e: TimeoutCancellationException) {
            Log.e(TAG, "Translation timed out", e)
            val offline = translateOffline(trimmed, direction)
            if (offline != null) {
                TranslationResult.Success(
                    translatedText = offline,
                    engineLabel = "Offline Fallback",
                    isOfflineFallback = true,
                    notice = "Network timed out — used offline translation."
                )
            } else {
                TranslationResult.Error("Translation timed out. Try shorter phrases.")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Firebase AI translation failed", e)
            val offline = translateOffline(trimmed, direction)
            if (offline != null) {
                TranslationResult.Success(offline, "Offline Fallback", isOfflineFallback = true)
            } else {
                TranslationResult.Error(e.localizedMessage ?: "Translation failed.")
            }
        }
    }

    private fun normalizeApostrophes(input: String): String {
        return input
            .replace('\u2019', '\'')
            .replace('\u2018', '\'')
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun expandEnglishContractions(text: String): String {
        var out = text
        for ((pattern, replacement) in EN_CONTRACTIONS) {
            out = pattern.replace(out, replacement)
        }
        return out
    }

    private fun translateExactPhraseOffline(text: String, direction: TranslationDirection): String? {
        val clean = normalizeApostrophes(text)
        val norm = if (direction == TranslationDirection.EN_TO_ES) {
            expandEnglishContractions(clean.lowercase())
                .trimStart('¿', '¡')
                .trimEnd('.', '!', '?', ',')
                .trim()
        } else {
            clean.lowercase()
                .trimStart('¿', '¡')
                .trimEnd('.', '!', '?', ',')
                .trim()
        }
        val hit = when (direction) {
            TranslationDirection.EN_TO_ES -> EN_TO_ES_PHRASES[norm]
            TranslationDirection.ES_TO_EN -> ES_TO_EN_PHRASES[norm]
        } ?: return null

        val wasCapitalized = clean.firstOrNull { it.isLetter() }?.isUpperCase() == true
        return applyLeadingCapitalization(hit, wasCapitalized)
    }

    fun translateOffline(text: String, direction: TranslationDirection): String? {
        val cleaned = normalizeApostrophes(text)
        if (cleaned.isBlank()) return null

        translateExactPhraseOffline(cleaned, direction)?.let { return it }

        // Split into clauses/sentences keeping trailing punctuation delimiters
        val clauseRegex = Regex("([^.!?,;\\n]+)([.!?,;\\n]*)")
        val matches = clauseRegex.findAll(cleaned).toList()
        if (matches.isEmpty()) return null

        var totalTranslatedUnits = 0
        val outBuilder = StringBuilder()

        for ((idx, match) in matches.withIndex()) {
            val rawClause = match.groupValues[1].trim()
            val punct = match.groupValues[2]
            if (rawClause.isEmpty()) {
                outBuilder.append(punct)
                continue
            }

            val (translatedClause, clauseHits) = translateClause(
                clause = rawClause,
                punctuation = punct,
                direction = direction
            )
            totalTranslatedUnits += clauseHits

            if (idx > 0 && outBuilder.isNotEmpty() && !outBuilder.last().isWhitespace()) {
                outBuilder.append(' ')
            }
            outBuilder.append(translatedClause)
            outBuilder.append(punct)
        }

        val finalStr = postProcessSentence(outBuilder.toString().trim(), direction)
        return if (totalTranslatedUnits > 0 && finalStr.isNotBlank()) finalStr else null
    }

    private fun translateClause(
        clause: String,
        punctuation: String,
        direction: TranslationDirection
    ): Pair<String, Int> {
        return if (direction == TranslationDirection.EN_TO_ES) {
            translateEnglishToSpanishClause(clause, punctuation)
        } else {
            translateSpanishToEnglishClause(clause, punctuation)
        }
    }

    /**
     * Translates an English clause to Spanish with:
     * - Multi-word phrase scanning
     * - English adjective + noun inverted to Spanish noun + adjective
     * - Adjective agreement for gender & number
     * - Determiner agreement (el / la / los / las, un / una / unos / unas)
     * - Subject-verb conjugation
     */
    private fun translateEnglishToSpanishClause(clause: String, punctuation: String): Pair<String, Int> {
        val stripped = clause.trimStart('¿', '¡').trim()
        val wasCapitalized = stripped.firstOrNull { it.isLetter() }?.isUpperCase() == true
        val expanded = expandEnglishContractions(stripped)

        val rawWords = expanded.split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (rawWords.isEmpty()) return clause to 0

        val normalizedWords = rawWords.map { word ->
            word.trim { !it.isLetterOrDigit() && it != '\'' }.lowercase()
        }

        val outputTokens = mutableListOf<String>()
        var hits = 0
        var i = 0

        while (i < rawWords.size) {
            // 1. Greedy Multi-word phrase matching (window 6 down to 2)
            var matchedPhrase: String? = null
            var matchedLen = 0
            val maxWindow = minOf(6, rawWords.size - i)
            for (len in maxWindow downTo 2) {
                val candidate = normalizedWords.subList(i, i + len).joinToString(" ")
                val hit = EN_TO_ES_PHRASES[candidate]
                if (hit != null) {
                    matchedPhrase = hit
                    matchedLen = len
                    break
                }
            }

            if (matchedPhrase != null) {
                val cleanHit = matchedPhrase.trimStart('¿', '¡').trimEnd('?', '!')
                if (cleanHit.isNotEmpty()) {
                    outputTokens.add(cleanHit)
                }
                hits++
                i += matchedLen
                continue
            }

            // 2. Determiner + Adjective + Noun Pattern:
            // e.g. "the encrypted message" -> "el mensaje cifrado"
            // e.g. "a public key" -> "una clave pública"
            if (i + 2 < rawWords.size) {
                val det = normalizedWords[i]
                val adjWord = normalizedWords[i + 1]
                val nounWord = normalizedWords[i + 2]

                val adjInfo = ENGLISH_ADJECTIVES[adjWord]
                val nounInfo = ENGLISH_NOUNS[nounWord]

                if (isEnglishDeterminer(det) && adjInfo != null && nounInfo != null) {
                    val spanishDet = mapDeterminer(det, nounInfo)
                    val inflectedAdj = inflectSpanishAdjective(
                        base = adjInfo.esBase,
                        isFeminine = nounInfo.isFeminine,
                        isPlural = nounInfo.isPlural,
                        beforeNoun = !adjInfo.isPostNominal
                    )
                    if (adjInfo.isPostNominal) {
                        outputTokens.add("$spanishDet ${nounInfo.esWord} $inflectedAdj")
                    } else {
                        outputTokens.add("$spanishDet $inflectedAdj ${nounInfo.esWord}")
                    }
                    hits += 3
                    i += 3
                    continue
                }
            }

            // 3. Adjective + Noun Pattern:
            // e.g. "encrypted message" -> "mensaje cifrado"
            // e.g. "public key" -> "clave pública"
            // e.g. "cold water" -> "agua fría"
            // e.g. "new phone" -> "teléfono nuevo"
            if (i + 1 < rawWords.size) {
                val adjWord = normalizedWords[i]
                val nounWord = normalizedWords[i + 1]

                val adjInfo = ENGLISH_ADJECTIVES[adjWord]
                val nounInfo = ENGLISH_NOUNS[nounWord]

                if (adjInfo != null && nounInfo != null) {
                    val inflectedAdj = inflectSpanishAdjective(
                        base = adjInfo.esBase,
                        isFeminine = nounInfo.isFeminine,
                        isPlural = nounInfo.isPlural,
                        beforeNoun = !adjInfo.isPostNominal
                    )
                    if (adjInfo.isPostNominal) {
                        outputTokens.add("${nounInfo.esWord} $inflectedAdj")
                    } else {
                        outputTokens.add("$inflectedAdj ${nounInfo.esWord}")
                    }
                    hits += 2
                    i += 2
                    continue
                }
            }

            // 4. Determiner + Noun Pattern:
            // e.g. "the key" -> "la clave", "the keys" -> "las claves"
            // e.g. "a house" -> "una casa", "this house" -> "esta casa"
            if (i + 1 < rawWords.size) {
                val det = normalizedWords[i]
                val nounWord = normalizedWords[i + 1]
                val nounInfo = ENGLISH_NOUNS[nounWord]

                if (isEnglishDeterminer(det) && nounInfo != null) {
                    val spanishDet = mapDeterminer(det, nounInfo)
                    outputTokens.add("$spanishDet ${nounInfo.esWord}")
                    hits += 2
                    i += 2
                    continue
                }
            }

            // 5. Subject Pronoun + Verb Conjugation Pair:
            // e.g. "you have" -> "tienes", "we want" -> "queremos", "i can" -> "puedo"
            if (i + 1 < rawWords.size) {
                val pairKey = "${normalizedWords[i]} ${normalizedWords[i + 1]}"
                val conjugated = PRONOUN_VERB_CONJUGATIONS[pairKey]
                if (conjugated != null) {
                    outputTokens.add(conjugated)
                    hits += 2
                    i += 2
                    continue
                }
            }

            // 6. 3-word Question / Modal Auxiliary Structure:
            // e.g. "do you have" -> "tienes", "can you help" -> "puedes ayudar"
            if (i + 2 < rawWords.size) {
                val triKey = "${normalizedWords[i]} ${normalizedWords[i + 1]} ${normalizedWords[i + 2]}"
                val conjugatedTri = PRONOUN_VERB_CONJUGATIONS[triKey]
                if (conjugatedTri != null) {
                    outputTokens.add(conjugatedTri)
                    hits += 3
                    i += 3
                    continue
                }
            }

            // 7. Single word translation
            val token = rawWords[i]
            val prefix = token.takeWhile { !it.isLetterOrDigit() }
            val suffix = token.reversed().takeWhile { !it.isLetterOrDigit() }.reversed()
            val core = token.removePrefix(prefix).removeSuffix(suffix)
            val coreLower = core.lowercase()

            // English possessive: "friend's" -> "del amigo"
            if (coreLower.endsWith("'s") && coreLower.length > 2) {
                val base = coreLower.removeSuffix("'s")
                val baseNoun = ENGLISH_NOUNS[base]
                if (baseNoun != null) {
                    val det = if (baseNoun.isFeminine) "de la" else "del"
                    outputTokens.add("$prefix$det ${baseNoun.esWord}$suffix")
                    hits++
                    i++
                    continue
                }
            }

            val nounMatch = ENGLISH_NOUNS[coreLower]
            val adjMatch = ENGLISH_ADJECTIVES[coreLower]
            val singlePhrase = EN_TO_ES_PHRASES[coreLower]
            val singleWord = EN_TO_ES_WORDS[coreLower]

            val mapped = when {
                nounMatch != null -> nounMatch.esWord
                adjMatch != null -> adjMatch.esBase
                singlePhrase != null -> singlePhrase.trimStart('¿', '¡').trimEnd('?', '!')
                singleWord != null -> singleWord
                else -> lookupEnglishMorphology(coreLower)
            }

            if (mapped != null) {
                hits++
                outputTokens.add("$prefix$mapped$suffix")
            } else {
                outputTokens.add(token)
            }
            i++
        }

        // Apply Determiner Agreement Pass across individual translated tokens
        val agreedTokens = applyDeterminerAgreementToTokens(outputTokens)

        var joined = agreedTokens.joinToString(" ")
            .replace(Regex("\\s+"), " ")
            .trim()

        joined = applySpanishGrammarPolish(joined, punctuation)
        joined = applyLeadingCapitalization(joined, wasCapitalized)

        return joined to hits
    }

    /**
     * Translates a Spanish clause to English with:
     * - Multi-word phrase scanning
     * - Spanish noun + adjective inverted to English adjective + noun
     * - Punctuation polish
     */
    private fun translateSpanishToEnglishClause(clause: String, punctuation: String): Pair<String, Int> {
        val stripped = clause.trimStart('¿', '¡').trim()
        val wasCapitalized = stripped.firstOrNull { it.isLetter() }?.isUpperCase() == true

        val rawWords = stripped.split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (rawWords.isEmpty()) return clause to 0

        val normalizedWords = rawWords.map { word ->
            word.trim { !it.isLetterOrDigit() && it != '\'' }.lowercase()
        }

        val outputTokens = mutableListOf<String>()
        var hits = 0
        var i = 0

        while (i < rawWords.size) {
            // 1. Greedy phrase matching
            var matchedPhrase: String? = null
            var matchedLen = 0
            val maxWindow = minOf(6, rawWords.size - i)
            for (len in maxWindow downTo 2) {
                val candidate = normalizedWords.subList(i, i + len).joinToString(" ")
                val hit = ES_TO_EN_PHRASES[candidate]
                if (hit != null) {
                    matchedPhrase = hit
                    matchedLen = len
                    break
                }
            }

            if (matchedPhrase != null) {
                outputTokens.add(matchedPhrase)
                hits++
                i += matchedLen
                continue
            }

            // 2. Spanish Noun + Adjective Inversion to English Adjective + Noun
            // e.g. "mensaje cifrado" -> "encrypted message"
            // e.g. "clave pública" -> "public key"
            // e.g. "casa nueva" -> "new house"
            if (i + 1 < rawWords.size) {
                val w1 = normalizedWords[i]
                val w2 = normalizedWords[i + 1]

                val enNoun = ES_TO_EN_WORDS[w1] ?: lookupSpanishNounInEn(w1)
                val enAdj = lookupSpanishAdjectiveInEn(w2)

                if (enNoun != null && enAdj != null) {
                    outputTokens.add("$enAdj $enNoun")
                    hits += 2
                    i += 2
                    continue
                }
            }

            // 3. Single Word
            val token = rawWords[i]
            val prefix = token.takeWhile { !it.isLetterOrDigit() }
            val suffix = token.reversed().takeWhile { !it.isLetterOrDigit() }.reversed()
            val core = token.removePrefix(prefix).removeSuffix(suffix).lowercase()

            val singlePhrase = ES_TO_EN_PHRASES[core]
            val singleWord = singlePhrase ?: ES_TO_EN_WORDS[core]

            if (singleWord != null) {
                hits++
                outputTokens.add("$prefix$singleWord$suffix")
            } else {
                outputTokens.add(token)
            }
            i++
        }

        var joined = outputTokens.joinToString(" ")
            .replace(Regex("\\s+"), " ")
            .trim()

        joined = applyLeadingCapitalization(joined, wasCapitalized)
        return joined to hits
    }

    private fun lookupEnglishMorphology(word: String): String? {
        // Gerund (-ing): waiting -> esperando, going -> yendo, doing -> haciendo
        ENGLISH_GERUNDS[word]?.let { return it }

        // Plural (-s, -es)
        if (word.endsWith("s") && word.length > 3) {
            val singular = word.dropLast(1)
            ENGLISH_NOUNS[singular]?.let { return it.esWord + "s" }
            EN_TO_ES_WORDS[singular]?.let { base ->
                if (!base.contains(' ')) return if (base.endsWith("a") || base.endsWith("e") || base.endsWith("o")) "${base}s" else "${base}es"
            }
        }
        if (word.endsWith("es") && word.length > 4) {
            val singular = word.dropLast(2)
            ENGLISH_NOUNS[singular]?.let { return it.esWord + "es" }
            EN_TO_ES_WORDS[singular]?.let { base ->
                if (!base.contains(' ')) return "${base}es"
            }
        }

        // Past tense (-ed)
        if (word.endsWith("ed") && word.length > 4) {
            val stem = word.dropLast(2)
            EN_TO_ES_WORDS[stem]?.let { base ->
                if (base.endsWith("ar")) return base.dropLast(2) + "ado"
                if (base.endsWith("er") || base.endsWith("ir")) return base.dropLast(2) + "ido"
            }
        }

        return null
    }

    /**
     * Inspects adjacent translated tokens in Spanish to fix determiners that precede feminine or plural nouns.
     * e.g., ["el", "clave"] -> ["la", "clave"]
     * e.g., ["el", "casa"] -> ["la", "casa"]
     * e.g., ["el", "claves"] -> ["las", "claves"]
     */
    private fun applyDeterminerAgreementToTokens(tokens: List<String>): List<String> {
        val result = tokens.toMutableList()
        for (idx in 0 until result.size - 1) {
            val current = result[idx].lowercase()
            val next = result[idx + 1].lowercase()

            val isNextFeminine = isSpanishFeminine(next)
            val isNextPlural = isSpanishPlural(next)
            val isNextStressedA = next == "agua" || next == "águila"

            when (current) {
                "el" -> {
                    when {
                        isNextStressedA && !isNextPlural -> {} // "el agua" is correct
                        isNextFeminine && isNextPlural -> result[idx] = "las"
                        isNextFeminine -> result[idx] = "la"
                        isNextPlural -> result[idx] = "los"
                    }
                }
                "un" -> {
                    when {
                        isNextStressedA && !isNextPlural -> {} // "un agua" is correct
                        isNextFeminine && isNextPlural -> result[idx] = "unas"
                        isNextFeminine -> result[idx] = "una"
                        isNextPlural -> result[idx] = "unos"
                    }
                }
                "este" -> {
                    when {
                        isNextFeminine && isNextPlural -> result[idx] = "estas"
                        isNextFeminine -> result[idx] = "esta"
                        isNextPlural -> result[idx] = "estos"
                    }
                }
                "ese" -> {
                    when {
                        isNextFeminine && isNextPlural -> result[idx] = "esas"
                        isNextFeminine -> result[idx] = "esa"
                        isNextPlural -> result[idx] = "esos"
                    }
                }
                "del" -> {
                    when {
                        isNextStressedA && !isNextPlural -> {} // "del agua" is correct
                        isNextFeminine && isNextPlural -> result[idx] = "de las"
                        isNextFeminine -> result[idx] = "de la"
                        isNextPlural -> result[idx] = "de los"
                    }
                }
                "al" -> {
                    when {
                        isNextStressedA && !isNextPlural -> {} // "al agua" is correct
                        isNextFeminine && isNextPlural -> result[idx] = "a las"
                        isNextFeminine -> result[idx] = "a la"
                        isNextPlural -> result[idx] = "a los"
                    }
                }
            }
        }
        return result
    }

    private fun applySpanishGrammarPolish(clause: String, punctuation: String): String {
        var result = clause
            .replace(Regex("\\ba el\\b", RegexOption.IGNORE_CASE), "al")
            .replace(Regex("\\bde el\\b", RegexOption.IGNORE_CASE), "del")
            // Drop redundant subject pronouns before common conjugated verbs
            .replace(Regex("\\byo estoy\\b", RegexOption.IGNORE_CASE), "estoy")
            .replace(Regex("\\byo soy\\b", RegexOption.IGNORE_CASE), "soy")
            .replace(Regex("\\byo tengo\\b", RegexOption.IGNORE_CASE), "tengo")
            .replace(Regex("\\byo quiero\\b", RegexOption.IGNORE_CASE), "quiero")
            .replace(Regex("\\byo necesito\\b", RegexOption.IGNORE_CASE), "necesito")
            .replace(Regex("\\byo puedo\\b", RegexOption.IGNORE_CASE), "puedo")
            .replace(Regex("\\byo voy\\b", RegexOption.IGNORE_CASE), "voy")
            .replace(Regex("\\byo sé\\b", RegexOption.IGNORE_CASE), "sé")
            .replace(Regex("\\byo no\\b", RegexOption.IGNORE_CASE), "no")
            .replace(Regex("\\btú tienes\\b", RegexOption.IGNORE_CASE), "tienes")
            .replace(Regex("\\btú quieres\\b", RegexOption.IGNORE_CASE), "quieres")
            .replace(Regex("\\btú necesitas\\b", RegexOption.IGNORE_CASE), "necesitas")
            .replace(Regex("\\btú puedes\\b", RegexOption.IGNORE_CASE), "puedes")
            .replace(Regex("\\btú sabes\\b", RegexOption.IGNORE_CASE), "sabes")
            .replace(Regex("\\btú vas\\b", RegexOption.IGNORE_CASE), "vas")
            .replace(Regex("\\btú estás\\b", RegexOption.IGNORE_CASE), "estás")
            .replace(Regex("\\btú eres\\b", RegexOption.IGNORE_CASE), "eres")
            .replace(Regex("\\bnosotros tenemos\\b", RegexOption.IGNORE_CASE), "tenemos")
            .replace(Regex("\\bnosotros queremos\\b", RegexOption.IGNORE_CASE), "queremos")
            .replace(Regex("\\bnosotros podemos\\b", RegexOption.IGNORE_CASE), "podemos")
            .replace(Regex("\\bnosotros vamos\\b", RegexOption.IGNORE_CASE), "vamos")
            .replace(Regex("\\bnosotros estamos\\b", RegexOption.IGNORE_CASE), "estamos")
            .replace(Regex("\\s+"), " ")
            .trim()

        if (punctuation.contains('?') && !result.startsWith("¿")) {
            result = "¿$result"
        } else if (punctuation.contains('!') && !result.startsWith("¡")) {
            result = "¡$result"
        }
        return result
    }

    private fun postProcessSentence(text: String, direction: TranslationDirection): String {
        var clean = text
            .replace(Regex("\\s+([.,!?;:])"), "$1")
            .replace(Regex("\\s{2,}"), " ")
            .trim()
        if (direction == TranslationDirection.ES_TO_EN) {
            clean = clean.replace("¿", "").replace("¡", "")
        }
        return clean
    }

    private fun applyLeadingCapitalization(text: String, capitalize: Boolean): String {
        if (!capitalize || text.isEmpty()) return text
        val idx = text.indexOfFirst { it.isLetter() }
        if (idx < 0) return text
        val chars = text.toCharArray()
        chars[idx] = chars[idx].uppercaseChar()
        return String(chars)
    }

    private fun isEnglishDeterminer(word: String): Boolean {
        return word in ENGLISH_DETERMINERS
    }

    private fun isSpanishFeminine(word: String): Boolean {
        if (SPANISH_FEMININE_NOUNS.contains(word)) return true
        if (word.endsWith("ción") || word.endsWith("sión") || word.endsWith("dad") || word.endsWith("tad") || word.endsWith("tud")) return true
        if (word.endsWith("ciones") || word.endsWith("siones") || word.endsWith("dades")) return true
        return false
    }

    private fun isSpanishPlural(word: String): Boolean {
        return word.endsWith("s") && word != "lunes" && word != "martes" && word != "miércoles" && word != "jueves" && word != "viernes"
    }

    private fun lookupSpanishNounInEn(esWord: String): String? {
        for ((en, noun) in ENGLISH_NOUNS) {
            if (noun.esWord.equals(esWord, ignoreCase = true)) return en
        }
        return null
    }

    private fun lookupSpanishAdjectiveInEn(esAdj: String): String? {
        val lower = esAdj.lowercase()
        for ((en, adj) in ENGLISH_ADJECTIVES) {
            val base = adj.esBase.lowercase()
            if (lower == base || lower == "${base}s" ||
                (base.endsWith("o") && (lower == base.dropLast(1) + "a" || lower == base.dropLast(1) + "as" || lower == base.dropLast(1) + "os")) ||
                (base.endsWith("e") && lower == "${base}s")
            ) {
                return en
            }
        }
        return null
    }
}

// -------------------------------------------------------------------------------------------------
// Grammar Data Structures & Mappings
// -------------------------------------------------------------------------------------------------

data class NounInfo(
    val esWord: String,
    val isFeminine: Boolean,
    val isPlural: Boolean = false,
    val isStressedA: Boolean = false
)

data class AdjInfo(
    val esBase: String,
    val isPostNominal: Boolean = true
)

private fun inflectSpanishAdjective(
    base: String,
    isFeminine: Boolean,
    isPlural: Boolean,
    beforeNoun: Boolean = false
): String {
    if (base == "bueno") {
        return when {
            beforeNoun && !isFeminine && !isPlural -> "buen"
            isFeminine && isPlural -> "buenas"
            isFeminine -> "buena"
            isPlural -> "buenos"
            else -> "bueno"
        }
    }
    if (base == "malo") {
        return when {
            beforeNoun && !isFeminine && !isPlural -> "mal"
            isFeminine && isPlural -> "malas"
            isFeminine -> "mala"
            isPlural -> "malos"
            else -> "malo"
        }
    }
    if (base == "grande" && beforeNoun && !isPlural) {
        return "gran"
    }

    if (base.endsWith("o")) {
        val stem = base.dropLast(1)
        return when {
            isFeminine && isPlural -> stem + "as"
            isFeminine -> stem + "a"
            isPlural -> stem + "os"
            else -> base
        }
    } else if (base.endsWith("z")) {
        return if (isPlural) base.dropLast(1) + "ces" else base
    } else if (base.endsWith("e") || base.endsWith("l") || base.endsWith("r") || base.endsWith("n")) {
        return if (isPlural) {
            if (base.endsWith("e")) "${base}s" else "${base}es"
        } else {
            base
        }
    }
    return if (isPlural) "${base}s" else base
}

private fun mapDeterminer(det: String, noun: NounInfo): String {
    val lower = det.lowercase()
    return when (lower) {
        "the", "el", "la", "los", "las" -> {
            when {
                noun.isStressedA && !noun.isPlural -> "el" // "el agua"
                noun.isFeminine && noun.isPlural -> "las"
                noun.isFeminine -> "la"
                noun.isPlural -> "los"
                else -> "el"
            }
        }
        "a", "an", "un", "una", "unos", "unas" -> {
            when {
                noun.isStressedA && !noun.isPlural -> "un"
                noun.isFeminine && noun.isPlural -> "unas"
                noun.isFeminine -> "una"
                noun.isPlural -> "unos"
                else -> "un"
            }
        }
        "this", "este", "esta", "estos", "estas" -> {
            when {
                noun.isFeminine && noun.isPlural -> "estas"
                noun.isFeminine -> "esta"
                noun.isPlural -> "estos"
                else -> "este"
            }
        }
        "that", "ese", "esa", "esos", "esas" -> {
            when {
                noun.isFeminine && noun.isPlural -> "esas"
                noun.isFeminine -> "esa"
                noun.isPlural -> "esos"
                else -> "ese"
            }
        }
        "these" -> if (noun.isFeminine) "estas" else "estos"
        "those" -> if (noun.isFeminine) "esas" else "esos"
        "my", "mi", "mis" -> if (noun.isPlural) "mis" else "mi"
        "your", "tu", "tus" -> if (noun.isPlural) "tus" else "tu"
        "our", "nuestro", "nuestra" -> {
            when {
                noun.isFeminine && noun.isPlural -> "nuestras"
                noun.isFeminine -> "nuestra"
                noun.isPlural -> "nuestros"
                else -> "nuestro"
            }
        }
        "his", "her", "their", "its", "su", "sus" -> if (noun.isPlural) "sus" else "su"
        "all" -> {
            when {
                noun.isFeminine && noun.isPlural -> "todas las"
                noun.isFeminine -> "toda la"
                noun.isPlural -> "todos los"
                else -> "todo el"
            }
        }
        "some" -> {
            when {
                noun.isFeminine && noun.isPlural -> "algunas"
                noun.isFeminine -> "alguna"
                noun.isPlural -> "algunos"
                else -> "algún"
            }
        }
        "another" -> if (noun.isFeminine) "otra" else "otro"
        "each", "every" -> "cada"
        else -> det
    }
}

private val ENGLISH_DETERMINERS = setOf(
    "the", "a", "an", "this", "that", "these", "those",
    "my", "your", "his", "her", "our", "their", "its",
    "all", "some", "any", "another", "each", "every"
)

private val EN_CONTRACTIONS = listOf(
    Regex("\\bi'm\\b", RegexOption.IGNORE_CASE) to "i am",
    Regex("\\byou're\\b", RegexOption.IGNORE_CASE) to "you are",
    Regex("\\bhe's\\b", RegexOption.IGNORE_CASE) to "he is",
    Regex("\\bshe's\\b", RegexOption.IGNORE_CASE) to "she is",
    Regex("\\bit's\\b", RegexOption.IGNORE_CASE) to "it is",
    Regex("\\bwe're\\b", RegexOption.IGNORE_CASE) to "we are",
    Regex("\\bthey're\\b", RegexOption.IGNORE_CASE) to "they are",
    Regex("\\bthat's\\b", RegexOption.IGNORE_CASE) to "that is",
    Regex("\\bthere's\\b", RegexOption.IGNORE_CASE) to "there is",
    Regex("\\bwhat's\\b", RegexOption.IGNORE_CASE) to "what is",
    Regex("\\bwhere's\\b", RegexOption.IGNORE_CASE) to "where is",
    Regex("\\bwho's\\b", RegexOption.IGNORE_CASE) to "who is",
    Regex("\\bhow's\\b", RegexOption.IGNORE_CASE) to "how is",
    Regex("\\bdon't\\b", RegexOption.IGNORE_CASE) to "do not",
    Regex("\\bdoesn't\\b", RegexOption.IGNORE_CASE) to "does not",
    Regex("\\bdidn't\\b", RegexOption.IGNORE_CASE) to "did not",
    Regex("\\bcan't\\b", RegexOption.IGNORE_CASE) to "can not",
    Regex("\\bcannot\\b", RegexOption.IGNORE_CASE) to "can not",
    Regex("\\bwon't\\b", RegexOption.IGNORE_CASE) to "will not",
    Regex("\\bwouldn't\\b", RegexOption.IGNORE_CASE) to "would not",
    Regex("\\bshouldn't\\b", RegexOption.IGNORE_CASE) to "should not",
    Regex("\\bcouldn't\\b", RegexOption.IGNORE_CASE) to "could not",
    Regex("\\bisn't\\b", RegexOption.IGNORE_CASE) to "is not",
    Regex("\\baren't\\b", RegexOption.IGNORE_CASE) to "are not",
    Regex("\\bwasn't\\b", RegexOption.IGNORE_CASE) to "was not",
    Regex("\\bweren't\\b", RegexOption.IGNORE_CASE) to "were not",
    Regex("\\bhaven't\\b", RegexOption.IGNORE_CASE) to "have not",
    Regex("\\bhasn't\\b", RegexOption.IGNORE_CASE) to "has not",
    Regex("\\bi'll\\b", RegexOption.IGNORE_CASE) to "i will",
    Regex("\\byou'll\\b", RegexOption.IGNORE_CASE) to "you will",
    Regex("\\bhe'll\\b", RegexOption.IGNORE_CASE) to "he will",
    Regex("\\bshe'll\\b", RegexOption.IGNORE_CASE) to "she will",
    Regex("\\bwe'll\\b", RegexOption.IGNORE_CASE) to "we will",
    Regex("\\bthey'll\\b", RegexOption.IGNORE_CASE) to "they will",
    Regex("\\bit'll\\b", RegexOption.IGNORE_CASE) to "it will",
    Regex("\\bi've\\b", RegexOption.IGNORE_CASE) to "i have",
    Regex("\\byou've\\b", RegexOption.IGNORE_CASE) to "you have",
    Regex("\\bwe've\\b", RegexOption.IGNORE_CASE) to "we have",
    Regex("\\bthey've\\b", RegexOption.IGNORE_CASE) to "they have",
    Regex("\\bi'd\\b", RegexOption.IGNORE_CASE) to "i would",
    Regex("\\byou'd\\b", RegexOption.IGNORE_CASE) to "you would",
    Regex("\\blet's\\b", RegexOption.IGNORE_CASE) to "let us",
    Regex("\\bwanna\\b", RegexOption.IGNORE_CASE) to "want to",
    Regex("\\bgonna\\b", RegexOption.IGNORE_CASE) to "going to",
    Regex("\\bgotta\\b", RegexOption.IGNORE_CASE) to "have to",
    Regex("\\blemme\\b", RegexOption.IGNORE_CASE) to "let me",
    Regex("\\bu\\b", RegexOption.IGNORE_CASE) to "you",
    Regex("\\bur\\b", RegexOption.IGNORE_CASE) to "your",
    Regex("\\br\\b", RegexOption.IGNORE_CASE) to "are",
    Regex("\\bpls\\b", RegexOption.IGNORE_CASE) to "please",
    Regex("\\bplz\\b", RegexOption.IGNORE_CASE) to "please",
    Regex("\\bthx\\b", RegexOption.IGNORE_CASE) to "thanks",
    Regex("\\bty\\b", RegexOption.IGNORE_CASE) to "thank you",
    Regex("\\bidk\\b", RegexOption.IGNORE_CASE) to "i do not know"
)

private val ENGLISH_GERUNDS = mapOf(
    "waiting" to "esperando",
    "going" to "yendo",
    "doing" to "haciendo",
    "coming" to "viniendo",
    "eating" to "comiendo",
    "drinking" to "bebiendo",
    "talking" to "hablando",
    "speaking" to "hablando",
    "writing" to "escribiendo",
    "reading" to "leyendo",
    "sending" to "enviando",
    "calling" to "llamando",
    "working" to "trabajando",
    "looking" to "mirando",
    "watching" to "viendo",
    "sleeping" to "durmiendo",
    "leaving" to "saliendo",
    "staying" to "quedando",
    "encrypting" to "cifrando",
    "decrypting" to "descifrando"
)

private val ENGLISH_ADJECTIVES = mapOf(
    "encrypted" to AdjInfo("cifrado", isPostNominal = true),
    "decrypted" to AdjInfo("descifrado", isPostNominal = true),
    "public" to AdjInfo("público", isPostNominal = true),
    "private" to AdjInfo("privado", isPostNominal = true),
    "secret" to AdjInfo("secreto", isPostNominal = true),
    "verified" to AdjInfo("verificado", isPostNominal = true),
    "new" to AdjInfo("nuevo", isPostNominal = true),
    "old" to AdjInfo("viejo", isPostNominal = true),
    "cold" to AdjInfo("frío", isPostNominal = true),
    "hot" to AdjInfo("caliente", isPostNominal = true),
    "warm" to AdjInfo("cálido", isPostNominal = true),
    "fast" to AdjInfo("rápido", isPostNominal = true),
    "slow" to AdjInfo("lento", isPostNominal = true),
    "good" to AdjInfo("bueno", isPostNominal = false),
    "bad" to AdjInfo("malo", isPostNominal = false),
    "great" to AdjInfo("gran", isPostNominal = false),
    "big" to AdjInfo("grande", isPostNominal = true),
    "small" to AdjInfo("pequeño", isPostNominal = true),
    "safe" to AdjInfo("seguro", isPostNominal = true),
    "secure" to AdjInfo("seguro", isPostNominal = true),
    "ready" to AdjInfo("listo", isPostNominal = true),
    "busy" to AdjInfo("ocupado", isPostNominal = true),
    "free" to AdjInfo("libre", isPostNominal = true),
    "available" to AdjInfo("disponible", isPostNominal = true),
    "important" to AdjInfo("importante", isPostNominal = true),
    "urgent" to AdjInfo("urgente", isPostNominal = true),
    "easy" to AdjInfo("fácil", isPostNominal = true),
    "hard" to AdjInfo("difícil", isPostNominal = true),
    "correct" to AdjInfo("correcto", isPostNominal = true),
    "wrong" to AdjInfo("incorrecto", isPostNominal = true),
    "true" to AdjInfo("verdadero", isPostNominal = true),
    "false" to AdjInfo("falso", isPostNominal = true),
    "tired" to AdjInfo("cansado", isPostNominal = true),
    "happy" to AdjInfo("feliz", isPostNominal = true),
    "sad" to AdjInfo("triste", isPostNominal = true),
    "open" to AdjInfo("abierto", isPostNominal = true),
    "closed" to AdjInfo("cerrado", isPostNominal = true),
    "white" to AdjInfo("blanco", isPostNominal = true),
    "black" to AdjInfo("negro", isPostNominal = true),
    "red" to AdjInfo("rojo", isPostNominal = true),
    "blue" to AdjInfo("azul", isPostNominal = true),
    "green" to AdjInfo("verde", isPostNominal = true)
)

private val ENGLISH_NOUNS = mapOf(
    // Security & App specific
    "key" to NounInfo("clave", isFeminine = true),
    "keys" to NounInfo("claves", isFeminine = true, isPlural = true),
    "password" to NounInfo("contraseña", isFeminine = true),
    "passwords" to NounInfo("contraseñas", isFeminine = true, isPlural = true),
    "pin" to NounInfo("pin", isFeminine = false),
    "message" to NounInfo("mensaje", isFeminine = false),
    "messages" to NounInfo("mensajes", isFeminine = false, isPlural = true),
    "code" to NounInfo("código", isFeminine = false),
    "codes" to NounInfo("códigos", isFeminine = false, isPlural = true),
    "phone" to NounInfo("teléfono", isFeminine = false),
    "phones" to NounInfo("teléfonos", isFeminine = false, isPlural = true),
    "vault" to NounInfo("bóveda", isFeminine = true),
    "app" to NounInfo("aplicación", isFeminine = true),
    "apps" to NounInfo("aplicaciones", isFeminine = true, isPlural = true),
    "application" to NounInfo("aplicación", isFeminine = true),
    "applications" to NounInfo("aplicaciones", isFeminine = true, isPlural = true),
    "keyboard" to NounInfo("teclado", isFeminine = false),
    "screen" to NounInfo("pantalla", isFeminine = true),
    "clipboard" to NounInfo("portapapeles", isFeminine = false),
    "secret" to NounInfo("secreto", isFeminine = false),
    "secrets" to NounInfo("secretos", isFeminine = false, isPlural = true),
    "privacy" to NounInfo("privacidad", isFeminine = true),
    "security" to NounInfo("seguridad", isFeminine = true),
    "chat" to NounInfo("chat", isFeminine = false),
    "word" to NounInfo("palabra", isFeminine = true),
    "words" to NounInfo("palabras", isFeminine = true, isPlural = true),
    "letter" to NounInfo("carta", isFeminine = true),
    "letters" to NounInfo("cartas", isFeminine = true, isPlural = true),
    "address" to NounInfo("dirección", isFeminine = true),
    "addresses" to NounInfo("direcciones", isFeminine = true, isPlural = true),
    "number" to NounInfo("número", isFeminine = false),
    "numbers" to NounInfo("números", isFeminine = false, isPlural = true),

    // Everyday Life & Places
    "house" to NounInfo("casa", isFeminine = true),
    "houses" to NounInfo("casas", isFeminine = true, isPlural = true),
    "home" to NounInfo("casa", isFeminine = true),
    "room" to NounInfo("habitación", isFeminine = true),
    "rooms" to NounInfo("habitaciones", isFeminine = true, isPlural = true),
    "bathroom" to NounInfo("baño", isFeminine = false),
    "city" to NounInfo("ciudad", isFeminine = true),
    "cities" to NounInfo("ciudades", isFeminine = true, isPlural = true),
    "street" to NounInfo("calle", isFeminine = true),
    "streets" to NounInfo("calles", isFeminine = true, isPlural = true),
    "store" to NounInfo("tienda", isFeminine = true),
    "stores" to NounInfo("tiendas", isFeminine = true, isPlural = true),
    "office" to NounInfo("oficina", isFeminine = true),
    "school" to NounInfo("escuela", isFeminine = true),
    "coffee shop" to NounInfo("cafetería", isFeminine = true),
    "place" to NounInfo("lugar", isFeminine = false),
    "places" to NounInfo("lugares", isFeminine = false, isPlural = true),
    "car" to NounInfo("coche", isFeminine = false),
    "cars" to NounInfo("coches", isFeminine = false, isPlural = true),
    "bus" to NounInfo("autobús", isFeminine = false),
    "train" to NounInfo("tren", isFeminine = false),
    "water" to NounInfo("agua", isFeminine = true, isStressedA = true),
    "coffee" to NounInfo("café", isFeminine = false),
    "food" to NounInfo("comida", isFeminine = true),
    "meeting" to NounInfo("reunión", isFeminine = true),
    "meetings" to NounInfo("reuniones", isFeminine = true, isPlural = true),
    "family" to NounInfo("familia", isFeminine = true),
    "friend" to NounInfo("amigo", isFeminine = false),
    "friends" to NounInfo("amigos", isFeminine = false, isPlural = true),
    "question" to NounInfo("pregunta", isFeminine = true),
    "questions" to NounInfo("preguntas", isFeminine = true, isPlural = true),
    "answer" to NounInfo("respuesta", isFeminine = true),
    "answers" to NounInfo("respuestas", isFeminine = true, isPlural = true),
    "idea" to NounInfo("idea", isFeminine = true),
    "ideas" to NounInfo("ideas", isFeminine = true, isPlural = true),
    "problem" to NounInfo("problema", isFeminine = false), // "el problema" in Spanish
    "problems" to NounInfo("problemas", isFeminine = false, isPlural = true),
    "day" to NounInfo("día", isFeminine = false), // "el día"
    "days" to NounInfo("días", isFeminine = false, isPlural = true),
    "night" to NounInfo("noche", isFeminine = true),
    "nights" to NounInfo("noches", isFeminine = true, isPlural = true),
    "morning" to NounInfo("mañana", isFeminine = true),
    "afternoon" to NounInfo("tarde", isFeminine = true),
    "evening" to NounInfo("noche", isFeminine = true),
    "week" to NounInfo("semana", isFeminine = true),
    "weeks" to NounInfo("semanas", isFeminine = true, isPlural = true),
    "month" to NounInfo("mes", isFeminine = false),
    "months" to NounInfo("meses", isFeminine = false, isPlural = true),
    "year" to NounInfo("año", isFeminine = false),
    "years" to NounInfo("años", isFeminine = false, isPlural = true),
    "hour" to NounInfo("hora", isFeminine = true),
    "hours" to NounInfo("horas", isFeminine = true, isPlural = true),
    "minute" to NounInfo("minuto", isFeminine = false),
    "minutes" to NounInfo("minutos", isFeminine = false, isPlural = true),
    "money" to NounInfo("dinero", isFeminine = false),
    "price" to NounInfo("precio", isFeminine = false),
    "help" to NounInfo("ayuda", isFeminine = true),
    "news" to NounInfo("noticias", isFeminine = true, isPlural = true),
    "photo" to NounInfo("foto", isFeminine = true),
    "photos" to NounInfo("fotos", isFeminine = true, isPlural = true),
    "picture" to NounInfo("foto", isFeminine = true),
    "pictures" to NounInfo("fotos", isFeminine = true, isPlural = true),
    "woman" to NounInfo("mujer", isFeminine = true),
    "women" to NounInfo("mujeres", isFeminine = true, isPlural = true),
    "man" to NounInfo("hombre", isFeminine = false),
    "men" to NounInfo("hombres", isFeminine = false, isPlural = true),
    "person" to NounInfo("persona", isFeminine = true),
    "people" to NounInfo("gente", isFeminine = true)
)

private val SPANISH_FEMININE_NOUNS = setOf(
    "clave", "claves", "casa", "casas", "familia", "familias", "comida", "comidas",
    "reunión", "reuniones", "ciudad", "ciudades", "calle", "calles", "noche", "noches",
    "tarde", "tardes", "mañana", "mañanas", "música", "película", "películas",
    "pregunta", "preguntas", "idea", "ideas", "persona", "personas", "mujer", "mujeres",
    "contraseña", "contraseñas", "pantalla", "pantallas", "aplicación", "aplicaciones",
    "palabra", "palabras", "carta", "cartas", "habitación", "habitaciones",
    "cafetería", "cafeterías", "tienda", "tiendas", "verdad", "verdades", "ayuda",
    "hora", "horas", "semana", "semanas", "foto", "fotos", "gente", "vida", "vidas",
    "cosa", "cosas", "puerta", "puertas", "ventana", "ventanas", "mesa", "mesas",
    "escuela", "escuelas", "oficina", "oficinas", "seguridad", "privacidad",
    "libertad", "paz", "luz", "luces", "voz", "voces", "parte", "partes",
    "cuenta", "cuentas", "orden", "órdenes", "razón", "razones", "información",
    "dirección", "direcciones", "estación", "estaciones", "bóveda", "bóvedas",
    "mano", "manos", "noticia", "noticias", "respuesta", "respuestas"
)

private val PRONOUN_VERB_CONJUGATIONS = mapOf(
    // have
    "i have" to "tengo", "you have" to "tienes", "he has" to "tiene", "she has" to "tiene", "it has" to "tiene",
    "we have" to "tenemos", "they have" to "tienen",
    "i do not have" to "no tengo", "you do not have" to "no tienes", "we do not have" to "no tenemos", "they do not have" to "no tienen",
    "i had" to "tenía", "you had" to "tenías", "we had" to "teníamos",

    // want
    "i want" to "quiero", "you want" to "quieres", "he wants" to "quiere", "she wants" to "quiere",
    "we want" to "queremos", "they want" to "quieren",
    "i do not want" to "no quiero", "you do not want" to "no quieres", "we do not want" to "no queremos", "they do not want" to "no quieren",

    // need
    "i need" to "necesito", "you need" to "necesitas", "he needs" to "necesita", "she needs" to "necesita",
    "we need" to "necesitamos", "they need" to "necesitan",
    "i do not need" to "no necesito", "you do not need" to "no necesitas", "we do not need" to "no necesitamos", "they do not need" to "no necesitan",

    // can
    "i can" to "puedo", "you can" to "puedes", "he can" to "puede", "she can" to "puede",
    "we can" to "podemos", "they can" to "pueden",
    "i cannot" to "no puedo", "you cannot" to "no puedes", "he cannot" to "no puede", "she cannot" to "no puede",
    "we cannot" to "no podemos", "they cannot" to "no pueden",
    "i can not" to "no puedo", "you can not" to "no puedes", "we can not" to "no podemos", "they can not" to "no pueden",

    // know
    "i know" to "sé", "you know" to "sabes", "he knows" to "sabe", "she knows" to "sabe",
    "we know" to "sabemos", "they know" to "saben",
    "i do not know" to "no sé", "you do not know" to "no sabes", "we do not know" to "no sabemos",

    // think
    "i think" to "pienso", "you think" to "piensas", "he thinks" to "piensa", "she thinks" to "piensa",
    "we think" to "pensamos", "they think" to "piensan",
    "i do not think so" to "no lo creo", "i think so" to "creo que sí",

    // understand
    "i understand" to "entiendo", "you understand" to "entiendes", "we understand" to "entendemos", "they understand" to "entienden",
    "i do not understand" to "no entiendo", "you do not understand" to "no entiendes",

    // see
    "i see" to "veo", "you see" to "ves", "we see" to "vemos", "they see" to "ven",
    "i saw" to "vi", "you saw" to "viste", "we saw" to "vimos",

    // be (estar / ser)
    "i am" to "estoy", "you are" to "estás", "he is" to "está", "she is" to "está", "it is" to "es",
    "we are" to "estamos", "they are" to "están",
    "i am not" to "no estoy", "you are not" to "no estás", "we are not" to "no estamos", "they are not" to "no están", "it is not" to "no es",
    "i was" to "estaba", "you were" to "estabas", "we were" to "estábamos", "they were" to "estaban",

    // go
    "i go" to "voy", "you go" to "vas", "we go" to "vamos", "they go" to "van",
    "i went" to "fui", "you went" to "fuiste", "we went" to "fuimos", "they went" to "fueron",

    // like & love
    "i like" to "me gusta", "you like" to "te gusta", "we like" to "nos gusta", "they like" to "les gusta",
    "i do not like" to "no me gusta", "you do not like" to "no te gusta",
    "i love you" to "te quiero", "i miss you" to "te extraño",

    // Questions / Auxiliary combinations
    "do you have" to "tienes", "do you want" to "quieres", "do you need" to "necesitas", "do you know" to "sabes",
    "do you think" to "piensas", "do you understand" to "entiendes", "do you speak" to "hablas", "do you see" to "ves",
    "can you" to "puedes", "could you" to "podrías", "are you" to "estás", "will you" to "vas a",
    "did you see" to "viste", "did you get" to "recibiste", "did you find" to "encontraste", "did you know" to "sabías"
)

private val EN_TO_ES_PHRASES = mapOf(
    // Greetings & Farewells
    "hello" to "hola",
    "hi" to "hola",
    "hey" to "hola",
    "good morning" to "buenos días",
    "good afternoon" to "buenas tardes",
    "good evening" to "buenas noches",
    "good night" to "buenas noches",
    "how are you" to "¿cómo estás?",
    "how are you doing" to "¿cómo te va?",
    "how is it going" to "¿cómo te va?",
    "how have you been" to "¿cómo has estado?",
    "long time no see" to "cuánto tiempo sin verte",
    "nice to see you" to "qué bueno verte",
    "what's up" to "¿qué tal?",
    "what is up" to "¿qué tal?",
    "i am fine" to "estoy bien",
    "i am good" to "estoy bien",
    "doing good" to "muy bien",
    "very good" to "muy bien",
    "nice to meet you" to "mucho gusto",
    "see you later" to "hasta luego",
    "see you soon" to "hasta pronto",
    "see you tomorrow" to "hasta mañana",
    "see you tonight" to "nos vemos esta noche",
    "see you there" to "nos vemos allí",
    "see you" to "nos vemos",
    "talk to you later" to "hablamos luego",
    "talk to you soon" to "hablamos pronto",
    "goodbye" to "adiós",
    "bye" to "adiós",
    "have a good day" to "que tengas un buen día",
    "have a nice day" to "que tengas un buen día",
    "have a great day" to "que tengas un excelente día",
    "have a good weekend" to "buen fin de semana",
    "have a safe trip" to "buen viaje",
    "good luck" to "buena suerte",
    "take care" to "cuídate",

    // Polite & Everyday Expressions
    "thank you" to "gracias",
    "thanks" to "gracias",
    "thank you very much" to "muchas gracias",
    "thank you so much" to "muchísimas gracias",
    "thanks a lot" to "muchas gracias",
    "please" to "por favor",
    "you are welcome" to "de nada",
    "you're welcome" to "de nada",
    "no problem" to "sin problema",
    "no worries" to "no te preocupes",
    "do not worry" to "no te preocupes",
    "sorry" to "lo siento",
    "i am sorry" to "lo siento",
    "excuse me" to "disculpa",
    "of course" to "por supuesto",
    "sounds good" to "suena bien",
    "sounds great" to "suena genial",
    "that is fine" to "está bien",
    "that is good" to "eso está bien",
    "good idea" to "buena idea",
    "good job" to "buen trabajo",
    "yes" to "sí",
    "no" to "no",
    "maybe" to "tal vez",
    "i think so" to "creo que sí",
    "i do not think so" to "no lo creo",
    "i do not know" to "no sé",
    "i don't know" to "no sé",
    "i do not understand" to "no entiendo",
    "i understand" to "entiendo",
    "i agree" to "estoy de acuerdo",
    "i appreciate it" to "te lo agradezco",

    // Questions & Messaging
    "what is your name" to "¿cómo te llamas?",
    "my name is" to "me llamo",
    "where are you" to "¿dónde estás?",
    "where are you going" to "¿a dónde vas?",
    "where are we going" to "¿a dónde vamos?",
    "where is" to "dónde está",
    "where are" to "dónde están",
    "what time is it" to "¿qué hora es?",
    "what time does it start" to "¿a qué hora empieza?",
    "what time" to "a qué hora",
    "how much is it" to "¿cuánto cuesta?",
    "how much does it cost" to "¿cuánto cuesta?",
    "how long will it take" to "¿cuánto tiempo tardará?",
    "how much" to "cuánto",
    "how many" to "cuántos",
    "how long" to "cuánto tiempo",
    "what do you want" to "¿qué quieres?",
    "what do you need" to "¿qué necesitas?",
    "what do you think" to "¿qué piensas?",
    "what are you doing" to "¿qué estás haciendo?",
    "what are you up to" to "¿qué estás haciendo?",
    "are you ready" to "¿estás listo?",
    "are you coming" to "¿vienes?",
    "are you okay" to "¿estás bien?",
    "are you ok" to "¿estás bien?",
    "are you here" to "¿estás aquí?",
    "are you there" to "¿estás ahí?",
    "are you free" to "¿estás libre?",
    "are you busy" to "¿estás ocupado?",
    "do you speak english" to "¿hablas inglés?",
    "do you speak spanish" to "¿hablas español?",
    "can you help me" to "¿puedes ayudarme?",
    "could you help me" to "¿podrías ayudarme?",
    "can you send me" to "¿puedes enviarme",
    "can you give me" to "¿puedes darme",
    "can you tell me" to "¿puedes decirme",
    "can you call me" to "¿puedes llamarme",
    "could you please" to "podrías por favor",
    "would you mind" to "te importaría",
    "did you get" to "¿recibiste",
    "did you see" to "¿viste",
    "do you want to" to "quieres",
    "do you want" to "quieres",
    "do you have" to "tienes",
    "do you need" to "necesitas",
    "do you know" to "sabes",
    "can i help you" to "¿puedo ayudarte?",
    "can we meet" to "¿podemos vernos?",

    // Multi-word Grammar & Verb Chunks
    "i am going to" to "voy a",
    "you are going to" to "vas a",
    "we are going to" to "vamos a",
    "i am not going to" to "no voy a",
    "i have to" to "tengo que",
    "you have to" to "tienes que",
    "we have to" to "tenemos que",
    "i need to" to "necesito",
    "you need to" to "necesitas",
    "i want to" to "quiero",
    "you want to" to "quieres",
    "we want to" to "queremos",
    "i would like to" to "me gustaría",
    "i would like" to "me gustaría",
    "would you like" to "te gustaría",
    "i do not have" to "no tengo",
    "i do not want" to "no quiero",
    "i do not need" to "no necesito",
    "i do not like" to "no me gusta",
    "i like" to "me gusta",
    "i love you" to "te quiero",
    "i miss you" to "te extraño",
    "i am not" to "no estoy",
    "i am at" to "estoy en",
    "i am in" to "estoy en",
    "i am" to "estoy",
    "you are not" to "no estás",
    "you are" to "estás",
    "we are" to "estamos",
    "they are" to "están",
    "it is not" to "no es",
    "it is" to "es",
    "that is" to "eso es",
    "there is" to "hay",
    "there are" to "hay",
    "i will be there" to "estaré allí",
    "i will be" to "estaré",
    "i will call you" to "te llamaré",
    "i will text you" to "te escribiré",
    "i will send" to "enviaré",
    "i will" to "voy a",
    "do not" to "no",
    "does not" to "no",
    "did not" to "no",
    "can not" to "no puedo",
    "cannot" to "no puedo",
    "can you" to "puedes",
    "could you" to "podrías",
    "let us" to "vamos a",

    // Infinitives ("to + verb")
    "to go" to "ir",
    "to come" to "venir",
    "to see" to "ver",
    "to meet" to "vernos",
    "to talk" to "hablar",
    "to speak" to "hablar",
    "to eat" to "comer",
    "to drink" to "beber",
    "to buy" to "comprar",
    "to send" to "enviar",
    "to read" to "leer",
    "to write" to "escribir",
    "to help" to "ayudar",
    "to know" to "saber",
    "to work" to "trabajar",
    "to sleep" to "dormir",
    "to leave" to "salir",
    "to stay" to "quedarme",
    "to call" to "llamar",
    "to wait" to "esperar",
    "to find" to "encontrar",
    "to check" to "revisar",
    "to open" to "abrir",
    "to close" to "cerrar",
    "to lock" to "bloquear",
    "to unlock" to "desbloquear",
    "to encrypt" to "cifrar",
    "to decrypt" to "descifrar",

    // Status, Places & Time
    "on my way" to "en camino",
    "on the way" to "en camino",
    "running late" to "llego tarde",
    "almost there" to "casi llego",
    "be right back" to "ya vuelvo",
    "right now" to "ahora mismo",
    "at home" to "en casa",
    "at work" to "en el trabajo",
    "at the office" to "en la oficina",
    "in the morning" to "por la mañana",
    "in the afternoon" to "por la tarde",
    "in the evening" to "por la noche",
    "at night" to "por la noche",
    "this morning" to "esta mañana",
    "this afternoon" to "esta tarde",
    "tonight" to "esta noche",
    "tomorrow morning" to "mañana por la mañana",
    "tomorrow afternoon" to "mañana por la tarde",
    "tomorrow night" to "mañana por la noche",
    "next week" to "la próxima semana",
    "coffee shop" to "cafetería",
    "the bathroom" to "el baño",
    "the airport" to "el aeropuerto",
    "the hotel" to "el hotel",
    "the hospital" to "el hospital",
    "cold water" to "agua fría",
    "hot coffee" to "café caliente",
    "let me know" to "avísame",
    "let me know when" to "avísame cuando",
    "let me know if" to "avísame si",
    "tell me" to "dime",
    "send me" to "envíame",
    "call me" to "llámame",
    "text me" to "escríbeme",
    "wait for me" to "espérame",
    "meet me" to "encuéntrame",
    "check this out" to "mira esto",
    "don't tell anyone" to "no se lo digas a nadie",
    "do not tell anyone" to "no se lo digas a nadie",
    "keep it secret" to "mantenlo en secreto",

    // Privacy, Encryption & Cboard
    "public key" to "clave pública",
    "public keys" to "claves públicas",
    "private key" to "clave privada",
    "private keys" to "claves privadas",
    "secret key" to "clave secreta",
    "secret keys" to "claves secretas",
    "secret code" to "código secreto",
    "secret message" to "mensaje secreto",
    "encrypted message" to "mensaje cifrado",
    "encrypted messages" to "mensajes cifrados",
    "encrypted keys" to "claves cifradas",
    "decrypted message" to "mensaje descifrado",
    "message encrypted" to "mensaje cifrado",
    "key verified" to "clave verificada",
    "scan my qr" to "escanea mi qr",
    "qr code" to "código qr",
    "zero knowledge" to "conocimiento cero",
    "hyper encrypt" to "hípercifrar",
    "copy to clipboard" to "copiar al portapapeles",
    "copied to clipboard" to "copiado al portapapeles"
)

private val ES_TO_EN_EXPLICIT_PHRASES = mapOf(
    "buenos días" to "good morning",
    "buenas tardes" to "good afternoon",
    "buenas noches" to "good night",
    "cómo estás" to "how are you",
    "cómo te va" to "how is it going",
    "qué tal" to "what's up",
    "estoy bien" to "I am fine",
    "muy bien" to "very good",
    "mucho gusto" to "nice to meet you",
    "muchas gracias" to "thank you very much",
    "muchísimas gracias" to "thank you so much",
    "de nada" to "you are welcome",
    "por favor" to "please",
    "lo siento" to "I am sorry",
    "disculpa" to "excuse me",
    "sin problema" to "no problem",
    "no te preocupes" to "don't worry",
    "por supuesto" to "of course",
    "suena bien" to "sounds good",
    "suena genial" to "sounds great",
    "está bien" to "that is fine",
    "buena idea" to "good idea",
    "buena suerte" to "good luck",
    "cuídate" to "take care",
    "hasta luego" to "see you later",
    "hasta pronto" to "see you soon",
    "hasta mañana" to "see you tomorrow",
    "nos vemos" to "see you",
    "hablamos luego" to "talk to you later",
    "no sé" to "I don't know",
    "no entiendo" to "I don't understand",
    "no puedo" to "I can't",
    "no quiero" to "I don't want",
    "no tengo" to "I don't have",
    "no necesito" to "I don't need",
    "me gusta" to "I like",
    "no me gusta" to "I don't like",
    "te quiero" to "I love you",
    "te extraño" to "I miss you",
    "cómo te llamas" to "what is your name",
    "me llamo" to "my name is",
    "dónde estás" to "where are you",
    "dónde está" to "where is",
    "qué hora es" to "what time is it",
    "cuánto cuesta" to "how much does it cost",
    "qué haces" to "what are you doing",
    "qué estás haciendo" to "what are you doing",
    "estás listo" to "are you ready",
    "estás bien" to "are you okay",
    "hablas inglés" to "do you speak English",
    "hablas español" to "do you speak Spanish",
    "puedes ayudarme" to "can you help me",
    "voy a" to "I am going to",
    "tengo que" to "I have to",
    "necesito" to "I need",
    "quiero" to "I want",
    "estoy en" to "I am at",
    "en camino" to "on my way",
    "llego tarde" to "running late",
    "ya vuelvo" to "be right back",
    "ahora mismo" to "right now",
    "en casa" to "at home",
    "en el trabajo" to "at work",
    "por la mañana" to "in the morning",
    "por la tarde" to "in the afternoon",
    "por la noche" to "at night",
    "esta mañana" to "this morning",
    "esta noche" to "tonight",
    "avísame" to "let me know",
    "avísame cuando" to "let me know when",
    "envíame" to "send me",
    "llámame" to "call me",
    "escríbeme" to "text me",
    "espérame" to "wait for me",
    "mira esto" to "check this out",
    "mantenlo en secreto" to "keep it secret",
    "mensaje cifrado" to "encrypted message",
    "mensajes cifrados" to "encrypted messages",
    "clave pública" to "public key",
    "claves públicas" to "public keys",
    "clave privada" to "private key",
    "código secreto" to "secret code",
    "clave verificada" to "verified key",
    "agua fría" to "cold water",
    "cafetería" to "coffee shop"
)

private val ES_TO_EN_PHRASES: Map<String, String> = buildMap {
    for ((en, es) in EN_TO_ES_PHRASES) {
        val esKey = es.trimStart('¿', '¡').trimEnd('?', '!').lowercase()
        if (!containsKey(esKey)) {
            put(esKey, en)
        }
    }
    putAll(ES_TO_EN_EXPLICIT_PHRASES)
}

private val EN_TO_ES_WORDS = mapOf(
    // Pronouns & Determiners
    "i" to "yo", "me" to "me", "my" to "mi", "mine" to "mío",
    "you" to "tú", "your" to "tu", "yours" to "tuyo",
    "he" to "él", "him" to "él", "his" to "su",
    "she" to "ella", "her" to "su", "hers" to "suyo",
    "it" to "eso", "its" to "su",
    "we" to "nosotros", "us" to "nosotros", "our" to "nuestro",
    "they" to "ellos", "them" to "ellos", "their" to "su",
    "this" to "esto", "that" to "eso", "these" to "estos", "those" to "esos",
    "the" to "el", "a" to "un", "an" to "un", "some" to "algunos", "any" to "cualquier",
    "all" to "todo", "every" to "cada", "everyone" to "todos", "everything" to "todo",
    "anyone" to "alguien", "someone" to "alguien", "something" to "algo", "nothing" to "nada", "nobody" to "nadie",

    // Question Words & Connectors
    "what" to "qué", "who" to "quién", "where" to "dónde", "when" to "cuándo",
    "why" to "por qué", "how" to "cómo", "which" to "cuál",
    "and" to "y", "or" to "o", "but" to "pero", "because" to "porque", "if" to "si",
    "so" to "así que", "then" to "entonces", "also" to "también", "too" to "también",
    "very" to "muy", "really" to "realmente", "only" to "solo", "just" to "solo",
    "more" to "más", "less" to "menos", "most" to "la mayoría", "much" to "mucho", "many" to "muchos",

    // Prepositions & Adverbs
    "in" to "en", "on" to "en", "at" to "en", "to" to "a", "from" to "de", "of" to "de",
    "for" to "para", "with" to "con", "without" to "sin", "by" to "por", "about" to "sobre",
    "before" to "antes", "after" to "después", "during" to "durante", "until" to "hasta",
    "between" to "entre", "near" to "cerca", "far" to "lejos", "inside" to "dentro", "outside" to "fuera",
    "here" to "aquí", "there" to "allí", "now" to "ahora", "later" to "luego", "soon" to "pronto",
    "today" to "hoy", "tomorrow" to "mañana", "yesterday" to "ayer", "tonight" to "esta noche",
    "always" to "siempre", "never" to "nunca", "sometimes" to "a veces", "often" to "a menudo",
    "already" to "ya", "still" to "todavía", "yet" to "todavía", "again" to "otra vez",
    "yes" to "sí", "no" to "no", "not" to "no", "maybe" to "tal vez", "please" to "por favor",
    "okay" to "vale", "ok" to "vale", "well" to "bien",

    // Common Verbs & Auxiliaries
    "am" to "estoy", "is" to "es", "are" to "están", "was" to "estaba", "were" to "estaban", "be" to "ser",
    "have" to "tengo", "has" to "tiene", "had" to "tenía",
    "do" to "hacer", "does" to "hace", "did" to "hizo",
    "can" to "puedo", "could" to "podría", "will" to "voy a", "would" to "querría", "should" to "debería",
    "go" to "ir", "goes" to "va", "going" to "yendo", "went" to "fui",
    "come" to "venir", "coming" to "viniendo", "came" to "vine",
    "see" to "ver", "saw" to "vi", "look" to "mirar", "watch" to "ver",
    "want" to "quiero", "wants" to "quiere", "wanted" to "quería",
    "need" to "necesito", "needs" to "necesita", "needed" to "necesitaba",
    "like" to "gusta", "love" to "amo", "hate" to "odio",
    "know" to "sé", "think" to "pienso", "understand" to "entiendo", "remember" to "recuerdo", "forget" to "olvidar",
    "say" to "decir", "said" to "dijo", "tell" to "decir", "talk" to "hablar", "speak" to "hablar", "ask" to "preguntar",
    "answer" to "responder", "call" to "llamar", "text" to "escribir", "write" to "escribir", "read" to "leer",
    "send" to "enviar", "sent" to "envié", "receive" to "recibir", "get" to "obtener", "give" to "dar", "take" to "tomar",
    "make" to "hacer", "work" to "trabajar", "help" to "ayudar", "try" to "intentar", "use" to "usar",
    "find" to "encontrar", "wait" to "esperar", "stay" to "quedar", "leave" to "salir", "arrive" to "llegar",
    "meet" to "reunir", "buy" to "comprar", "pay" to "pagar", "eat" to "comer", "drink" to "beber", "sleep" to "dormir",
    "open" to "abrir", "close" to "cerrar", "check" to "revisar", "verify" to "verificar", "share" to "compartir", "copy" to "copiar",
    "save" to "guardar", "delete" to "borrar", "wipe" to "limpiar",
    "lock" to "bloquear", "unlock" to "desbloquear", "encrypt" to "cifrar", "decrypt" to "descifrar",

    // Everyday Nouns & Numbers
    "hello" to "hola", "hi" to "hola", "hey" to "ey", "bye" to "adiós",
    "friend" to "amigo", "friends" to "amigos", "family" to "familia",
    "mom" to "mamá", "mother" to "madre", "dad" to "papá", "father" to "padre",
    "brother" to "hermano", "sister" to "hermana", "son" to "hijo", "daughter" to "hija",
    "man" to "hombre", "woman" to "mujer", "person" to "persona", "people" to "gente", "name" to "nombre",
    "morning" to "mañana", "afternoon" to "tarde", "evening" to "noche", "night" to "noche", "day" to "día",
    "week" to "semana", "month" to "mes", "year" to "año", "time" to "tiempo", "hour" to "hora", "minute" to "minuto", "minutes" to "minutos",
    "home" to "casa", "house" to "casa", "room" to "habitación", "bathroom" to "baño", "office" to "oficina", "school" to "escuela",
    "city" to "ciudad", "street" to "calle", "place" to "lugar", "car" to "coche", "bus" to "autobús", "train" to "tren",
    "water" to "agua", "food" to "comida", "breakfast" to "desayuno", "lunch" to "almuerzo", "dinner" to "cena",
    "coffee" to "café", "tea" to "té", "bread" to "pan", "music" to "música", "movie" to "película",
    "money" to "dinero", "price" to "precio", "problem" to "problema", "question" to "pregunta", "idea" to "idea", "news" to "noticias",
    "phone" to "teléfono", "app" to "aplicación", "keyboard" to "teclado", "screen" to "pantalla",
    "message" to "mensaje", "messages" to "mensajes", "chat" to "chat", "letter" to "carta", "word" to "palabra",
    "key" to "clave", "keys" to "claves", "password" to "contraseña", "pin" to "pin",
    "secret" to "secreto", "privacy" to "privacidad", "security" to "seguridad", "code" to "código",
    "vault" to "bóveda", "clipboard" to "portapapeles", "meeting" to "reunión", "number" to "número", "address" to "dirección",
    "english" to "inglés", "spanish" to "español",

    // Adjectives & Numbers
    "good" to "bueno", "great" to "genial", "awesome" to "increíble", "nice" to "agradable", "fine" to "bien",
    "bad" to "malo", "terrible" to "terrible", "happy" to "feliz", "sad" to "triste", "tired" to "cansado",
    "ready" to "listo", "busy" to "ocupado", "free" to "libre", "available" to "disponible",
    "new" to "nuevo", "old" to "viejo", "big" to "grande", "small" to "pequeño", "fast" to "rápido", "slow" to "lento",
    "easy" to "fácil", "hard" to "difícil", "important" to "importante", "urgent" to "urgente",
    "safe" to "seguro", "secure" to "seguro", "private" to "privado", "encrypted" to "cifrado",
    "right" to "correcto", "wrong" to "incorrecto", "true" to "verdadero", "false" to "falso",
    "hot" to "caliente", "cold" to "frío", "hungry" to "hambriento", "thirsty" to "sediento",
    "zero" to "cero", "one" to "uno", "two" to "dos", "three" to "tres", "four" to "cuatro",
    "five" to "cinco", "six" to "seis", "seven" to "siete", "eight" to "ocho", "nine" to "nueve", "ten" to "diez",
    "hundred" to "cien"
)

private val ES_TO_EN_EXPLICIT_WORDS = mapOf(
    "en" to "in",
    "mañana" to "tomorrow",
    "para" to "for",
    "por" to "by",
    "con" to "with",
    "sin" to "without",
    "de" to "of",
    "al" to "to the",
    "del" to "of the",
    "el" to "the",
    "la" to "the",
    "los" to "the",
    "las" to "the",
    "un" to "a",
    "una" to "a",
    "unos" to "some",
    "unas" to "some",
    "este" to "this",
    "esta" to "this",
    "estos" to "these",
    "estas" to "these",
    "ese" to "that",
    "esa" to "that",
    "esos" to "those",
    "esas" to "those",
    "y" to "and",
    "o" to "or",
    "pero" to "but",
    "porque" to "because",
    "si" to "if",
    "sí" to "yes",
    "no" to "no",
    "yo" to "I",
    "tú" to "you",
    "él" to "he",
    "ella" to "she",
    "nosotros" to "we",
    "ellos" to "they",
    "estoy" to "I am",
    "estás" to "you are",
    "está" to "is",
    "estamos" to "we are",
    "están" to "they are",
    "soy" to "I am",
    "eres" to "you are",
    "es" to "is",
    "tengo" to "I have",
    "tienes" to "you have",
    "tiene" to "has",
    "tenemos" to "we have",
    "tienen" to "they have",
    "quiero" to "I want",
    "quieres" to "you want",
    "quiere" to "wants",
    "queremos" to "we want",
    "quieren" to "they want",
    "necesito" to "I need",
    "necesitas" to "you need",
    "necesita" to "needs",
    "necesitamos" to "we need",
    "puedo" to "I can",
    "puedes" to "you can",
    "puede" to "can",
    "podemos" to "we can",
    "pueden" to "they can",
    "sé" to "I know",
    "sabes" to "you know",
    "sabe" to "knows",
    "sabemos" to "we know",
    "entiendo" to "I understand",
    "entiendes" to "you understand",
    "entiende" to "understands",
    "voy" to "I am going",
    "vas" to "you are going",
    "va" to "is going",
    "vamos" to "we are going",
    "van" to "are going",
    "veo" to "I see",
    "ves" to "you see",
    "ve" to "sees",
    "bueno" to "good",
    "buena" to "good",
    "buenos" to "good",
    "buenas" to "good",
    "bien" to "well",
    "hola" to "hello",
    "gracias" to "thank you",
    "adiós" to "goodbye",
    "cafetería" to "coffee shop"
)

private val ES_TO_EN_WORDS: Map<String, String> = buildMap {
    for ((en, es) in EN_TO_ES_WORDS) {
        if (!containsKey(es)) {
            put(es, en)
        }
    }
    putAll(ES_TO_EN_EXPLICIT_WORDS)
}
