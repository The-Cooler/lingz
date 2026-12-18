package com.gameagent.assistant.service.capture

import android.graphics.Bitmap

/**
 * Raised when screen capture is blocked by Android FLAG_SECURE (either via
 * AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW = 3 or a black-frame sample check).
 */
class FlagSecureException(
    message: String,
    cause: Throwable? = null
) : IllegalStateException(message, cause)

object ScreenCaptureGuard {

    /** Mirrors [android.accessibilityservice.AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW]. */
    const val ERROR_TAKE_SCREENSHOT_SECURE_WINDOW = 3

    private const val ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR = 1
    private const val ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS = 2
    private const val ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT = 4
    private const val ERROR_TAKE_SCREENSHOT_INVALID_DISPLAY = 5
    private const val ERROR_TAKE_SCREENSHOT_INVALID_WINDOW = 6

    private const val BLACK_CHANNEL_THRESHOLD = 4
    private const val SAMPLE_GRID_SIZE = 16

    fun exceptionForAccessibilityError(errorCode: Int): RuntimeException = when (errorCode) {
        ERROR_TAKE_SCREENSHOT_SECURE_WINDOW -> FlagSecureException(
            "目标窗口启用了 FLAG_SECURE 防截屏保护（ERROR_TAKE_SCREENSHOT_SECURE_WINDOW=3），已中止采图且未送入模型。"
        )
        ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS -> IllegalStateException(
            "无障碍截屏权限不足（errorCode=$errorCode），请确认已开启「灵指触控」无障碍服务并授予截屏能力。"
        )
        ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT -> IllegalStateException(
            "无障碍截屏调用间隔过短（errorCode=$errorCode），请稍后重试。"
        )
        ERROR_TAKE_SCREENSHOT_INVALID_DISPLAY -> IllegalStateException(
            "无障碍截屏目标显示器无效（errorCode=$errorCode）。"
        )
        ERROR_TAKE_SCREENSHOT_INVALID_WINDOW -> IllegalStateException(
            "无障碍截屏目标窗口无效（errorCode=$errorCode）。"
        )
        ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR -> IllegalStateException(
            "系统无障碍截屏内部错误（errorCode=$errorCode）。"
        )
        else -> IllegalStateException("无障碍截屏失败（errorCode=$errorCode）。")
    }

    fun isBlackFrame(argbSamples: IntArray): Boolean {
        if (argbSamples.isEmpty()) return true
        for (pixel in argbSamples) {
            val r = (pixel shr 16) and 0xFF
            val g = (pixel shr 8) and 0xFF
            val b = pixel and 0xFF
            if (r > BLACK_CHANNEL_THRESHOLD ||
                g > BLACK_CHANNEL_THRESHOLD ||
                b > BLACK_CHANNEL_THRESHOLD
            ) {
                return false
            }
        }
        return true
    }

    fun assertNotBlackSamples(argbSamples: IntArray) {
        if (isBlackFrame(argbSamples)) {
            throw FlagSecureException(
                "检测到全黑截屏帧（目标应用可能启用了 FLAG_SECURE 防截屏或屏幕尚未渲染），已中止采图且未送入模型。"
            )
        }
    }

    fun assertNotBlackFrame(bitmap: Bitmap) {
        val width = bitmap.width
        val height = bitmap.height
        if (width <= 0 || height <= 0) {
            throw FlagSecureException("截屏尺寸异常：${width}x${height}。")
        }

        val cols = minOf(SAMPLE_GRID_SIZE, width)
        val rows = minOf(SAMPLE_GRID_SIZE, height)
        val samples = IntArray(cols * rows)
        var idx = 0
        for (row in 0 until rows) {
            val y = (row * height) / rows
            for (col in 0 until cols) {
                val x = (col * width) / cols
                samples[idx++] = bitmap.getPixel(x, y)
            }
        }

        assertNotBlackSamples(samples)
    }
}
