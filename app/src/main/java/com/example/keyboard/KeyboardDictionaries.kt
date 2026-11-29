package com.example.keyboard

import com.example.data.KeyboardLanguage
import kotlin.math.abs

data class EmojiCategory(
    val title: String,
    val icon: String,
    val emojis: List<String>
)

private data class IndexedWord(
    val word: String,
    val lower: String,
    val index: Int
)

object KeyboardDictionaries {

    val COMMON_TYPOS: Map<String, String> = EnglishDictionary.COMMON_TYPOS

    private val EN_WORDS: List<String> by lazy {
        EnglishDictionary.WORDS.distinctBy { it.lowercase() }
    }

    private val EN_WORDS_SET: Set<String> by lazy {
        EN_WORDS.mapTo(HashSet(EN_WORDS.size * 2)) { it.lowercase() }
    }

    private val EN_BY_LENGTH: Map<Int, List<IndexedWord>> by lazy {
        EN_WORDS.mapIndexed { idx, w ->
            IndexedWord(word = w, lower = w.lowercase(), index = idx)
        }.groupBy { it.lower.length }
    }

    fun wordsForLanguage(language: KeyboardLanguage): List<String> = when (language) {
        KeyboardLanguage.EN_US -> EN_WORDS
        KeyboardLanguage.ES_ES -> ES_WORDS
        KeyboardLanguage.FR_FR -> FR_WORDS
        KeyboardLanguage.DE_DE -> DE_WORDS
        KeyboardLanguage.PT_BR -> PT_WORDS
    }

    fun isKnownWord(word: String, language: KeyboardLanguage, personalWords: Map<String, Int>): Boolean {
        val lower = word.trim().lowercase()
        if (lower.isEmpty()) return true
        if (personalWords.keys.any { it.equals(lower, ignoreCase = true) }) return true
        return when (language) {
            KeyboardLanguage.EN_US -> EN_WORDS_SET.contains(lower)
            KeyboardLanguage.ES_ES -> ES_WORDS.any { it.equals(lower, ignoreCase = true) }
            KeyboardLanguage.FR_FR -> FR_WORDS.any { it.equals(lower, ignoreCase = true) }
            KeyboardLanguage.DE_DE -> DE_WORDS.any { it.equals(lower, ignoreCase = true) }
            KeyboardLanguage.PT_BR -> PT_WORDS.any { it.equals(lower, ignoreCase = true) }
        }
    }

    /**
     * High-precision Auto-Correction lookup:
     * 1. Corrects standalone lowercase "i" -> "I" in English.
     * 2. Checks O(1) exact typo/transposition/missing-apostrophe map.
     * 3. Runs Damerau-Levenshtein (handles transpositions) + QWERTY adjacency +
     *    double-letter weighting + frequency ranking across the full dictionary
     *    and personal dictionary without premature break bugs.
     * Preserves capitalization (ALL CAPS, Title Case, lowercase, I'-contractions).
     */
    fun findAutoCorrection(
        typedWord: String,
        language: KeyboardLanguage,
        personalWords: Map<String, Int>
    ): String? {
        val trimmed = typedWord.trim()
        if (trimmed.isEmpty()) return null
        if (language == KeyboardLanguage.EN_US && trimmed == "i") return "I"
        if (trimmed.length < 2) return null
        if (trimmed.any { !it.isLetter() && it != '\'' && it != '-' }) return null
        if (isKnownWord(trimmed, language, personalWords)) return null

        val lower = trimmed.lowercase()
        val isAllUpper = trimmed.length > 1 && trimmed.all { !it.isLetter() || it.isUpperCase() }
        val isTitle = trimmed.first().isUpperCase() &&
            (trimmed.length == 1 || trimmed.drop(1).all { !it.isLetter() || it.isLowerCase() })

        // 1. Direct typo / missing-apostrophe lookup (O(1))
        if (language == KeyboardLanguage.EN_US) {
            COMMON_TYPOS[lower]?.let { match ->
                return applyCase(match, isAllUpper, isTitle)
            }
        }

        // Avoid mangling short intentional acronyms typed in ALL CAPS (e.g. APK, RAM, VPN)
        if (isAllUpper && trimmed.length <= 4) return null

        val maxRawDist = if (lower.length >= 5) 2 else 1
        val maxWeightedCost = when {
            lower.length <= 2 -> return null
            lower.length == 3 -> 95
            lower.length == 4 -> 115
            lower.length <= 6 -> 160
            else -> 210
        }

        var bestWord: String? = null
        var bestScore = Int.MAX_VALUE

        fun considerCandidate(candidate: String, cLower: String, freqPenalty: Int) {
            if (abs(cLower.length - lower.length) > maxRawDist) return
            if (!passesFirstCharGate(lower, cLower)) return
            val rawDist = damerauDistanceBounded(lower, cLower, maxRawDist)
            if (rawDist > maxRawDist) return
            val weightedCost = weightedDamerauCost(lower, cLower)
            if (weightedCost > maxWeightedCost) return
            val totalScore = weightedCost + freqPenalty
            if (totalScore < bestScore) {
                bestScore = totalScore
                bestWord = candidate
            }
        }

        // Personal dictionary words receive priority over generic dictionary matches
        personalWords.forEach { (word, freq) ->
            val bonus = -(freq.coerceIn(1, 10) * 3) - 10
            considerCandidate(word, word.lowercase(), bonus)
        }

        if (language == KeyboardLanguage.EN_US) {
            val totalDictSize = EN_WORDS.size.coerceAtLeast(1)
            val minLen = (lower.length - maxRawDist).coerceAtLeast(2)
            val maxLen = lower.length + maxRawDist
            for (len in minLen..maxLen) {
                val bucket = EN_BY_LENGTH[len] ?: continue
                for (entry in bucket) {
                    if (lower.length == 3 && entry.index > 1600) continue
                    val freqPenalty = (entry.index * 24) / totalDictSize
                    considerCandidate(entry.word, entry.lower, freqPenalty)
                }
            }
        } else {
            val dict = wordsForLanguage(language)
            val totalDictSize = dict.size.coerceAtLeast(1)
            for (idx in dict.indices) {
                val word = dict[idx]
                val freqPenalty = (idx * 24) / totalDictSize
                considerCandidate(word, word.lowercase(), freqPenalty)
            }
        }

        val result = bestWord ?: return null
        return applyCase(result, isAllUpper, isTitle)
    }

    private fun applyCase(word: String, isAllUpper: Boolean, isTitle: Boolean): String {
        if (word.startsWith("I'") || word == "I") {
            return if (isAllUpper) word.uppercase() else word
        }
        return when {
            isAllUpper -> word.uppercase()
            isTitle -> word.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
            else -> word
        }
    }

    private fun passesFirstCharGate(typed: String, cand: String): Boolean {
        val f1 = typed[0]
        val f2 = cand[0]
        if (f1 == f2) return true
        if (isQwertyNeighbor(f1, f2)) return true
        if (typed.length >= 3 && cand.length >= 3 && typed[0] == cand[1] && typed[1] == cand[0]) return true
        if (typed.length >= 4 && f2 == typed[1]) return true
        return false
    }

    private fun isQwertyNeighbor(c1: Char, c2: Char): Boolean {
        val neighbors = QWERTY_NEIGHBORS[c1] ?: return false
        return neighbors.indexOf(c2) >= 0
    }

    private val QWERTY_NEIGHBORS = mapOf(
        'q' to "wa", 'w' to "qase", 'e' to "wsdr", 'r' to "edft", 't' to "rfgy",
        'y' to "tghu", 'u' to "yhji", 'i' to "ujko", 'o' to "iklp", 'p' to "ol",
        'a' to "qwsz", 's' to "awedxz", 'd' to "serfxc", 'f' to "drtgvc", 'g' to "ftyhbv",
        'h' to "gyujnb", 'j' to "huikmn", 'k' to "jiolm", 'l' to "kop",
        'z' to "asx", 'x' to "zsdc", 'c' to "xdfv", 'v' to "cfgb", 'b' to "vghn",
        'n' to "bhjm", 'm' to "njk"
    )

    /**
     * Optimal String Alignment (restricted Damerau-Levenshtein) with early abort.
     */
    private fun damerauDistanceBounded(s1: String, s2: String, maxDist: Int): Int {
        val n = s1.length
        val m = s2.length
        if (abs(n - m) > maxDist) return maxDist + 1
        val dp = Array(n + 1) { IntArray(m + 1) }
        for (i in 0..n) dp[i][0] = i
        for (j in 0..m) dp[0][j] = j

        for (i in 1..n) {
            var rowMin = Int.MAX_VALUE
            for (j in 1..m) {
                val cost = if (s1[i - 1] == s2[j - 1]) 0 else 1
                var best = minOf(
                    dp[i - 1][j] + 1,
                    dp[i][j - 1] + 1,
                    dp[i - 1][j - 1] + cost
                )
                if (i > 1 && j > 1 && s1[i - 1] == s2[j - 2] && s1[i - 2] == s2[j - 1]) {
                    best = minOf(best, dp[i - 2][j - 2] + cost)
                }
                dp[i][j] = best
                if (best < rowMin) rowMin = best
            }
            if (rowMin > maxDist && i < n) {
                // Allow a bit more lookahead only if lengths differ within bound; safe conservative prune:
                if (rowMin > maxDist + abs(n - m)) return maxDist + 1
            }
        }
        return dp[n][m]
    }

    /**
     * Weighted edit cost favoring transpositions (70), double-letter omissions/repeats (65),
     * and QWERTY-neighbor slips (60) over unrelated key substitutions (105).
     */
    private fun weightedDamerauCost(typed: String, cand: String): Int {
        val n = typed.length
        val m = cand.length
        val dp = Array(n + 1) { IntArray(m + 1) }
        for (i in 1..n) dp[i][0] = i * 95
        for (j in 1..m) {
            val isDouble = j >= 2 && cand[j - 1] == cand[j - 2]
            dp[0][j] = dp[0][j - 1] + if (isDouble) 65 else 95
        }

        for (i in 1..n) {
            for (j in 1..m) {
                val tCh = typed[i - 1]
                val cCh = cand[j - 1]

                val subCost = when {
                    tCh == cCh -> 0
                    isQwertyNeighbor(tCh, cCh) -> 60
                    else -> 105
                }
                val delTypedCost = if (i >= 2 && typed[i - 1] == typed[i - 2]) 65 else 95
                val insCandCost = if (j >= 2 && cand[j - 1] == cand[j - 2]) 65 else 95

                var best = minOf(
                    dp[i - 1][j] + delTypedCost,
                    dp[i][j - 1] + insCandCost,
                    dp[i - 1][j - 1] + subCost
                )
                if (i > 1 && j > 1 && typed[i - 1] == cand[j - 2] && typed[i - 2] == cand[j - 1]) {
                    val transCost = if (tCh == cCh) 0 else 70
                    best = minOf(best, dp[i - 2][j - 2] + transCost)
                }
                dp[i][j] = best
            }
        }
        return dp[n][m]
    }

    fun predictEmojis(currentWord: String, lastWord: String): List<String> {
        val candidates = mutableListOf<String>()
        val w1 = currentWord.trim().lowercase()
        val w2 = lastWord.trim().lowercase()

        if (w1.isNotEmpty()) {
            EMOJI_MAP[w1]?.let { candidates.addAll(it) }
            if (candidates.isEmpty() && w1.length >= 3) {
                EMOJI_MAP.entries
                    .filter { it.key.startsWith(w1) }
                    .take(2)
                    .forEach { candidates.addAll(it.value) }
            }
        }
        if (w2.isNotEmpty()) {
            EMOJI_MAP[w2]?.let { candidates.addAll(it) }
        }
        if (candidates.isEmpty()) {
            candidates.addAll(listOf("😊", "👍", "🔒"))
        }
        return candidates.distinct().take(4)
    }

    val emojiCategories: List<EmojiCategory> = listOf(
        EmojiCategory(
            title = "Smileys",
            icon = "😊",
            emojis = listOf(
                "😀", "😁", "😂", "🤣", "😊", "😇", "🙂", "😉",
                "😍", "🥰", "😘", "😎", "🤩", "🤔", "🤫", "🫡",
                "🥳", "😴", "😅", "😭", "😤", "🤯", "🥺", "🫶"
            )
        ),
        EmojiCategory(
            title = "Privacy & Keys",
            icon = "🔒",
            emojis = listOf(
                "🔒", "🔓", "🔐", "🗝️", "🔑", "🛡️", "🕵️", "👁️",
                "📡", "⚡", "💻", "📱", "🌐", "🧾", "✅", "⚠️"
            )
        ),
        EmojiCategory(
            title = "Gestures",
            icon = "👍",
            emojis = listOf(
                "👍", "👎", "👋", "🙏", "🤝", "👏", "🙌", "✌️",
                "🤞", "🤙", "💪", "👌", "🫵", "✋", "🤜", "🤛"
            )
        ),
        EmojiCategory(
            title = "Hearts & Vibes",
            icon = "❤️",
            emojis = listOf(
                "❤️", "🧡", "💛", "💚", "💙", "💜", "🖤", "🤍",
                "🔥", "✨", "🎉", "🚀", "☕", "🍕", "🌙", "☀️"
            )
        )
    )

    private val EMOJI_MAP = mapOf(
        // English
        "love" to listOf("❤️", "😍", "🥰"),
        "heart" to listOf("❤️", "🫶"),
        "happy" to listOf("😊", "😁", "🥳"),
        "smile" to listOf("😊", "🙂"),
        "laugh" to listOf("😂", "🤣"),
        "lol" to listOf("😂", "🤣"),
        "haha" to listOf("😂", "😅"),
        "sad" to listOf("😢", "😭", "🥺"),
        "cry" to listOf("😭", "😢"),
        "cool" to listOf("😎", "🔥"),
        "fire" to listOf("🔥", "🚀"),
        "lit" to listOf("🔥", "✨"),
        "party" to listOf("🎉", "🥳", "✨"),
        "celebrate" to listOf("🎉", "🥂"),
        "thanks" to listOf("🙏", "😊"),
        "thank" to listOf("🙏", "🙌"),
        "please" to listOf("🙏", "🥺"),
        "ok" to listOf("👍", "👌"),
        "okay" to listOf("👍", "👌"),
        "yes" to listOf("✅", "👍"),
        "good" to listOf("👍", "😊"),
        "great" to listOf("🙌", "🔥", "👍"),
        "hello" to listOf("👋", "😊"),
        "hey" to listOf("👋", "🙂"),
        "hi" to listOf("👋", "😊"),
        "bye" to listOf("👋", "✌️"),
        "coffee" to listOf("☕", "☀️"),
        "food" to listOf("🍕", "🍔"),
        "pizza" to listOf("🍕", "😋"),
        "night" to listOf("🌙", "😴"),
        "sleep" to listOf("😴", "🌙"),
        "morning" to listOf("☀️", "☕"),
        "sun" to listOf("☀️", "😎"),
        "secret" to listOf("🤫", "🔒", "🔐"),
        "private" to listOf("🔒", "🛡️"),
        "lock" to listOf("🔒", "🔐"),
        "unlock" to listOf("🔓", "🗝️"),
        "key" to listOf("🗝️", "🔑"),
        "encrypt" to listOf("🔐", "🛡️"),
        "safe" to listOf("🛡️", "✅"),
        "secure" to listOf("🛡️", "🔒"),
        "rocket" to listOf("🚀", "🔥"),
        "star" to listOf("⭐", "✨"),
        "think" to listOf("🤔", "💭"),
        // Spanish
        "hola" to listOf("👋", "😊"),
        "amor" to listOf("❤️", "😍"),
        "feliz" to listOf("😊", "🥳"),
        "gracias" to listOf("🙏", "❤️"),
        "buenos" to listOf("☀️", "👋"),
        "noches" to listOf("🌙", "😴"),
        "secreto" to listOf("🤫", "🔒"),
        "clave" to listOf("🗝️", "🔐"),
        "seguro" to listOf("🛡️", "✅"),
        "café" to listOf("☕", "☀️"),
        "vale" to listOf("👍", "👌"),
        "genial" to listOf("🔥", "🙌")
    )

    private val ES_WORDS = listOf(
        "hola", "adiós", "gracias", "por", "favor", "sí", "no", "buenos", "días", "tardes",
        "noches", "cómo", "estás", "estoy", "bien", "mal", "muy", "todo", "nada", "algo",
        "qué", "quién", "cuándo", "dónde", "porque", "pero", "también", "siempre", "nunca",
        "ahora", "luego", "pronto", "hoy", "mañana", "ayer", "aquí", "allí", "casa", "trabajo",
        "amigo", "amiga", "amigos", "familia", "amor", "feliz", "genial", "vale", "claro",
        "seguro", "privado", "secreto", "mensaje", "enviar", "recibir", "cifrar", "descifrar",
        "clave", "claves", "llave", "bóveda", "código", "seguridad", "protegido", "modo",
        "sin", "conexión", "traducir", "español", "inglés", "voz", "texto", "teléfono",
        "aplicación", "teclado", "café", "agua", "comida", "fiesta", "música", "tiempo",
        "quiero", "tengo", "puedo", "necesito", "sabes", "vamos", "espera", "mira", "escucha",
        "perdón", "disculpa", "entendido", "listo", "perfecto", "excelente", "bueno", "nuevo",
        "mejor", "para", "con", "entre", "sobre", "desde", "hasta", "nosotros", "ustedes",
        "ellos", "ellas", "este", "esta", "esto", "ese", "esa", "eso", "uno", "dos", "tres",
        "cuatro", "cinco", "mucho", "poco", "grande", "pequeño", "rápido", "suave", "fuerte"
    )

    private val FR_WORDS = listOf(
        "bonjour", "salut", "merci", "oui", "non", "svp", "pardon", "désolé", "comment",
        "ça", "va", "bien", "très", "tout", "rien", "avec", "sans", "pour", "dans", "sur",
        "maison", "travail", "ami", "famille", "amour", "heureux", "génial", "super", "message",
        "envoyer", "secret", "privé", "chiffrer", "déchiffrer", "clé", "sécurité", "clavier",
        "demain", "aujourd'hui", "maintenant", "bientôt", "café", "temps", "toujours", "jamais"
    )

    private val DE_WORDS = listOf(
        "hallo", "guten", "morgen", "tag", "abend", "danke", "bitte", "ja", "nein", "wie",
        "geht", "gut", "sehr", "alles", "nichts", "mit", "ohne", "für", "und", "oder", "aber",
        "haus", "arbeit", "freund", "familie", "liebe", "glücklich", "super", "nachricht",
        "senden", "geheim", "privat", "schlüssel", "sicherheit", "tastatur", "heute", "morgen",
        "jetzt", "bald", "kaffee", "zeit", "immer", "nie", "verstanden", "fertig"
    )

    private val PT_WORDS = listOf(
        "olá", "oi", "obrigado", "obrigada", "por", "favor", "sim", "não", "bom", "dia",
        "boa", "tarde", "noite", "tudo", "bem", "muito", "com", "sem", "para", "casa",
        "trabalho", "amigo", "família", "amor", "feliz", "ótimo", "mensagem", "enviar",
        "segredo", "privado", "chave", "segurança", "teclado", "hoje", "amanhã", "agora",
        "café", "tempo", "sempre", "nunca", "pronto", "valeu", "certo", "legal"
    )
}
