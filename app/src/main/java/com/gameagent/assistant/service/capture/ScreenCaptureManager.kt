package com.gameagent.assistant.service.capture

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.gameagent.assistant.service.accessibility.GameAccessibilityService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

enum class ScreenCaptureRoute {
    ACCESSIBILITY_API30,
    MEDIA_PROJECTION_LEGACY
}

object ScreenCaptureRouteResolver {
    const val ACCESSIBILITY_SCREENSHOT_MIN_API = 30

    fun resolve(sdkInt: Int): ScreenCaptureRoute =
        if (sdkInt >= ACCESSIBILITY_SCREENSHOT_MIN_API) {
            ScreenCaptureRoute.ACCESSIBILITY_API30
        } else {
            ScreenCaptureRoute.MEDIA_PROJECTION_LEGACY
        }

    fun requiresMediaProjection(sdkInt: Int): Boolean =
        resolve(sdkInt) == ScreenCaptureRoute.MEDIA_PROJECTION_LEGACY
}

/**
 * Pure-Kotlin coordinator that serializes clean-frame captures, routes between
 * API 30+ AccessibilityService screenshot and API 26-29 MediaProjection fallback,
 * enforces flicker-free hide -> settle delay -> capture -> finally restore, and
 * validates frames via [validateFrame] before returning.
 */
class ScreenCaptureCoordinator<T>(
    private val sdkInt: Int,
    private val settleDelayMs: Long = DEFAULT_OVERLAY_SETTLE_MS,
    private val delayFn: suspend (Long) -> Unit = { delay(it) },
    private val prepareCapture: (ScreenCaptureRoute) -> Unit = {},
    private val captureAccessibility: suspend () -> T,
    private val captureMediaProjection: suspend () -> T,
    private val validateFrame: (T) -> Unit,
    private val recycleFrame: (T) -> Unit
) {
    private val captureMutex = Mutex()

    init {
        require(settleDelayMs in MIN_OVERLAY_SETTLE_MS..MAX_OVERLAY_SETTLE_MS) {
            "Overlay settle delay ($settleDelayMs ms) must be within ${MIN_OVERLAY_SETTLE_MS}..${MAX_OVERLAY_SETTLE_MS} ms"
        }
    }

    suspend fun captureCleanFrame(
        hideOverlays: suspend () -> Unit,
        restoreOverlays: suspend () -> Unit
    ): T = captureMutex.withLock {
        val route = ScreenCaptureRouteResolver.resolve(sdkInt)
        prepareCapture(route)

        try {
            hideOverlays()
            delayFn(settleDelayMs)

            val frame = when (route) {
                ScreenCaptureRoute.ACCESSIBILITY_API30 -> captureAccessibility()
                ScreenCaptureRoute.MEDIA_PROJECTION_LEGACY -> captureMediaProjection()
            }

            try {
                validateFrame(frame)
                frame
            } catch (e: Throwable) {
                recycleFrame(frame)
                throw e
            }
        } finally {
            withContext(NonCancellable) {
                restoreOverlays()
            }
        }
    }

    companion object {
        const val MIN_OVERLAY_SETTLE_MS = 50L
        const val MAX_OVERLAY_SETTLE_MS = 100L
        const val DEFAULT_OVERLAY_SETTLE_MS = 64L
    }
}

class ScreenCaptureManager(
    context: Context,
    private val accessibilityServiceProvider: () -> AccessibilityService? = {
        GameAccessibilityService.instance
    }
) {
    private val appContext = context.applicationContext
    private val projectionManager =
        appContext.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
    private val handler = Handler(Looper.getMainLooper())

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureWidth: Int = 0
    private var captureHeight: Int = 0

    val hasActiveMediaProjection: Boolean
        get() = mediaProjection != null && imageReader != null

    val isReady: Boolean
        get() = when (ScreenCaptureRouteResolver.resolve(Build.VERSION.SDK_INT)) {
            ScreenCaptureRoute.ACCESSIBILITY_API30 -> accessibilityServiceProvider() != null
            ScreenCaptureRoute.MEDIA_PROJECTION_LEGACY -> hasActiveMediaProjection
        }

    private val coordinator = ScreenCaptureCoordinator<Bitmap>(
        sdkInt = Build.VERSION.SDK_INT,
        settleDelayMs = ScreenCaptureCoordinator.DEFAULT_OVERLAY_SETTLE_MS,
        prepareCapture = { route ->
            when (route) {
                ScreenCaptureRoute.ACCESSIBILITY_API30 -> {
                    if (accessibilityServiceProvider() == null) {
                        throw IllegalStateException("无障碍服务未连接，无法执行 Android 11+ 免弹窗截屏。")
                    }
                }
                ScreenCaptureRoute.MEDIA_PROJECTION_LEGACY -> {
                    val reader = imageReader
                        ?: throw IllegalStateException("MediaProjection 尚未授权或已失效，请重新开启屏幕录制权限。")
                    // Drain any stale pre-hide frame so the next frame reflects the hidden overlay state.
                    reader.acquireLatestImage()?.close()
                }
            }
        },
        captureAccessibility = {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                throw IllegalStateException("当前系统版本低于 Android 11 (API 30)，不支持无障碍截屏。")
            }
            val service = accessibilityServiceProvider()
                ?: throw IllegalStateException("无障碍服务未连接，无法执行 Android 11+ 免弹窗截屏。")
            AccessibilityScreenshotApi30.takeScreenshot(service)
        },
        captureMediaProjection = {
            val reader = imageReader
                ?: throw IllegalStateException("MediaProjection 尚未授权或已失效，请重新开启屏幕录制权限。")
            withContext(Dispatchers.Default) {
                acquireLatestBitmapWithRetry(reader)
            }
        },
        validateFrame = { bitmap -> ScreenCaptureGuard.assertNotBlackFrame(bitmap) },
        recycleFrame = { bitmap -> if (!bitmap.isRecycled) bitmap.recycle() }
    )

    @SuppressLint("WrongConstant")
    fun initialize(
        resultCode: Int,
        data: Intent,
        width: Int,
        height: Int,
        densityDpi: Int,
        onProjectionStopped: () -> Unit
    ) {
        release()
        val projection = projectionManager.getMediaProjection(resultCode, data)
            ?: throw IllegalStateException("MediaProjection 授权失败：无法获取投屏会话。")

        projection.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                release()
                onProjectionStopped()
            }
        }, handler)

        val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3)
        val display = projection.createVirtualDisplay(
            VIRTUAL_DISPLAY_NAME,
            width,
            height,
            densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            handler
        )

        mediaProjection = projection
        imageReader = reader
        virtualDisplay = display
        captureWidth = width
        captureHeight = height
    }

    suspend fun captureCleanFrame(
        hideOverlays: suspend () -> Unit,
        restoreOverlays: suspend () -> Unit
    ): Bitmap = coordinator.captureCleanFrame(
        hideOverlays = hideOverlays,
        restoreOverlays = restoreOverlays
    )

    private suspend fun acquireLatestBitmapWithRetry(reader: ImageReader): Bitmap {
        repeat(MAX_ACQUIRE_ATTEMPTS) {
            val image = reader.acquireLatestImage()
            if (image != null) {
                image.use { img ->
                    val plane = img.planes[0]
                    val buffer = plane.buffer
                    val pixelStride = plane.pixelStride
                    val rowStride = plane.rowStride
                    val rowPadding = rowStride - pixelStride * captureWidth
                    val paddedWidth = captureWidth + rowPadding / pixelStride

                    val paddedBitmap = Bitmap.createBitmap(
                        paddedWidth,
                        captureHeight,
                        Bitmap.Config.ARGB_8888
                    )
                    paddedBitmap.copyPixelsFromBuffer(buffer)

                    return if (paddedWidth == captureWidth) {
                        paddedBitmap
                    } else {
                        Bitmap.createBitmap(paddedBitmap, 0, 0, captureWidth, captureHeight).also {
                            paddedBitmap.recycle()
                        }
                    }
                }
            }
            delay(30L)
        }
        throw IllegalStateException("截屏超时：VirtualDisplay 未产生有效图像帧。")
    }

    fun release() {
        virtualDisplay?.release()
        virtualDisplay = null
        imageReader?.close()
        imageReader = null
        mediaProjection?.stop()
        mediaProjection = null
    }

    private companion object {
        const val VIRTUAL_DISPLAY_NAME = "GameAgentScreenCapture"
        const val MAX_ACQUIRE_ATTEMPTS = 24
    }
}
