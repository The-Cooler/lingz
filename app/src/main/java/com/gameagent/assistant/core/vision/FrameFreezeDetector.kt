package com.gameagent.assistant.core.vision

import android.graphics.Bitmap
import kotlinx.coroutines.delay
import kotlin.math.sqrt

/**
 * Lightweight, pure-JVM testable frame signature downsampled onto a fixed `gridSize x gridSize`
 * RGB grid with normalized `[0f..1f]` channel intensities.
 */
class FrameFingerprint(
    val gridWidth: Int,
    val gridHeight: Int,
    val rgbSamples: FloatArray
) {
    init {
        require(gridWidth > 0 && gridHeight > 0) {
            "Grid dimensions must be positive: ${gridWidth}x${gridHeight}"
        }
        require(rgbSamples.size == gridWidth * gridHeight * 3) {
            "Expected ${gridWidth * gridHeight * 3} RGB samples, got ${rgbSamples.size}"
        }
    }

    companion object {
        const val DEFAULT_GRID_SIZE = 32
        const val DEFAULT_SIMILARITY_THRESHOLD = 0.95

        /**
         * Samples an ARGB pixel buffer into a [FrameFingerprint] using area-averaged grid cells
         * so sub-pixel anti-aliasing / tiny rendering jitter stays smooth.
         */
        fun fromArgbPixels(
            pixels: IntArray,
            width: Int,
            height: Int,
            gridSize: Int = DEFAULT_GRID_SIZE
        ): FrameFingerprint {
            require(width > 0 && height > 0) { "Image dimensions must be positive: ${width}x${height}" }
            require(pixels.size >= width * height) {
                "Pixel buffer too small: expected at least ${width * height}, got ${pixels.size}"
            }
            require(gridSize > 0) { "gridSize must be positive: $gridSize" }

            val samples = FloatArray(gridSize * gridSize * 3)
            var outIdx = 0

            for (gy in 0 until gridSize) {
                val yStart = (gy * height) / gridSize
                val yEnd = (((gy + 1) * height) / gridSize).coerceAtLeast(yStart + 1).coerceAtMost(height)
                for (gx in 0 until gridSize) {
                    val xStart = (gx * width) / gridSize
                    val xEnd = (((gx + 1) * width) / gridSize).coerceAtLeast(xStart + 1).coerceAtMost(width)

                    var sumR = 0L
                    var sumG = 0L
                    var sumB = 0L
                    var count = 0L

                    for (y in yStart until yEnd) {
                        val rowOffset = y * width
                        for (x in xStart until xEnd) {
                            val argb = pixels[rowOffset + x]
                            sumR += (argb ushr 16) and 0xFF
                            sumG += (argb ushr 8) and 0xFF
                            sumB += argb and 0xFF
                            count++
                        }
                    }

                    val norm = 255f * count.coerceAtLeast(1L).toFloat()
                    samples[outIdx++] = sumR / norm
                    samples[outIdx++] = sumG / norm
                    samples[outIdx++] = sumB / norm
                }
            }

            return FrameFingerprint(
                gridWidth = gridSize,
                gridHeight = gridSize,
                rgbSamples = samples
            )
        }

        fun fromBitmap(
            bitmap: Bitmap,
            gridSize: Int = DEFAULT_GRID_SIZE
        ): FrameFingerprint {
            require(!bitmap.isRecycled) { "Cannot fingerprint recycled Bitmap" }
            val w = bitmap.width
            val h = bitmap.height
            val pixels = IntArray(w * h)
            bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
            return fromArgbPixels(pixels, w, h, gridSize)
        }

        /**
         * Computes bounded frame similarity in `[0.0, 1.0]` (`1.0` for identical frames,
         * `0.0` for maximally opposite black-vs-white frames). Uses `1 - RMSE` across
         * normalized RGB channels so both luminance shifts and localized color/UI changes
         * are reliably detected without NaN on solid-color frames.
         */
        fun computeSimilarity(a: FrameFingerprint, b: FrameFingerprint): Double {
            require(a.gridWidth == b.gridWidth && a.gridHeight == b.gridHeight) {
                "Fingerprint grid mismatch: ${a.gridWidth}x${a.gridHeight} vs ${b.gridWidth}x${b.gridHeight}"
            }
            val n = a.rgbSamples.size
            require(b.rgbSamples.size == n) {
                "Fingerprint sample size mismatch: $n vs ${b.rgbSamples.size}"
            }
            if (n == 0) return 1.0

            var sumSq = 0.0
            for (i in 0 until n) {
                val diff = (a.rgbSamples[i] - b.rgbSamples[i]).toDouble()
                sumSq += diff * diff
            }
            val rmse = sqrt(sumSq / n.toDouble())
            return (1.0 - rmse).coerceIn(0.0, 1.0)
        }
    }
}

sealed class WaitFreezesResult {
    data class Frozen(
        val elapsedMs: Long,
        val samplesTaken: Int,
        val lastSimilarity: Double
    ) : WaitFreezesResult()

    data class TimedOut(
        val elapsedMs: Long,
        val samplesTaken: Int,
        val lastSimilarity: Double
    ) : WaitFreezesResult()
}

/**
 * MaaFramework-style `wait_freezes` engine.
 * Accumulates freeze duration while consecutive frame similarity stays `>= threshold`,
 * resets the freeze timer whenever visual motion drops similarity below `threshold`,
 * and stops at `timeoutMs`.
 */
class WaitFreezesEngine {

    suspend fun waitUntilFrozen(
        freezeTimeMs: Long,
        threshold: Double = FrameFingerprint.DEFAULT_SIMILARITY_THRESHOLD,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS,
        sampleFrame: suspend () -> FrameFingerprint,
        clock: () -> Long = { System.currentTimeMillis() },
        delayFn: (suspend (Long) -> Unit)? = null
    ): WaitFreezesResult {
        require(freezeTimeMs >= 0L) { "freezeTimeMs must be >= 0, got $freezeTimeMs" }
        require(threshold in 0.0..1.0) { "threshold must be in [0.0, 1.0], got $threshold" }
        require(timeoutMs >= 0L) { "timeoutMs must be >= 0, got $timeoutMs" }
        require(pollIntervalMs > 0L) { "pollIntervalMs must be > 0, got $pollIntervalMs" }

        val startMs = clock()
        var previous = sampleFrame()
        var samplesTaken = 1
        var lastSimilarity = 1.0

        if (freezeTimeMs == 0L) {
            return WaitFreezesResult.Frozen(
                elapsedMs = (clock() - startMs).coerceAtLeast(0L),
                samplesTaken = samplesTaken,
                lastSimilarity = lastSimilarity
            )
        }

        var stableSinceMs = startMs

        while (true) {
            val nowBeforeWait = clock()
            val totalElapsedBeforeWait = nowBeforeWait - startMs
            if (totalElapsedBeforeWait >= timeoutMs) {
                return WaitFreezesResult.TimedOut(
                    elapsedMs = totalElapsedBeforeWait,
                    samplesTaken = samplesTaken,
                    lastSimilarity = lastSimilarity
                )
            }

            val remainingTimeout = timeoutMs - totalElapsedBeforeWait
            val sleepMs = minOf(pollIntervalMs, remainingTimeout).coerceAtLeast(1L)
            if (delayFn != null) {
                delayFn(sleepMs)
            } else {
                delay(sleepMs)
            }

            val current = sampleFrame()
            samplesTaken++
            val nowMs = clock()
            lastSimilarity = FrameFingerprint.computeSimilarity(previous, current)
            previous = current

            if (lastSimilarity >= threshold) {
                val stableElapsed = nowMs - stableSinceMs
                if (stableElapsed >= freezeTimeMs) {
                    return WaitFreezesResult.Frozen(
                        elapsedMs = (nowMs - startMs).coerceAtLeast(0L),
                        samplesTaken = samplesTaken,
                        lastSimilarity = lastSimilarity
                    )
                }
            } else {
                stableSinceMs = nowMs
            }

            val totalElapsed = nowMs - startMs
            if (totalElapsed >= timeoutMs) {
                return WaitFreezesResult.TimedOut(
                    elapsedMs = totalElapsed,
                    samplesTaken = samplesTaken,
                    lastSimilarity = lastSimilarity
                )
            }
        }
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS = 10_000L
        const val DEFAULT_POLL_INTERVAL_MS = 200L
    }
}

sealed class UploadGateDecision {
    data class AllowUpload(
        val reason: String,
        val similarityToPrevious: Double?
    ) : UploadGateDecision()

    data class SkipDuplicateFrame(
        val similarity: Double
    ) : UploadGateDecision()
}

/**
 * Prevents the real-time VLM loop from burning tokens by repeatedly uploading identical
 * static screenshots when no visual change, new user intent, or post-action forced refresh
 * has occurred.
 */
class FrameUploadThrottleGate(
    private val similarityThreshold: Double = FrameFingerprint.DEFAULT_SIMILARITY_THRESHOLD
) {
    init {
        require(similarityThreshold in 0.0..1.0) {
            "similarityThreshold must be in [0.0, 1.0], got $similarityThreshold"
        }
    }

    private var lastFingerprint: FrameFingerprint? = null
    private var lastIntent: String? = null
    private var lastTurnId: Long = Long.MIN_VALUE

    @Synchronized
    fun evaluate(
        fingerprint: FrameFingerprint,
        intent: String,
        turnId: Long,
        forceRefreshAfterAction: Boolean = false
    ): UploadGateDecision {
        val prev = lastFingerprint
        if (prev == null) {
            commit(fingerprint, intent, turnId)
            return UploadGateDecision.AllowUpload(
                reason = "initial_frame",
                similarityToPrevious = null
            )
        }

        val similarity = FrameFingerprint.computeSimilarity(prev, fingerprint)

        if (forceRefreshAfterAction) {
            commit(fingerprint, intent, turnId)
            return UploadGateDecision.AllowUpload(
                reason = "force_refresh_after_action",
                similarityToPrevious = similarity
            )
        }

        if (intent != lastIntent || turnId != lastTurnId) {
            commit(fingerprint, intent, turnId)
            return UploadGateDecision.AllowUpload(
                reason = "new_user_intent",
                similarityToPrevious = similarity
            )
        }

        if (similarity < similarityThreshold) {
            commit(fingerprint, intent, turnId)
            return UploadGateDecision.AllowUpload(
                reason = "frame_changed",
                similarityToPrevious = similarity
            )
        }

        return UploadGateDecision.SkipDuplicateFrame(similarity = similarity)
    }

    /**
     * Clears the last committed baseline so a failed/cancelled upload does not block retry.
     */
    @Synchronized
    fun invalidate() {
        lastFingerprint = null
        lastIntent = null
        lastTurnId = Long.MIN_VALUE
    }

    private fun commit(fingerprint: FrameFingerprint, intent: String, turnId: Long) {
        lastFingerprint = fingerprint
        lastIntent = intent
        lastTurnId = turnId
    }
}
