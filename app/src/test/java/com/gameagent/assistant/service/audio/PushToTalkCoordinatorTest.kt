package com.gameagent.assistant.service.audio

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class PushToTalkCoordinatorTest {

    @Test
    fun quickReleaseDuringSlowStartSession_neverStartsMicrophoneAndCancelsSessionCleanly() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val startSessionEntered = CompletableDeferred<Unit>()
            val allowStartSessionFinish = CompletableDeferred<Unit>()
            val cancelCount = AtomicInteger(0)
            val closeCount = AtomicInteger(0)
            val micStartCount = AtomicInteger(0)
            val micStopCount = AtomicInteger(0)
            val listeningStates = CopyOnWriteArrayList<Pair<Boolean, String>>()

            val slowRecognizer = object : SpeechRecognizer, AutoCloseable {
                private val _events = MutableSharedFlow<AsrEvent>()
                override val events: Flow<AsrEvent> = _events.asSharedFlow()

                override suspend fun startSession() {
                    startSessionEntered.complete(Unit)
                    allowStartSessionFinish.await()
                }

                override suspend fun feedAudio(pcm16: ShortArray) = Unit
                override suspend fun finishSession() = Unit
                override fun cancel() {
                    cancelCount.incrementAndGet()
                }

                override fun close() {
                    closeCount.incrementAndGet()
                }
            }

            val coordinator = PushToTalkCoordinator(
                scope = scope,
                onPrepareBargeIn = {},
                createRecognizer = { slowRecognizer },
                releaseRecognizer = { rec ->
                    rec?.cancel()
                    (rec as? AutoCloseable)?.close()
                },
                onRecognizerReady = {},
                startRawAudioCapture = { _, _ ->
                    micStartCount.incrementAndGet()
                },
                stopRawAudioCapture = {
                    micStopCount.incrementAndGet()
                },
                onListeningStateChanged = { listening, status ->
                    listeningStates += listening to status
                },
                onError = { t, _ ->
                    throw AssertionError("Unexpected PTT error: ${t.message}", t)
                }
            )

            coordinator.onPressStart()
            withTimeout(2_000L) { startSessionEntered.await() }
            assertTrue(coordinator.isPressed)

            // User releases immediately while startSession() is still suspended
            coordinator.onPressRelease()
            assertFalse(coordinator.isPressed)
            assertFalse(coordinator.isCaptureActive)

            // Even if startSession unblocks right after, microphone must NEVER open
            allowStartSessionFinish.complete(Unit)
            delay(60L)

            assertEquals(0, micStartCount.get())
            assertTrue("Expected cancel() to be called", cancelCount.get() >= 1)
            assertTrue("Expected close() to be called", closeCount.get() >= 1)
            assertTrue(micStopCount.get() >= 1)
            assertTrue(listeningStates.none { it.first })
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun normalPressAndRelease_drainsFramesAndCallsFinishSession() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val finished = CompletableDeferred<Unit>()
            val fedFrames = CopyOnWriteArrayList<Short>()
            var frameCallback: ((ShortArray) -> Unit)? = null

            val recognizer = object : SpeechRecognizer {
                private val _events = MutableSharedFlow<AsrEvent>()
                override val events: Flow<AsrEvent> = _events.asSharedFlow()
                override suspend fun startSession() = Unit
                override suspend fun feedAudio(pcm16: ShortArray) {
                    fedFrames += pcm16[0]
                }

                override suspend fun finishSession() {
                    finished.complete(Unit)
                }

                override fun cancel() = Unit
            }

            val micStarted = CompletableDeferred<Unit>()
            val coordinator = PushToTalkCoordinator(
                scope = scope,
                onPrepareBargeIn = {},
                createRecognizer = { recognizer },
                releaseRecognizer = { it?.cancel() },
                onRecognizerReady = {},
                startRawAudioCapture = { onFrame, _ ->
                    frameCallback = onFrame
                    micStarted.complete(Unit)
                },
                stopRawAudioCapture = {},
                onListeningStateChanged = { _, _ -> },
                onError = { t, _ -> throw AssertionError("Unexpected PTT error", t) }
            )

            coordinator.onPressStart()
            withTimeout(2_000L) { micStarted.await() }
            delay(30L)
            assertTrue(coordinator.isCaptureActive)

            frameCallback?.invoke(shortArrayOf(11))
            frameCallback?.invoke(shortArrayOf(22))
            coordinator.onPressRelease()

            withTimeout(2_000L) { finished.await() }
            assertEquals(listOf<Short>(11, 22), fedFrames.toList())
            assertFalse(coordinator.isPressed)
            assertFalse(coordinator.isCaptureActive)
        } finally {
            scope.cancel()
        }
    }
}
