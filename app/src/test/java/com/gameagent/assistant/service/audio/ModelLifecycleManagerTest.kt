package com.gameagent.assistant.service.audio

import com.gameagent.assistant.core.config.VoiceMode
import com.gameagent.assistant.service.accessibility.GameAccessibilityService
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelLifecycleManagerTest {

    @Test
    fun textOnlyMode_neverLoadsModelsOrStartsAudioCapture() {
        val events = mutableListOf<String>()
        val manager = ModelLifecycleManager(
            loadVadEngine = { events += "loadVad" },
            loadRecognizer = { events += "loadRecognizer" },
            stopAudioCapture = { events += "stopAudio" },
            closeRecognizer = { events += "closeRecognizer" },
            closeVadEngine = { events += "closeVad" },
            releaseVisualCaches = { events += "releaseVisual" }
        )

        assertFalse(manager.isVadLoaded)
        assertFalse(manager.isRecognizerLoaded)

        val loaded = manager.ensureVoiceModelsLoaded(
            voiceMode = VoiceMode.TEXT_ONLY,
            requireVad = true,
            requireRecognizer = true
        )
        assertFalse(loaded)
        assertFalse(manager.isVadLoaded)
        assertFalse(manager.isRecognizerLoaded)
        assertFalse("loadVad" in events)
        assertFalse("loadRecognizer" in events)
    }

    @Test
    fun orderedRelease_onStopSwitchToTextOnlyAndSwipeKill() {
        val events = mutableListOf<String>()
        var clock = 1_000L
        val manager = ModelLifecycleManager(
            loadVadEngine = { events += "loadVad" },
            loadRecognizer = { events += "loadRecognizer" },
            stopAudioCapture = { events += "stopAudio" },
            closeRecognizer = { events += "closeRecognizer" },
            closeVadEngine = { events += "closeVad" },
            releaseVisualCaches = { events += "releaseVisual" },
            clockMs = { clock }
        )

        // 1. Activate voice mode -> lazy load, then switch back to TEXT_ONLY -> ordered release
        assertTrue(manager.ensureVoiceModelsLoaded(VoiceMode.CONTINUOUS_VAD, requireVad = true, requireRecognizer = true))
        assertTrue(manager.isVadLoaded)
        assertTrue(manager.isRecognizerLoaded)
        assertEquals(listOf("loadVad", "loadRecognizer"), events)

        events.clear()
        manager.onVoiceModeChanged(VoiceMode.TEXT_ONLY)
        assertFalse(manager.isVadLoaded)
        assertFalse(manager.isRecognizerLoaded)
        assertEquals(listOf("stopAudio", "closeRecognizer", "closeVad"), events)

        // 2. Re-load and stop service via releaseAll()
        events.clear()
        assertTrue(manager.ensureVoiceModelsLoaded(VoiceMode.PUSH_TO_TALK, requireVad = true, requireRecognizer = true))
        events.clear()
        manager.releaseAll()
        assertFalse(manager.isVadLoaded)
        assertFalse(manager.isRecognizerLoaded)
        assertEquals(listOf("stopAudio", "closeRecognizer", "closeVad", "releaseVisual"), events)

        // 3. Swipe-kill with allowBackgroundAfterSwipeKill = false stops foreground + releases all
        events.clear()
        manager.ensureVoiceModelsLoaded(VoiceMode.CONTINUOUS_VAD, requireVad = true, requireRecognizer = true)
        events.clear()
        var stoppedService = false
        val didStop = manager.onTaskRemoved(allowBackgroundAfterSwipeKill = false) {
            events += "stopForegroundAndSelf"
            stoppedService = true
        }
        assertTrue(didStop)
        assertTrue(stoppedService)
        assertFalse(manager.isVadLoaded)
        assertFalse(manager.isRecognizerLoaded)
        assertEquals(
            listOf("stopAudio", "closeRecognizer", "closeVad", "releaseVisual", "stopForegroundAndSelf"),
            events
        )
    }

    @Test
    fun onTaskRemoved_withAllowBackgroundEnabled_keepsRunningWithoutUnloading() {
        val events = mutableListOf<String>()
        val manager = ModelLifecycleManager(
            loadVadEngine = { events += "loadVad" },
            loadRecognizer = { events += "loadRecognizer" },
            stopAudioCapture = { events += "stopAudio" },
            closeRecognizer = { events += "closeRecognizer" },
            closeVadEngine = { events += "closeVad" },
            releaseVisualCaches = { events += "releaseVisual" }
        )

        manager.ensureVoiceModelsLoaded(VoiceMode.CONTINUOUS_VAD, requireVad = true, requireRecognizer = true)
        events.clear()

        var stoppedService = false
        val didStop = manager.onTaskRemoved(allowBackgroundAfterSwipeKill = true) {
            stoppedService = true
        }
        assertFalse(didStop)
        assertFalse(stoppedService)
        assertTrue(manager.isVadLoaded)
        assertTrue(manager.isRecognizerLoaded)
        assertTrue(events.isEmpty())
    }

    @Test
    fun idleEviction_unloadsOfflineModelsAfter5MinutesAndHotReloadsOnNextVoiceActivity() {
        val events = mutableListOf<String>()
        var clock = 10_000L
        var taskActive = false
        val manager = ModelLifecycleManager(
            loadVadEngine = { events += "loadVad" },
            loadRecognizer = { events += "loadRecognizer" },
            stopAudioCapture = { events += "stopAudio" },
            closeRecognizer = { events += "closeRecognizer" },
            closeVadEngine = { events += "closeVad" },
            isAudioOrTaskActive = { taskActive },
            clockMs = { clock },
            idleTimeoutMs = 5 * 60_000L
        )

        manager.ensureVoiceModelsLoaded(VoiceMode.PUSH_TO_TALK, requireVad = true, requireRecognizer = true)
        events.clear()

        // 4m59s elapsed -> not evicted yet
        clock += 5 * 60_000L - 1L
        assertFalse(manager.checkIdleEviction())
        assertTrue(manager.isVadLoaded)
        assertTrue(manager.isRecognizerLoaded)

        // While a task or audio is active, advancing past 5m refreshes activity and does not evict
        taskActive = true
        clock += 60_000L
        assertFalse(manager.checkIdleEviction())
        assertTrue(manager.isRecognizerLoaded)

        // Become idle and advance full 5 minutes -> evicts heavy offline models
        taskActive = false
        clock += 5 * 60_000L
        assertTrue(manager.checkIdleEviction())
        assertFalse(manager.isRecognizerLoaded)
        assertFalse(manager.isVadLoaded)
        assertEquals(listOf("closeRecognizer", "closeVad"), events)

        // Next voice trigger transparently hot-reloads
        events.clear()
        assertTrue(manager.ensureVoiceModelsLoaded(VoiceMode.PUSH_TO_TALK, requireVad = true, requireRecognizer = true))
        assertTrue(manager.isVadLoaded)
        assertTrue(manager.isRecognizerLoaded)
        assertEquals(listOf("loadVad", "loadRecognizer"), events)
    }

    @Test
    fun gameAccessibilityService_holdsZeroOnnxOrAudioFields() {
        val forbiddenTypeKeywords = listOf(
            "OrtSession",
            "OrtEnvironment",
            "SileroVadEngine",
            "SherpaOnnxRecognizer",
            "AudioRecord",
            "PaddleOcr"
        )
        val fields = GameAccessibilityService::class.java.declaredFields
        for (field in fields) {
            val typeName = field.type.name
            for (keyword in forbiddenTypeKeywords) {
                assertFalse(
                    "GameAccessibilityService must not hold $keyword (found field ${field.name}: $typeName)",
                    typeName.contains(keyword, ignoreCase = true)
                )
            }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun continuousVad_hotReloadsEvictedRecognizerAndReattachesCollectorThenEvictsAgain() = runTest {
        class FakeContinuousRecognizer(val id: Int) : SpeechRecognizer, AutoCloseable {
            private val _events = MutableSharedFlow<AsrEvent>(
                replay = 0,
                extraBufferCapacity = 16,
                onBufferOverflow = BufferOverflow.DROP_OLDEST
            )
            override val events: Flow<AsrEvent> = _events.asSharedFlow()
            var startCalls = 0
            var feedCalls = 0
            var finishCalls = 0
            var closed = false

            override suspend fun startSession() {
                check(!closed) { "Stale closed recognizer #$id was invoked!" }
                startCalls++
            }

            override suspend fun feedAudio(pcm16: ShortArray) {
                check(!closed) { "Stale closed recognizer #$id received audio!" }
                feedCalls++
            }

            override suspend fun finishSession() {
                check(!closed) { "Stale closed recognizer #$id finished!" }
                finishCalls++
                _events.tryEmit(AsrEvent.FinalResult("识别结果#$id"))
            }

            override fun cancel() = Unit

            override fun close() {
                closed = true
            }
        }

        var clock = 1_000L
        var nextId = 0
        val createdRecognizers = mutableListOf<FakeContinuousRecognizer>()
        val collectorJobs = mutableListOf<Job>()
        val receivedEvents = mutableListOf<AsrEvent>()
        var activeRecognizer: FakeContinuousRecognizer? = null
        var activeCollectJob: Job? = null

        lateinit var manager: ModelLifecycleManager
        lateinit var dispatcher: ContinuousVadAsrDispatcher

        manager = ModelLifecycleManager(
            loadVadEngine = {},
            loadRecognizer = {
                val rec = FakeContinuousRecognizer(++nextId)
                createdRecognizers += rec
                activeRecognizer = rec
                val job = launch(start = CoroutineStart.UNDISPATCHED) {
                    rec.events.collect { receivedEvents += it }
                }
                activeCollectJob = job
                collectorJobs += job
            },
            stopAudioCapture = {},
            closeRecognizer = {
                activeCollectJob?.cancel()
                activeCollectJob = null
                activeRecognizer?.close()
                activeRecognizer = null
            },
            closeVadEngine = {},
            isAudioOrTaskActive = { dispatcher.isUtteranceActive },
            isContinuousVadListening = { true },
            clockMs = { clock },
            idleTimeoutMs = 5 * 60_000L
        )
        dispatcher = ContinuousVadAsrDispatcher(
            lifecycleManager = manager,
            activeRecognizerProvider = { activeRecognizer }
        )

        // 1. First utterance in continuous VAD
        dispatcher.handleEvent(VadEvent.SpeechStart)
        dispatcher.handleEvent(VadEvent.SpeechFrame(ShortArray(512) { 10 }, 0.9f))
        dispatcher.handleEvent(VadEvent.SpeechEnd)
        runCurrent()

        assertTrue(manager.isVadLoaded)
        assertTrue(manager.isRecognizerLoaded)
        assertEquals(1, createdRecognizers.size)
        assertEquals(listOf(AsrEvent.FinalResult("识别结果#1")), receivedEvents)

        // 2. Idle for 5 minutes -> evicts recognizer #1 and cancels collector #1 while VAD stays open
        clock += 5 * 60_000L
        assertTrue(manager.checkIdleEviction())
        assertFalse(manager.isRecognizerLoaded)
        assertTrue(manager.isVadLoaded)
        assertTrue(createdRecognizers[0].closed)
        assertTrue(collectorJobs[0].isCancelled)

        // 3. New SpeechStart hot-reloads recognizer #2 and re-attaches collector #2
        dispatcher.handleEvent(VadEvent.SpeechStart)
        dispatcher.handleEvent(VadEvent.SpeechFrame(ShortArray(512) { 20 }, 0.95f))
        dispatcher.handleEvent(VadEvent.SpeechEnd)
        runCurrent()

        assertTrue(manager.isRecognizerLoaded)
        assertEquals(2, createdRecognizers.size)
        assertEquals(1, createdRecognizers[0].startCalls) // old recognizer #1 never touched again
        assertEquals(1, createdRecognizers[1].startCalls)
        assertFalse(createdRecognizers[1].closed)
        assertEquals(
            listOf(AsrEvent.FinalResult("识别结果#1"), AsrEvent.FinalResult("识别结果#2")),
            receivedEvents
        )

        // 4. Idle for another 5 minutes -> cleanly evicts recognizer #2 as well
        clock += 5 * 60_000L
        assertTrue(manager.checkIdleEviction())
        assertFalse(manager.isRecognizerLoaded)
        assertTrue(createdRecognizers[1].closed)
        assertTrue(collectorJobs[1].isCancelled)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun pttForceStop_resetsIsRecognizerLoadedAndAllowsContinuousVadHotReload() = runTest {
        class FakeDualModeRecognizer(val id: Int) : SpeechRecognizer, AutoCloseable {
            private val _events = MutableSharedFlow<AsrEvent>(
                replay = 0,
                extraBufferCapacity = 16,
                onBufferOverflow = BufferOverflow.DROP_OLDEST
            )
            override val events: Flow<AsrEvent> = _events.asSharedFlow()
            var closed = false

            override suspend fun startSession() {
                check(!closed) { "Closed recognizer #$id invoked" }
            }

            override suspend fun feedAudio(pcm16: ShortArray) {
                check(!closed) { "Closed recognizer #$id fed audio" }
            }

            override suspend fun finishSession() {
                check(!closed) { "Closed recognizer #$id finished" }
                _events.tryEmit(AsrEvent.FinalResult("转写#$id"))
            }

            override fun cancel() = Unit

            override fun close() {
                closed = true
            }
        }

        var nextId = 0
        val created = mutableListOf<FakeDualModeRecognizer>()
        val collected = mutableListOf<AsrEvent>()
        var activeRecognizer: FakeDualModeRecognizer? = null
        var collectJob: Job? = null

        lateinit var manager: ModelLifecycleManager
        lateinit var dispatcher: ContinuousVadAsrDispatcher

        fun attachCollector(rec: FakeDualModeRecognizer) {
            collectJob?.cancel()
            collectJob = launch(start = CoroutineStart.UNDISPATCHED) {
                rec.events.collect { collected += it }
            }
        }

        manager = ModelLifecycleManager(
            loadVadEngine = {},
            loadRecognizer = {
                if (activeRecognizer == null) {
                    val rec = FakeDualModeRecognizer(++nextId)
                    created += rec
                    activeRecognizer = rec
                    attachCollector(rec)
                }
            },
            stopAudioCapture = {},
            closeRecognizer = {
                collectJob?.cancel()
                collectJob = null
                activeRecognizer?.close()
                activeRecognizer = null
            },
            closeVadEngine = {},
            isAudioOrTaskActive = { dispatcher.isUtteranceActive },
            isContinuousVadListening = { true }
        )
        dispatcher = ContinuousVadAsrDispatcher(
            lifecycleManager = manager,
            activeRecognizerProvider = { activeRecognizer }
        )

        val pttCoordinator = PushToTalkCoordinator(
            scope = this,
            onPrepareBargeIn = {},
            createRecognizer = {
                FakeDualModeRecognizer(++nextId).also { created += it }
            },
            releaseRecognizer = { rec ->
                if (rec === activeRecognizer) {
                    collectJob?.cancel()
                    collectJob = null
                    activeRecognizer = null
                    manager.markRecognizerUnloaded()
                }
                (rec as? AutoCloseable)?.close()
            },
            onRecognizerReady = { rec ->
                val typed = rec as FakeDualModeRecognizer
                activeRecognizer = typed
                attachCollector(typed)
                manager.markRecognizerLoaded()
            },
            startRawAudioCapture = { _, _ -> },
            stopRawAudioCapture = {},
            onListeningStateChanged = { _, _ -> },
            onError = { t, msg -> throw AssertionError("$msg: ${t.message}", t) }
        )

        // 1. Start PTT -> loads recognizer #1 and marks isRecognizerLoaded == true
        pttCoordinator.onPressStart()
        runCurrent()
        assertTrue(manager.isRecognizerLoaded)
        assertEquals(1, created.size)
        val pttCollectJob = collectJob

        // 2. forceStop() releases recognizer #1 -> must cancel collector and reset isRecognizerLoaded == false
        pttCoordinator.forceStop()
        assertFalse(manager.isRecognizerLoaded)
        assertTrue(created[0].closed)
        assertTrue(pttCollectJob?.isCancelled == true)

        // 3. Switch to CONTINUOUS_VAD and trigger SpeechStart -> must hot-reload recognizer #2 cleanly!
        assertTrue(manager.ensureVoiceModelsLoaded(VoiceMode.CONTINUOUS_VAD, requireVad = true, requireRecognizer = true))
        dispatcher.handleEvent(VadEvent.SpeechStart)
        dispatcher.handleEvent(VadEvent.SpeechFrame(ShortArray(512) { 42 }, 0.92f))
        dispatcher.handleEvent(VadEvent.SpeechEnd)
        runCurrent()

        assertEquals(2, created.size)
        assertTrue(manager.isRecognizerLoaded)
        assertFalse(created[1].closed)
        assertEquals(listOf(AsrEvent.FinalResult("转写#2")), collected)

        val vadCollectJob = collectJob
        manager.releaseVoiceModels()
        assertFalse(manager.isRecognizerLoaded)
        assertTrue(created[1].closed)
        assertTrue(vadCollectJob?.isCancelled == true)
    }
}
