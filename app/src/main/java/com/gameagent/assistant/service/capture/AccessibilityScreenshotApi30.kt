package com.gameagent.assistant.service.capture

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.os.Build
import android.view.Display
import androidx.annotation.RequiresApi
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Android 11+ (API 30+) zero-prompt screenshotter backed by
 * [AccessibilityService.takeScreenshot]. Converts the returned HardwareBuffer
 * into a software ARGB_8888 [Bitmap] and closes the HardwareBuffer immediately.
 */
object AccessibilityScreenshotApi30 {

    @RequiresApi(Build.VERSION_CODES.R)
    suspend fun takeScreenshot(
        service: AccessibilityService,
        displayId: Int = Display.DEFAULT_DISPLAY
    ): Bitmap = suspendCancellableCoroutine { cont ->
        val callback = object : AccessibilityService.TakeScreenshotCallback {
            override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                val hardwareBuffer = screenshot.hardwareBuffer
                val colorSpace = screenshot.colorSpace
                val softwareBitmap = try {
                    val wrapped = Bitmap.wrapHardwareBuffer(hardwareBuffer, colorSpace)
                        ?: throw IllegalStateException("无法将无障碍截屏 HardwareBuffer 包装为 Bitmap。")
                    try {
                        wrapped.copy(Bitmap.Config.ARGB_8888, false)
                            ?: throw IllegalStateException("无法将 HardwareBuffer 复制为软件 ARGB_8888 Bitmap。")
                    } finally {
                        wrapped.recycle()
                    }
                } catch (e: Throwable) {
                    if (cont.isActive) {
                        cont.resumeWithException(e)
                    }
                    return
                } finally {
                    hardwareBuffer.close()
                }

                if (cont.isActive) {
                    cont.resume(softwareBitmap)
                } else {
                    softwareBitmap.recycle()
                }
            }

            override fun onFailure(errorCode: Int) {
                if (cont.isActive) {
                    cont.resumeWithException(ScreenCaptureGuard.exceptionForAccessibilityError(errorCode))
                }
            }
        }

        try {
            service.takeScreenshot(displayId, service.mainExecutor, callback)
        } catch (e: Throwable) {
            if (cont.isActive) {
                cont.resumeWithException(e)
            }
        }
    }
}
