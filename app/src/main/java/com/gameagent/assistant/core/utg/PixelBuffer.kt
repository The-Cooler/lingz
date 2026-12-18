package com.gameagent.assistant.core.utg

import android.graphics.Bitmap

/**
 * Pure-Kotlin ARGB pixel buffer for JVM-testable visual state hashing,
 * paired with an Android [Bitmap] adapter for runtime capture.
 */
class PixelBuffer(
    val width: Int,
    val height: Int,
    val argbPixels: IntArray
) {
    init {
        require(width > 0 && height > 0) {
            "PixelBuffer dimensions must be positive: ${width}x${height}"
        }
        require(argbPixels.size >= width * height) {
            "PixelBuffer array too small: expected at least ${width * height}, got ${argbPixels.size}"
        }
    }

    companion object {
        fun fromBitmap(bitmap: Bitmap): PixelBuffer {
            require(!bitmap.isRecycled) { "Cannot create PixelBuffer from recycled Bitmap" }
            val w = bitmap.width
            val h = bitmap.height
            val pixels = IntArray(w * h)
            bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
            return PixelBuffer(width = w, height = h, argbPixels = pixels)
        }
    }
}
