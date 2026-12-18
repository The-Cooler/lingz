package com.gameagent.assistant.core.utg

import com.gameagent.assistant.service.accessibility.NormalizedPoint
import kotlin.math.roundToInt

/**
 * Pure-Kotlin 64-bit dHash, 3x3 partitioned dHash, and local 8%x8% patch dHash
 * for zero-OCR game canvas page fingerprinting.
 */
object GameCanvasDHash {
    const val GLOBAL_CLUSTER_HAMMING_THRESHOLD = 8
    const val NO_CHANGE_HAMMING_THRESHOLD = 3
    const val DEFAULT_GRID_TILE_POPUP_THRESHOLD = 8
    const val DEFAULT_PATCH_RATIO = 0.08f

    const val TOP_STATUS_BAR_CROP_RATIO = 0.10f
    const val BOTTOM_GESTURE_CROP_RATIO = 0.05f

    private const val GRID_COLS = 9
    private const val GRID_ROWS = 8
    private const val PARTITION_COLS = 3
    private const val PARTITION_ROWS = 3

    data class PixelRegion(
        val x: Int,
        val y: Int,
        val width: Int,
        val height: Int
    )

    fun cropStatusAndGestureBars(width: Int, height: Int): PixelRegion {
        require(width > 0 && height > 0) { "Image dimensions must be positive: ${width}x${height}" }
        val top = (height * TOP_STATUS_BAR_CROP_RATIO).roundToInt()
            .coerceIn(0, (height - 1).coerceAtLeast(0))
        val bottomCut = (height * BOTTOM_GESTURE_CROP_RATIO).roundToInt()
            .coerceIn(0, (height - top - 1).coerceAtLeast(0))
        val activeHeight = (height - top - bottomCut).coerceAtLeast(1)
        return PixelRegion(x = 0, y = top, width = width, height = activeHeight)
    }

    fun computeGlobalDHash(buffer: PixelBuffer): Long {
        val active = cropStatusAndGestureBars(buffer.width, buffer.height)
        return computeRegionDHash(buffer, active.x, active.y, active.width, active.height)
    }

    fun computeGridDHash(buffer: PixelBuffer): LongArray {
        val active = cropStatusAndGestureBars(buffer.width, buffer.height)
        val hashes = LongArray(PARTITION_ROWS * PARTITION_COLS)
        var idx = 0
        for (row in 0 until PARTITION_ROWS) {
            val yStart = active.y + (row * active.height) / PARTITION_ROWS
            val yEnd = (active.y + ((row + 1) * active.height) / PARTITION_ROWS)
                .coerceAtLeast(yStart + 1)
                .coerceAtMost(active.y + active.height)
            for (col in 0 until PARTITION_COLS) {
                val xStart = active.x + (col * active.width) / PARTITION_COLS
                val xEnd = (active.x + ((col + 1) * active.width) / PARTITION_COLS)
                    .coerceAtLeast(xStart + 1)
                    .coerceAtMost(active.x + active.width)
                hashes[idx++] = computeRegionDHash(
                    buffer = buffer,
                    rx = xStart,
                    ry = yStart,
                    rw = (xEnd - xStart).coerceAtLeast(1),
                    rh = (yEnd - yStart).coerceAtLeast(1)
                )
            }
        }
        return hashes
    }

    fun patchDhash(
        buffer: PixelBuffer,
        normCenterX: Float,
        normCenterY: Float,
        patchRatio: Float = DEFAULT_PATCH_RATIO
    ): String {
        val cx = normCenterX.coerceIn(0f, 1f) * buffer.width
        val cy = normCenterY.coerceIn(0f, 1f) * buffer.height
        val ratio = patchRatio.coerceIn(0.01f, 1.0f)
        val patchW = (buffer.width * ratio).roundToInt().coerceIn(1, buffer.width)
        val patchH = (buffer.height * ratio).roundToInt().coerceIn(1, buffer.height)
        val rx = (cx - patchW / 2f).roundToInt().coerceIn(0, (buffer.width - patchW).coerceAtLeast(0))
        val ry = (cy - patchH / 2f).roundToInt().coerceIn(0, (buffer.height - patchH).coerceAtLeast(0))
        return toHex64(computeRegionDHash(buffer, rx, ry, patchW, patchH))
    }

    fun patchDhash(
        buffer: PixelBuffer,
        normalizedPoint: NormalizedPoint,
        patchRatio: Float = DEFAULT_PATCH_RATIO
    ): String = patchDhash(
        buffer = buffer,
        normCenterX = normalizedPoint.x / 1000f,
        normCenterY = normalizedPoint.y / 1000f,
        patchRatio = patchRatio
    )

    fun computeRegionDHash(
        buffer: PixelBuffer,
        rx: Int,
        ry: Int,
        rw: Int,
        rh: Int
    ): Long {
        val safeX = rx.coerceIn(0, buffer.width - 1)
        val safeY = ry.coerceIn(0, buffer.height - 1)
        val safeW = rw.coerceIn(1, buffer.width - safeX)
        val safeH = rh.coerceIn(1, buffer.height - safeY)

        val lumaGrid = DoubleArray(GRID_ROWS * GRID_COLS)
        if (safeW >= GRID_COLS && safeH >= GRID_ROWS) {
            val strideX = (safeW / 180).coerceAtLeast(1)
            val strideY = (safeH / 160).coerceAtLeast(1)
            for (gy in 0 until GRID_ROWS) {
                val y0 = safeY + (gy * safeH) / GRID_ROWS
                val y1 = (safeY + ((gy + 1) * safeH) / GRID_ROWS)
                    .coerceAtLeast(y0 + 1)
                    .coerceAtMost(safeY + safeH)
                for (gx in 0 until GRID_COLS) {
                    val x0 = safeX + (gx * safeW) / GRID_COLS
                    val x1 = (safeX + ((gx + 1) * safeW) / GRID_COLS)
                        .coerceAtLeast(x0 + 1)
                        .coerceAtMost(safeX + safeW)

                    var sum = 0L
                    var count = 0L
                    var y = y0
                    while (y < y1) {
                        val rowOffset = y * buffer.width
                        var x = x0
                        while (x < x1) {
                            sum += rgbToLuma256(buffer.argbPixels[rowOffset + x])
                            count++
                            x += strideX
                        }
                        y += strideY
                    }
                    lumaGrid[gy * GRID_COLS + gx] = if (count > 0L) sum.toDouble() / count.toDouble() else 0.0
                }
            }
        } else {
            for (gy in 0 until GRID_ROWS) {
                val fy = safeY + ((gy + 0.5) * safeH / GRID_ROWS.toDouble()) - 0.5
                val sy = fy.roundToInt().coerceIn(safeY, safeY + safeH - 1)
                val rowOffset = sy * buffer.width
                for (gx in 0 until GRID_COLS) {
                    val fx = safeX + ((gx + 0.5) * safeW / GRID_COLS.toDouble()) - 0.5
                    val sx = fx.roundToInt().coerceIn(safeX, safeX + safeW - 1)
                    lumaGrid[gy * GRID_COLS + gx] = rgbToLuma256(buffer.argbPixels[rowOffset + sx]).toDouble()
                }
            }
        }

        var hash = 0L
        for (gy in 0 until GRID_ROWS) {
            val rowBase = gy * GRID_COLS
            for (gx in 0 until (GRID_COLS - 1)) {
                if (lumaGrid[rowBase + gx] > lumaGrid[rowBase + gx + 1]) {
                    hash = hash or (1L shl (gy * 8 + gx))
                }
            }
        }
        return hash
    }

    private fun rgbToLuma256(argb: Int): Int {
        val r = (argb ushr 16) and 0xFF
        val g = (argb ushr 8) and 0xFF
        val b = argb and 0xFF
        return (299 * r + 587 * g + 114 * b) / 1000
    }

    fun hammingDistance(a: Long, b: Long): Int = java.lang.Long.bitCount(a xor b)

    fun hammingDistanceHex(hexA: String, hexB: String): Int? {
        val a = parseHex64(hexA) ?: return null
        val b = parseHex64(hexB) ?: return null
        return hammingDistance(a, b)
    }

    fun toHex64(hash: Long): String = java.lang.Long.toUnsignedString(hash, 16).padStart(16, '0')

    fun parseHex64(hex: String): Long? {
        val clean = hex.trim()
        if (clean.length != 16) return null
        return runCatching { java.lang.Long.parseUnsignedLong(clean, 16) }.getOrNull()
    }

    fun gridToHex(grid: LongArray): String = grid.joinToString(":") { toHex64(it) }

    fun parseGridHex(hex: String): LongArray? {
        val clean = hex.trim()
        if (clean.isEmpty()) return null
        val parts = clean.split(':')
        if (parts.size != PARTITION_ROWS * PARTITION_COLS) return null
        val result = LongArray(parts.size)
        for (i in parts.indices) {
            result[i] = parseHex64(parts[i]) ?: return null
        }
        return result
    }

    fun maxTileHamming(a: LongArray, b: LongArray): Int {
        if (a.size != b.size || a.isEmpty()) return Int.MAX_VALUE
        var maxDist = 0
        for (i in a.indices) {
            val d = hammingDistance(a[i], b[i])
            if (d > maxDist) maxDist = d
        }
        return maxDist
    }

    fun hasSignificantGridChange(
        a: LongArray?,
        b: LongArray?,
        tileThreshold: Int = DEFAULT_GRID_TILE_POPUP_THRESHOLD
    ): Boolean {
        if (a == null || b == null || a.isEmpty() || b.isEmpty() || a.size != b.size) {
            return false
        }
        return maxTileHamming(a, b) > tileThreshold
    }
}
