package com.example.keyboard

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * High-performance digitizer micro-bounce filter for rapid typing.
 * Blocks hardware/capacitive duplicate re-strikes on the exact same key within [sameKeyBounceWindowMs]
 * of lifting while keeping 0ms latency for multi-finger rollover across different keys.
 */
class TouchKeyDebouncer(
    private val sameKeyBounceWindowMs: Long = DEFAULT_BOUNCE_WINDOW_MS
) {
    private val lastCommittedUpMsByKey = HashMap<String, Long>(32)

    fun shouldAcceptKeyDown(keyId: String, nowMs: Long): Boolean {
        val lastUp = lastCommittedUpMsByKey[keyId] ?: return true
        val elapsed = nowMs - lastUp
        // Allow if elapsed < 0 (clock reset) or elapsed >= bounce window
        return elapsed < 0L || elapsed >= sameKeyBounceWindowMs
    }

    fun recordKeyCommit(keyId: String, nowMs: Long) {
        lastCommittedUpMsByKey[keyId] = nowMs
    }

    fun reset() {
        lastCommittedUpMsByKey.clear()
    }

    companion object {
        const val DEFAULT_BOUNCE_WINDOW_MS = 24L
    }
}

/**
 * Tracks rapid double-spacebar presses for automatic ". " sentence ending
 * without blocking or re-triggering on a third consecutive space.
 */
class DoubleSpacePeriodTracker(
    private val windowMs: Long = DEFAULT_DOUBLE_SPACE_WINDOW_MS
) {
    private var lastSpaceTapMs: Long = 0L
    private var justConverted: Boolean = false

    fun isDoubleSpaceCandidate(nowMs: Long): Boolean {
        if (justConverted || lastSpaceTapMs <= 0L) return false
        val elapsed = nowMs - lastSpaceTapMs
        return elapsed in 0L..windowMs
    }

    fun recordNormalSpace(nowMs: Long) {
        lastSpaceTapMs = nowMs
        justConverted = false
    }

    fun recordConvertedPeriod() {
        lastSpaceTapMs = 0L
        justConverted = true
    }

    fun reset() {
        lastSpaceTapMs = 0L
        justConverted = false
    }

    companion object {
        const val DEFAULT_DOUBLE_SPACE_WINDOW_MS = 450L
    }
}

/**
 * Zero-allocation, row-biased spatial hit-tester.
 * Prioritizes exact bounds containment, then nearest edge with heavier vertical weighting (1.6x)
 * so rapid horizontal thumb movement never slips vertically into an adjacent row.
 */
object KeyboardHitTester {

    inline fun <T> findNearest(
        pos: Offset,
        candidates: List<T>,
        tolerancePx: Float,
        rectOf: (T) -> Rect
    ): T? {
        val count = candidates.size
        for (i in 0 until count) {
            val candidate = candidates[i]
            if (rectOf(candidate).contains(pos)) return candidate
        }
        val maxWeightedSq = tolerancePx * tolerancePx
        var best: T? = null
        var bestWeightedSq = Float.MAX_VALUE
        for (i in 0 until count) {
            val candidate = candidates[i]
            val rect = rectOf(candidate)
            val dx = pos.x - pos.x.coerceIn(rect.left, rect.right)
            val dy = (pos.y - pos.y.coerceIn(rect.top, rect.bottom)) * 1.6f
            val weightedSq = dx * dx + dy * dy
            if (weightedSq <= maxWeightedSq && weightedSq < bestWeightedSq) {
                bestWeightedSq = weightedSq
                best = candidate
            }
        }
        return best
    }

    fun <T> findNearest(
        pos: Offset,
        candidates: Iterable<T>,
        tolerancePx: Float,
        rectOf: (T) -> Rect
    ): T? {
        if (candidates is List<T>) {
            return findNearest(pos, candidates, tolerancePx, rectOf)
        }
        for (candidate in candidates) {
            if (rectOf(candidate).contains(pos)) return candidate
        }
        val maxWeightedSq = tolerancePx * tolerancePx
        var best: T? = null
        var bestWeightedSq = Float.MAX_VALUE
        for (candidate in candidates) {
            val rect = rectOf(candidate)
            val dx = pos.x - pos.x.coerceIn(rect.left, rect.right)
            val dy = (pos.y - pos.y.coerceIn(rect.top, rect.bottom)) * 1.6f
            val weightedSq = dx * dx + dy * dy
            if (weightedSq <= maxWeightedSq && weightedSq < bestWeightedSq) {
                bestWeightedSq = weightedSq
                best = candidate
            }
        }
        return best
    }
}

/**
 * Coalescing prediction debouncer with max-wait flush guarantee.
 * Prevents main-thread Binder IPC & dictionary churn during fast typing bursts while keeping
 * suggestions fresh during sustained typing.
 */
class TypingPredictionDebouncer(
    private val scope: CoroutineScope,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val debounceMs: Long = 80L,
    private val maxWaitMs: Long = 200L
) {
    private var pendingJob: Job? = null
    private var burstStartMs: Long = 0L

    fun submit(nowMs: Long, work: suspend () -> Unit) {
        if (burstStartMs == 0L || pendingJob?.isActive != true) {
            burstStartMs = nowMs
        }
        val waited = (nowMs - burstStartMs).coerceAtLeast(0L)
        val effectiveDelay = if (waited >= maxWaitMs) 0L else debounceMs.coerceAtMost(maxWaitMs - waited)

        pendingJob?.cancel()
        pendingJob = scope.launch(dispatcher) {
            if (effectiveDelay > 0L) {
                delay(effectiveDelay)
            }
            burstStartMs = 0L
            work()
        }
    }

    fun cancel() {
        pendingJob?.cancel()
        pendingJob = null
        burstStartMs = 0L
    }
}
