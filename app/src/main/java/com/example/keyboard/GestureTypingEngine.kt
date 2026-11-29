package com.example.keyboard

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import com.example.data.KeyboardLanguage
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Spatial-geometric gesture/glide typing engine + fast predictive autocomplete.
 * Uses normalized Euclidean path-to-key geometry, corner inflection weighting,
 * and ordered path alignment for crisp Gboard-like swipe accuracy.
 */
object GestureTypingEngine {

    fun predictForPrefix(
        prefix: String,
        language: KeyboardLanguage,
        personalWords: Map<String, Int>
    ): List<String> {
        val clean = prefix.trim()
        if (clean.isEmpty()) {
            val topPersonal = personalWords.entries
                .sortedByDescending { it.value }
                .take(2)
                .map { it.key }
            val defaults = KeyboardDictionaries.wordsForLanguage(language).take(3)
            return (topPersonal + defaults).distinct().take(3)
        }

        val lower = clean.lowercase()
        val isCapitalized = clean.firstOrNull()?.isUpperCase() == true
        val isAllCaps = clean.length > 1 && clean.all { !it.isLetter() || it.isUpperCase() }

        val scored = LinkedHashMap<String, Int>(16)

        if (personalWords.isNotEmpty()) {
            personalWords.forEach { (word, freq) ->
                val wLower = word.lowercase()
                if (wLower.startsWith(lower)) {
                    scored[word] = 600 + freq * 30 - (wLower.length - lower.length) * 2
                }
            }
        }

        val baseWords = KeyboardDictionaries.wordsForLanguage(language)
        for (idx in baseWords.indices) {
            val word = baseWords[idx]
            if (word.startsWith(lower, ignoreCase = true)) {
                val rankScore = (baseWords.size - idx) * 2 - (word.length - lower.length) * 4
                val existing = scored[word] ?: 0
                if (rankScore > existing) {
                    scored[word] = rankScore
                }
            }
        }

        return scored.entries
            .sortedByDescending { it.value }
            .map { (word, _) ->
                when {
                    isAllCaps -> word.uppercase()
                    isCapitalized -> word.replaceFirstChar { it.uppercase() }
                    else -> word
                }
            }
            .distinct()
            .take(3)
    }

    fun decodeGlidePath(
        points: List<Offset>,
        keyBounds: Map<String, Rect>,
        language: KeyboardLanguage,
        personalWords: Map<String, Int>,
        capitalizeFirst: Boolean
    ): List<String> {
        if (points.size < 2 || keyBounds.isEmpty()) return emptyList()

        val letterBounds = keyBounds.filterKeys { it.length == 1 && it[0].isLetter() }
        if (letterBounds.isEmpty()) return emptyList()

        // Resample swipe path to ~28 evenly spaced points for resolution-independent accuracy
        val resampled = resamplePath(points, 28)
        val startPt = resampled.first()
        val endPt = resampled.last()

        val avgKeySize = letterBounds.values.map { max(it.width, it.height) }.average().toFloat().coerceAtLeast(36f)
        val startKey = findNearestKey(startPt, letterBounds) ?: return emptyList()
        val endKey = findNearestKey(endPt, letterBounds) ?: return emptyList()

        // Allowed start/end characters (exact hit or immediate neighbors within 1.5 key widths)
        val validStarts = neighborChars(startPt, letterBounds, avgKeySize * 1.45f) + startKey
        val validEnds = neighborChars(endPt, letterBounds, avgKeySize * 1.45f) + endKey

        // Extract inflection/turn points (user deliberately paused or turned direction on a letter)
        val turnChars = extractTurnKeys(resampled, letterBounds)

        // Compute total swipe arc length in key units
        var swipeLenPx = 0f
        for (i in 1 until resampled.size) {
            swipeLenPx += hypot(resampled[i].x - resampled[i - 1].x, resampled[i].y - resampled[i - 1].y)
        }
        val swipeKeyUnits = (swipeLenPx / avgKeySize).coerceAtLeast(1f)

        val candidates = HashMap<String, Double>()

        fun scoreWord(word: String, baseFrequencyScore: Double) {
            val w = word.lowercase()
            if (w.length < 2) return
            val wFirst = normalizeChar(w.first())
            val wLast = normalizeChar(w.last())
            if (wFirst !in validStarts || wLast !in validEnds) return

            // Ideal spatial path length check (reject wildly too long/short words for the swipe distance)
            val idealCenters = w.mapNotNull { ch -> letterBounds[normalizeChar(ch).toString()]?.center }
            if (idealCenters.size < w.length) return

            var idealLenPx = 0f
            for (i in 1 until idealCenters.size) {
                idealLenPx += hypot(idealCenters[i].x - idealCenters[i - 1].x, idealCenters[i].y - idealCenters[i - 1].y)
            }
            val idealKeyUnits = (idealLenPx / avgKeySize).coerceAtLeast(0.8f)

            // Match ordered letters along resampled swipe trajectory
            var pathCursor = 0
            var totalDist = 0f
            val maxSearchIndex = resampled.lastIndex

            for ((charIdx, center) in idealCenters.withIndex()) {
                val progressRatio = charIdx.toFloat() / max(1, idealCenters.lastIndex).toFloat()
                val expectedIdx = (progressRatio * maxSearchIndex).toInt()
                val windowStart = max(pathCursor, expectedIdx - 9)
                val windowEnd = min(maxSearchIndex, expectedIdx + 10)

                var bestIdx = windowStart
                var bestDist = Float.MAX_VALUE
                for (i in windowStart..windowEnd) {
                    val d = hypot(resampled[i].x - center.x, resampled[i].y - center.y)
                    if (d < bestDist) {
                        bestDist = d
                        bestIdx = i
                    }
                }
                if (bestDist > avgKeySize * 1.95f) return // Word letter too far from swipe trajectory
                totalDist += bestDist / avgKeySize
                pathCursor = max(pathCursor, bestIdx)
            }

            val avgDistPenalty = (totalDist / idealCenters.size) * 42.0
            val startDistPenalty = (hypot(startPt.x - idealCenters.first().x, startPt.y - idealCenters.first().y) / avgKeySize) * 32.0
            val endDistPenalty = (hypot(endPt.x - idealCenters.last().x, endPt.y - idealCenters.last().y) / avgKeySize) * 32.0
            val lengthPenalty = abs(idealKeyUnits - swipeKeyUnits) * 8.5

            // Inflection key bonus (rewards words containing the letters where the user turned)
            var turnBonus = 0.0
            for (t in turnChars) {
                if (w.any { normalizeChar(it) == t }) turnBonus += 7.0
            }

            val finalScore = 150.0 + baseFrequencyScore + turnBonus -
                avgDistPenalty - startDistPenalty - endDistPenalty - lengthPenalty

            val existing = candidates[word] ?: Double.NEGATIVE_INFINITY
            if (finalScore > existing) {
                candidates[word] = finalScore
            }
        }

        personalWords.forEach { (word, freq) ->
            scoreWord(word, 28.0 + min(freq * 4.0, 24.0))
        }

        val dict = KeyboardDictionaries.wordsForLanguage(language)
        dict.forEachIndexed { idx, word ->
            val freqBoost = ((dict.size - idx).toDouble() / dict.size.toDouble()) * 26.0
            scoreWord(word, freqBoost)
        }

        return candidates.entries
            .sortedByDescending { it.value }
            .map { (word, _) ->
                if (capitalizeFirst) word.replaceFirstChar { it.uppercase() } else word
            }
            .distinct()
            .take(3)
    }

    private fun resamplePath(points: List<Offset>, targetCount: Int): List<Offset> {
        if (points.size <= 2) return points
        val dists = FloatArray(points.size)
        var total = 0f
        for (i in 1 until points.size) {
            total += hypot(points[i].x - points[i - 1].x, points[i].y - points[i - 1].y)
            dists[i] = total
        }
        if (total < 1f) return listOf(points.first(), points.last())

        val result = ArrayList<Offset>(targetCount)
        val step = total / (targetCount - 1)
        var segIdx = 0
        result.add(points.first())
        for (k in 1 until targetCount - 1) {
            val targetDist = k * step
            while (segIdx < points.lastIndex - 1 && dists[segIdx + 1] < targetDist) {
                segIdx++
            }
            val d0 = dists[segIdx]
            val d1 = dists[segIdx + 1]
            val t = if (d1 > d0) (targetDist - d0) / (d1 - d0) else 0f
            val p0 = points[segIdx]
            val p1 = points[segIdx + 1]
            result.add(Offset(p0.x + t * (p1.x - p0.x), p0.y + t * (p1.y - p0.y)))
        }
        result.add(points.last())
        return result
    }

    private fun extractTurnKeys(points: List<Offset>, bounds: Map<String, Rect>): Set<Char> {
        val turns = HashSet<Char>()
        if (points.size < 3) return turns
        for (i in 1 until points.lastIndex) {
            val v1x = points[i].x - points[i - 1].x
            val v1y = points[i].y - points[i - 1].y
            val v2x = points[i + 1].x - points[i].x
            val v2y = points[i + 1].y - points[i].y
            val m1 = sqrt(v1x * v1x + v1y * v1y)
            val m2 = sqrt(v2x * v2x + v2y * v2y)
            if (m1 > 1f && m2 > 1f) {
                val cosTheta = (v1x * v2x + v1y * v2y) / (m1 * m2)
                if (cosTheta < 0.65f) {
                    findNearestKey(points[i], bounds)?.let { turns.add(it) }
                }
            }
        }
        return turns
    }

    private fun neighborChars(point: Offset, bounds: Map<String, Rect>, radiusPx: Float): Set<Char> {
        val result = HashSet<Char>()
        val r2 = radiusPx * radiusPx
        for ((label, rect) in bounds) {
            val dx = point.x - rect.center.x
            val dy = point.y - rect.center.y
            if (dx * dx + dy * dy <= r2) {
                result.add(label[0].lowercaseChar())
            }
        }
        return result
    }

    private fun findNearestKey(point: Offset, bounds: Map<String, Rect>): Char? {
        for ((label, rect) in bounds) {
            if (rect.contains(point)) return label[0].lowercaseChar()
        }
        var bestChar: Char? = null
        var bestDist = Float.MAX_VALUE
        for ((label, rect) in bounds) {
            val dx = point.x - rect.center.x
            val dy = point.y - rect.center.y
            val dist = dx * dx + dy * dy
            if (dist < bestDist) {
                bestDist = dist
                bestChar = label[0].lowercaseChar()
            }
        }
        return bestChar
    }

    private fun normalizeChar(c: Char): Char = when (c.lowercaseChar()) {
        'á', 'à', 'â', 'ä', 'ã', 'å' -> 'a'
        'é', 'è', 'ê', 'ë' -> 'e'
        'í', 'ì', 'î', 'ï' -> 'i'
        'ó', 'ò', 'ô', 'ö', 'õ' -> 'o'
        'ú', 'ù', 'û', 'ü' -> 'u'
        'ñ' -> 'n'
        'ç' -> 'c'
        'ß' -> 's'
        else -> c.lowercaseChar()
    }

    private fun levenshtein(a: String, b: String): Int {
        val dp = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            var prev = i - 1
            dp[0] = i
            for (j in 1..b.length) {
                val temp = dp[j]
                dp[j] = if (a[i - 1] == b[j - 1]) prev else 1 + min(prev, min(dp[j], dp[j - 1]))
                prev = temp
            }
        }
        return dp[b.length]
    }
}
