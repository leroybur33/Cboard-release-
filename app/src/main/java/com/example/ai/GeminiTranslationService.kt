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
 * Offline-first English <-> Spanish translator powered by a greedy multi-word phrase,
 * contraction-expansion, and grammar-chunk engine (0ms, zero network), with optional
 * Firebase AI Logic (gemini-3.5-flash-lite) fallback when online privacy mode is off.
 */
class GeminiTranslationService(private val context: Context) {

    companion object {
        private const val TAG = "GeminiTranslator"
        private const val MODEL_NAME = "gemini-3.5-flash-lite"
        private const val TRANSLATION_TIMEOUT_MS = 30_000L
    }

    private val cache = LruCache<String, String>(128)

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

        // Strict zero-network offline engine (always runs in Privacy Offline Mode)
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

            val (translatedClause, clauseHits) = translateClauseGreedy(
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

        val finalStr = postProcessSpanishOrEnglish(outBuilder.toString().trim(), direction)
        return if (totalTranslatedUnits > 0 && finalStr.isNotBlank()) finalStr else null
    }

    private fun translateClauseGreedy(
        clause: String,
        punctuation: String,
        direction: TranslationDirection
    ): Pair<String, Int> {
        val stripped = clause.trimStart('¿', '¡').trim()
        val wasCapitalized = stripped.firstOrNull { it.isLetter() }?.isUpperCase() == true
        val working = if (direction == TranslationDirection.EN_TO_ES) {
            expandEnglishContractions(stripped)
        } else {
            stripped
        }

        val rawWords = working.split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (rawWords.isEmpty()) return clause to 0

        val normalizedWords = rawWords.map { word ->
            word.trim { !it.isLetterOrDigit() && it != '\'' }.lowercase()
        }

        val phrases = if (direction == TranslationDirection.EN_TO_ES) EN_TO_ES_PHRASES else ES_TO_EN_PHRASES
        val words = if (direction == TranslationDirection.EN_TO_ES) EN_TO_ES_WORDS else ES_TO_EN_WORDS

        val outputTokens = mutableListOf<String>()
        var hits = 0
        var i = 0

        while (i < rawWords.size) {
            var matchedPhrase: String? = null
            var matchedLen = 0

            val maxWindow = minOf(6, rawWords.size - i)
            for (len in maxWindow downTo 2) {
                val candidate = normalizedWords.subList(i, i + len).joinToString(" ")
                val hit = phrases[candidate]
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
            } else {
                val token = rawWords[i]
                val prefix = token.takeWhile { !it.isLetterOrDigit() }
                val suffix = token.reversed().takeWhile { !it.isLetterOrDigit() }.reversed()
                val core = token.removePrefix(prefix).removeSuffix(suffix)
                val coreLower = core.lowercase()

                // Handle English possessive ('s) cleanly: "friend's" -> "del amigo"
                if (direction == TranslationDirection.EN_TO_ES && coreLower.endsWith("'s") && coreLower.length > 2) {
                    val base = coreLower.removeSuffix("'s")
                    val mappedBase = words[base]
                    if (mappedBase != null) {
                        hits++
                        outputTokens.add("${prefix}de $mappedBase$suffix")
                        i++
                        continue
                    }
                }

                // Exact phrase table may have 1-word entries with richer meaning (e.g. "hello" -> "hola")
                val singlePhrase = phrases[coreLower]
                val mappedWord = singlePhrase?.trimStart('¿', '¡')?.trimEnd('?', '!') ?: words[coreLower]
                if (mappedWord != null) {
                    hits++
                    outputTokens.add("$prefix$mappedWord$suffix")
                } else {
                    // Check simple English plural -s / -es or -ing fallback
                    val fallbackMapped = if (direction == TranslationDirection.EN_TO_ES) {
                        lookupEnglishMorphology(coreLower, words)
                    } else {
                        null
                    }
                    if (fallbackMapped != null) {
                        hits++
                        outputTokens.add("$prefix$fallbackMapped$suffix")
                    } else {
                        outputTokens.add(token)
                    }
                }
                i++
            }
        }

        var joined = outputTokens.joinToString(" ")
            .replace(Regex("\\s+"), " ")
            .trim()

        if (direction == TranslationDirection.EN_TO_ES) {
            joined = applySpanishGrammarPolish(joined, punctuation)
        }
        joined = applyLeadingCapitalization(joined, wasCapitalized)

        return joined to hits
    }

    private fun lookupEnglishMorphology(word: String, dict: Map<String, String>): String? {
        if (word.endsWith("s") && word.length > 3) {
            val singular = word.dropLast(1)
            dict[singular]?.let { base ->
                if (!base.contains(' ')) return if (base.endsWith("a") || base.endsWith("e") || base.endsWith("o")) "${base}s" else "${base}es"
            }
        }
        if (word.endsWith("es") && word.length > 4) {
            val singular = word.dropLast(2)
            dict[singular]?.let { base ->
                if (!base.contains(' ')) return "${base}es"
            }
        }
        return null
    }

    private fun applySpanishGrammarPolish(clause: String, punctuation: String): String {
        var result = clause
            .replace(Regex("\\ba el\\b", RegexOption.IGNORE_CASE), "al")
            .replace(Regex("\\bde el\\b", RegexOption.IGNORE_CASE), "del")
            .replace(Regex("\\byo estoy\\b", RegexOption.IGNORE_CASE), "estoy")
            .replace(Regex("\\byo soy\\b", RegexOption.IGNORE_CASE), "soy")
            .replace(Regex("\\byo tengo\\b", RegexOption.IGNORE_CASE), "tengo")
            .replace(Regex("\\byo quiero\\b", RegexOption.IGNORE_CASE), "quiero")
            .replace(Regex("\\byo necesito\\b", RegexOption.IGNORE_CASE), "necesito")
            .replace(Regex("\\byo puedo\\b", RegexOption.IGNORE_CASE), "puedo")
            .replace(Regex("\\byo no\\b", RegexOption.IGNORE_CASE), "no")
            .replace(Regex("\\s+"), " ")
            .trim()

        if (punctuation.contains('?') && !result.startsWith("¿")) {
            result = "¿$result"
        } else if (punctuation.contains('!') && !result.startsWith("¡")) {
            result = "¡$result"
        }
        return result
    }

    private fun postProcessSpanishOrEnglish(text: String, direction: TranslationDirection): String {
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
}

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
    Regex("\\bgotta\\b", RegexOption.IGNORE_CASE) to "have to"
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
    "see you" to "nos vemos",
    "talk to you later" to "hablamos luego",
    "goodbye" to "adiós",
    "bye" to "adiós",
    "have a good day" to "que tengas un buen día",
    "have a nice day" to "que tengas un buen día",
    "good luck" to "buena suerte",
    "take care" to "cuídate",

    // Polite & Everyday Expressions
    "thank you" to "gracias",
    "thanks" to "gracias",
    "thank you very much" to "muchas gracias",
    "thanks a lot" to "muchas gracias",
    "please" to "por favor",
    "you are welcome" to "de nada",
    "no problem" to "sin problema",
    "no worries" to "no te preocupes",
    "do not worry" to "no te preocupes",
    "sorry" to "lo siento",
    "i am sorry" to "lo siento",
    "excuse me" to "disculpa",
    "of course" to "por supuesto",
    "sounds good" to "suena bien",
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

    // Questions & Messaging
    "what is your name" to "¿cómo te llamas?",
    "my name is" to "me llamo",
    "where are you" to "¿dónde estás?",
    "where are you going" to "¿a dónde vas?",
    "where is" to "dónde está",
    "where are" to "dónde están",
    "what time is it" to "¿qué hora es?",
    "what time" to "a qué hora",
    "how much is it" to "¿cuánto cuesta?",
    "how much does it cost" to "¿cuánto cuesta?",
    "how much" to "cuánto",
    "how many" to "cuántos",
    "how long" to "cuánto tiempo",
    "what do you want" to "¿qué quieres?",
    "what do you need" to "¿qué necesitas?",
    "what do you think" to "¿qué piensas?",
    "what are you doing" to "¿qué estás haciendo?",
    "are you ready" to "¿estás listo?",
    "are you coming" to "¿vienes?",
    "are you okay" to "¿estás bien?",
    "are you ok" to "¿estás bien?",
    "are you here" to "¿estás aquí?",
    "are you there" to "¿estás ahí?",
    "do you speak english" to "¿hablas inglés?",
    "do you speak spanish" to "¿hablas español?",
    "can you help me" to "¿puedes ayudarme?",
    "could you help me" to "¿podrías ayudarme?",
    "can you send me" to "¿puedes enviarme",
    "did you get" to "¿recibiste",
    "did you see" to "¿viste",
    "do you want to" to "quieres",
    "do you want" to "quieres",
    "do you have" to "tienes",
    "do you need" to "necesitas",
    "do you know" to "sabes",
    "can i help you" to "¿puedo ayudarte?",
    "can we meet" to "¿podemos vernos?",

    // Grammar & Verb Structures (multi-word chunks)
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

    // Places, Time & Phrases
    "on my way" to "en camino",
    "on the way" to "en camino",
    "be right back" to "ya vuelvo",
    "right now" to "ahora mismo",
    "at home" to "en casa",
    "at work" to "en el trabajo",
    "in the morning" to "por la mañana",
    "in the afternoon" to "por la tarde",
    "in the evening" to "por la noche",
    "at night" to "por la noche",
    "this morning" to "esta mañana",
    "this afternoon" to "esta tarde",
    "tonight" to "esta noche",
    "tomorrow morning" to "mañana por la mañana",
    "next week" to "la próxima semana",
    "coffee shop" to "cafetería",
    "the bathroom" to "el baño",
    "the airport" to "el aeropuerto",
    "the hotel" to "el hotel",
    "the hospital" to "el hospital",
    "let me know" to "avísame",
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
    "message encrypted" to "mensaje cifrado",
    "key verified" to "clave verificada",
    "scan my qr" to "escanea mi qr",
    "public key" to "clave pública"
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
    "de nada" to "you are welcome",
    "por favor" to "please",
    "lo siento" to "I am sorry",
    "disculpa" to "excuse me",
    "sin problema" to "no problem",
    "no te preocupes" to "don't worry",
    "por supuesto" to "of course",
    "suena bien" to "sounds good",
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
    "envíame" to "send me",
    "llámame" to "call me",
    "escríbeme" to "text me",
    "espérame" to "wait for me",
    "mira esto" to "check this out",
    "mantenlo en secreto" to "keep it secret",
    "mensaje cifrado" to "message encrypted",
    "clave verificada" to "key verified",
    "clave pública" to "public key"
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

    // People, Nouns & Everyday Vocabulary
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
    "quiero" to "I want",
    "quieres" to "you want",
    "necesito" to "I need",
    "necesitas" to "you need",
    "puedo" to "I can",
    "puedes" to "you can",
    "sé" to "I know",
    "sabes" to "you know",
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
