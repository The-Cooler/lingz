package com.gameagent.assistant.service.capture

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

class ScreenCaptureGuardTest {

    @Test
    fun `all zero argb samples are detected as black frame and throw FlagSecureException`() {
        val blackSamples = IntArray(64) { 0xFF000000.toInt() }
        assertTrue(ScreenCaptureGuard.isBlackFrame(blackSamples))
        assertThrows(FlagSecureException::class.java) {
            ScreenCaptureGuard.assertNotBlackSamples(blackSamples)
        }
    }

    @Test
    fun `empty samples are treated as black frame and throw FlagSecureException`() {
        assertTrue(ScreenCaptureGuard.isBlackFrame(intArrayOf()))
        assertThrows(FlagSecureException::class.java) {
            ScreenCaptureGuard.assertNotBlackSamples(intArrayOf())
        }
    }

    @Test
    fun `frame with visible ui pixel is not black frame and passes guard`() {
        val samples = IntArray(64) { 0xFF000000.toInt() }
        samples[31] = 0xFF228844.toInt()
        assertFalse(ScreenCaptureGuard.isBlackFrame(samples))
        ScreenCaptureGuard.assertNotBlackSamples(samples)
    }

    @Test
    fun `accessibility secure window error code 3 maps to FlagSecureException`() {
        val ex = ScreenCaptureGuard.exceptionForAccessibilityError(
            ScreenCaptureGuard.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW
        )
        assertTrue(ex is FlagSecureException)
        assertTrue(ex.message.orEmpty().contains("FLAG_SECURE"))
    }

    @Test
    fun `non-secure accessibility error codes map to IllegalStateException`() {
        val ex = ScreenCaptureGuard.exceptionForAccessibilityError(4)
        assertFalse(ex is FlagSecureException)
        assertTrue(ex is IllegalStateException)
    }

    @Test
    fun `route resolver uses accessibility on API 30+ and MediaProjection on API 26-29`() {
        assertEquals(ScreenCaptureRoute.MEDIA_PROJECTION_LEGACY, ScreenCaptureRouteResolver.resolve(26))
        assertEquals(ScreenCaptureRoute.MEDIA_PROJECTION_LEGACY, ScreenCaptureRouteResolver.resolve(29))
        assertTrue(ScreenCaptureRouteResolver.requiresMediaProjection(29))

        assertEquals(ScreenCaptureRoute.ACCESSIBILITY_API30, ScreenCaptureRouteResolver.resolve(30))
        assertEquals(ScreenCaptureRoute.ACCESSIBILITY_API30, ScreenCaptureRouteResolver.resolve(34))
        assertEquals(ScreenCaptureRoute.ACCESSIBILITY_API30, ScreenCaptureRouteResolver.resolve(35))
        assertFalse(ScreenCaptureRouteResolver.requiresMediaProjection(30))
        assertFalse(ScreenCaptureRouteResolver.requiresMediaProjection(34))
    }

    @Test
    fun `foreground service type resolver omits MEDIA_PROJECTION on API 34+ without projection session`() {
        val typeApi34NoProjection = ForegroundServiceTypeResolver.resolve(
            sdkInt = 34,
            hasMediaProjectionSession = false,
            micGranted = true
        )
        assertEquals(ForegroundServiceTypeResolver.TYPE_MICROPHONE, typeApi34NoProjection)
        assertEquals(0, typeApi34NoProjection and ForegroundServiceTypeResolver.TYPE_MEDIA_PROJECTION)

        val typeApi29WithProjection = ForegroundServiceTypeResolver.resolve(
            sdkInt = 29,
            hasMediaProjectionSession = true,
            micGranted = true
        )
        assertEquals(
            ForegroundServiceTypeResolver.TYPE_MEDIA_PROJECTION or ForegroundServiceTypeResolver.TYPE_MICROPHONE,
            typeApi29WithProjection
        )

        val typeApi28Legacy = ForegroundServiceTypeResolver.resolve(
            sdkInt = 28,
            hasMediaProjectionSession = true,
            micGranted = true
        )
        assertEquals(0, typeApi28Legacy)

        val typeApi34TextOnlyNoMic = ForegroundServiceTypeResolver.resolve(
            sdkInt = 34,
            hasMediaProjectionSession = false,
            micGranted = false
        )
        assertEquals(ForegroundServiceTypeResolver.TYPE_SPECIAL_USE, typeApi34TextOnlyNoMic)
    }

    @Test
    fun `coordinator routes API 30+ to accessibility with strict hide delay capture restore order`() = runTest {
        val events = mutableListOf<String>()
        var mediaProjectionCalled = false
        var recycled = false

        val coordinator = ScreenCaptureCoordinator(
            sdkInt = 34,
            settleDelayMs = 64L,
            delayFn = { ms -> events += "delay:$ms" },
            captureAccessibility = {
                events += "capture:a11y"
                intArrayOf(0xFF112233.toInt(), 0xFF445566.toInt())
            },
            captureMediaProjection = {
                mediaProjectionCalled = true
                intArrayOf(0xFFFFFFFF.toInt())
            },
            validateFrame = { samples ->
                events += "validate"
                ScreenCaptureGuard.assertNotBlackSamples(samples)
            },
            recycleFrame = { recycled = true }
        )

        val result = coordinator.captureCleanFrame(
            hideOverlays = { events += "hide" },
            restoreOverlays = { events += "restore" }
        )

        assertEquals(2, result.size)
        assertFalse(mediaProjectionCalled)
        assertFalse(recycled)
        assertEquals(
            listOf("hide", "delay:64", "capture:a11y", "validate", "restore"),
            events
        )
    }

    @Test
    fun `coordinator routes API 26-29 to MediaProjection fallback with hide delay capture restore`() = runTest {
        val events = mutableListOf<String>()
        var a11yCalled = false

        val coordinator = ScreenCaptureCoordinator(
            sdkInt = 29,
            settleDelayMs = 60L,
            delayFn = { ms -> events += "delay:$ms" },
            captureAccessibility = {
                a11yCalled = true
                intArrayOf(0xFFFFFFFF.toInt())
            },
            captureMediaProjection = {
                events += "capture:projection"
                intArrayOf(0xFF228844.toInt())
            },
            validateFrame = { samples ->
                events += "validate"
                ScreenCaptureGuard.assertNotBlackSamples(samples)
            },
            recycleFrame = {}
        )

        coordinator.captureCleanFrame(
            hideOverlays = { events += "hide" },
            restoreOverlays = { events += "restore" }
        )

        assertFalse(a11yCalled)
        assertEquals(
            listOf("hide", "delay:60", "capture:projection", "validate", "restore"),
            events
        )
    }

    @Test
    fun `coordinator restores overlays in finally when ERROR_TAKE_SCREENSHOT_SECURE_WINDOW occurs`() = runTest {
        val events = mutableListOf<String>()

        val coordinator = ScreenCaptureCoordinator<IntArray>(
            sdkInt = 31,
            settleDelayMs = 64L,
            delayFn = { ms -> events += "delay:$ms" },
            captureAccessibility = {
                events += "capture:a11y"
                throw ScreenCaptureGuard.exceptionForAccessibilityError(
                    ScreenCaptureGuard.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW
                )
            },
            captureMediaProjection = { error("Should not call MediaProjection on API 31") },
            validateFrame = { ScreenCaptureGuard.assertNotBlackSamples(it) },
            recycleFrame = {}
        )

        var caught: Throwable? = null
        try {
            coordinator.captureCleanFrame(
                hideOverlays = { events += "hide" },
                restoreOverlays = { events += "restore" }
            )
        } catch (t: Throwable) {
            caught = t
        }

        assertTrue(caught is FlagSecureException)
        assertEquals(
            listOf("hide", "delay:64", "capture:a11y", "restore"),
            events
        )
    }

    @Test
    fun `coordinator recycles black frame throws FlagSecureException and restores overlays in finally`() = runTest {
        val events = mutableListOf<String>()
        var recycled = false

        val coordinator = ScreenCaptureCoordinator<IntArray>(
            sdkInt = 28,
            settleDelayMs = 50L,
            delayFn = { ms -> events += "delay:$ms" },
            captureAccessibility = { error("Should not call Accessibility screenshot on API 28") },
            captureMediaProjection = {
                events += "capture:projection"
                IntArray(16) { 0xFF000000.toInt() }
            },
            validateFrame = { samples ->
                events += "validate"
                ScreenCaptureGuard.assertNotBlackSamples(samples)
            },
            recycleFrame = {
                recycled = true
                events += "recycle"
            }
        )

        var caught: Throwable? = null
        try {
            coordinator.captureCleanFrame(
                hideOverlays = { events += "hide" },
                restoreOverlays = { events += "restore" }
            )
        } catch (t: Throwable) {
            caught = t
        }

        assertTrue(caught is FlagSecureException)
        assertTrue(recycled)
        assertEquals(
            listOf("hide", "delay:50", "capture:projection", "validate", "recycle", "restore"),
            events
        )
    }

    @Test
    fun `coordinator still runs suspending restoreOverlays under NonCancellable when coroutine is cancelled`() =
        runBlocking {
            val events = CopyOnWriteArrayList<String>()
            val captureStarted = CompletableDeferred<Unit>()
            val restored = AtomicBoolean(false)

            val coordinator = ScreenCaptureCoordinator<IntArray>(
                sdkInt = 34,
                settleDelayMs = 50L,
                delayFn = { events += "delay:$it" },
                captureAccessibility = {
                    events += "capture:start"
                    captureStarted.complete(Unit)
                    suspendCancellableCoroutine { _ ->
                        // Wait until cancelled externally
                    }
                },
                captureMediaProjection = { error("Unused on API 34") },
                validateFrame = { ScreenCaptureGuard.assertNotBlackSamples(it) },
                recycleFrame = {}
            )

            val job = launch(Dispatchers.Default) {
                coordinator.captureCleanFrame(
                    hideOverlays = {
                        withContext(Dispatchers.IO) {
                            events += "hide"
                        }
                    },
                    restoreOverlays = {
                        // Suspending context switch inside finally must succeed under NonCancellable
                        withContext(Dispatchers.IO) {
                            restored.set(true)
                            events += "restore"
                        }
                    }
                )
            }

            captureStarted.await()
            job.cancelAndJoin()

            assertTrue(restored.get())
            assertEquals(listOf("hide", "delay:50", "capture:start", "restore"), events.toList())
        }
}
