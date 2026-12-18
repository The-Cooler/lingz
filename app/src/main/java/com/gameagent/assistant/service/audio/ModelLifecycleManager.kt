package com.gameagent.assistant.service.audio

import com.gameagent.assistant.core.config.VoiceMode

/**
 * 5-layer local ONNX model lifecycle & zero-background-footprint coordinator bound to
 * AgentForegroundService (never held in GameAccessibilityService or global static singletons):
 * 1. On-demand lazy loading: zero VAD/ASR loading or AudioRecord capture in TEXT_ONLY or UI browse.
 * 2. Ordered immediate release on stop / overlay exit / switch back to TEXT_ONLY:
 *    stopAudioCapture() -> closeRecognizer() -> closeVadEngine() -> releaseVisualCaches().
 * 3. onTaskRemoved() swipe-kill policy: stops foreground service and releases all models unless
 *    allowBackgroundAfterSwipeKill is explicitly enabled.
 * 4. Paired with Service.START_NOT_STICKY in AgentForegroundService.
 * 5. 5-minute idle auto-eviction of heavy offline voice models with transparent hot-reload on next speech.
 */
class ModelLifecycleManager(
    private val loadVadEngine: () -> Unit,
    private val loadRecognizer: () -> Unit,
    private val stopAudioCapture: () -> Unit,
    private val closeRecognizer: () -> Unit,
    private val closeVadEngine: () -> Unit,
    private val releaseVisualCaches: () -> Unit = {},
    private val isAudioOrTaskActive: () -> Boolean = { false },
    private val isContinuousVadListening: () -> Boolean = { false },
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    val idleTimeoutMs: Long = DEFAULT_IDLE_TIMEOUT_MS
) {
    private val lock = Any()

    @Volatile
    var isVadLoaded: Boolean = false
        private set

    @Volatile
    var isRecognizerLoaded: Boolean = false
        private set

    @Volatile
    var lastActivityMs: Long? = null
        private set

    fun markActivity() {
        synchronized(lock) {
            lastActivityMs = clockMs()
        }
    }

    fun markRecognizerLoaded() {
        synchronized(lock) {
            isRecognizerLoaded = true
            lastActivityMs = clockMs()
        }
    }

    fun markRecognizerUnloaded() {
        synchronized(lock) {
            isRecognizerLoaded = false
        }
    }

    /**
     * Layer 1: Lazy-load only when voice mode != TEXT_ONLY.
     * Switching to or calling with TEXT_ONLY immediately releases loaded voice models and returns false.
     */
    fun ensureVoiceModelsLoaded(
        voiceMode: VoiceMode,
        requireVad: Boolean,
        requireRecognizer: Boolean
    ): Boolean {
        if (voiceMode == VoiceMode.TEXT_ONLY) {
            releaseVoiceModels()
            return false
        }
        synchronized(lock) {
            if (requireVad && !isVadLoaded) {
                loadVadEngine()
                isVadLoaded = true
            }
            if (requireRecognizer && !isRecognizerLoaded) {
                loadRecognizer()
                isRecognizerLoaded = true
            }
            lastActivityMs = clockMs()
            return true
        }
    }

    fun onVoiceModeChanged(newMode: VoiceMode) {
        if (newMode == VoiceMode.TEXT_ONLY) {
            releaseVoiceModels()
        } else {
            markActivity()
        }
    }

    /**
     * Layer 2: Ordered release of audio capture, ASR recognizer, and VAD engine.
     */
    fun releaseVoiceModels() {
        synchronized(lock) {
            stopAudioCapture()
            closeRecognizer()
            isRecognizerLoaded = false
            closeVadEngine()
            isVadLoaded = false
            lastActivityMs = null
        }
    }

    /**
     * Layer 2 (full teardown): ordered voice release followed by visual cache cleanup.
     */
    fun releaseAll() {
        synchronized(lock) {
            stopAudioCapture()
            closeRecognizer()
            isRecognizerLoaded = false
            closeVadEngine()
            isVadLoaded = false
            releaseVisualCaches()
            lastActivityMs = null
        }
    }

    /**
     * Layer 3: Swipe-kill from recents policy.
     */
    fun shouldStopOnTaskRemoved(allowBackgroundAfterSwipeKill: Boolean): Boolean =
        !allowBackgroundAfterSwipeKill

    fun onTaskRemoved(
        allowBackgroundAfterSwipeKill: Boolean,
        stopForegroundAndSelf: () -> Unit
    ): Boolean {
        if (!shouldStopOnTaskRemoved(allowBackgroundAfterSwipeKill)) {
            return false
        }
        releaseAll()
        stopForegroundAndSelf()
        return true
    }

    /**
     * Layer 5: Evict idle voice models after [idleTimeoutMs] of inactivity when no speech/task is running.
     * Returns true if at least one loaded model was evicted.
     */
    fun checkIdleEviction(): Boolean {
        synchronized(lock) {
            if (!isVadLoaded && !isRecognizerLoaded) {
                return false
            }
            if (isAudioOrTaskActive()) {
                lastActivityMs = clockMs()
                return false
            }
            val last = lastActivityMs ?: return false
            if (clockMs() - last < idleTimeoutMs) {
                return false
            }

            var evicted = false
            if (isRecognizerLoaded) {
                closeRecognizer()
                isRecognizerLoaded = false
                evicted = true
            }
            if (isVadLoaded && !isContinuousVadListening()) {
                closeVadEngine()
                isVadLoaded = false
                evicted = true
            }
            if (!isVadLoaded && !isRecognizerLoaded) {
                lastActivityMs = null
            } else {
                lastActivityMs = clockMs()
            }
            return evicted
        }
    }

    companion object {
        const val DEFAULT_IDLE_TIMEOUT_MS = 5 * 60_000L
    }
}

/**
 * Bridges continuous VAD events to the currently managed [SpeechRecognizer] via [ModelLifecycleManager].
 * Never captures a stale local recognizer reference across 5-minute idle eviction:
 * on every [VadEvent.SpeechStart], it calls [ModelLifecycleManager.ensureVoiceModelsLoaded] so an
 * evicted recognizer and its event collector are transparently recreated and re-attached.
 */
class ContinuousVadAsrDispatcher(
    private val lifecycleManager: ModelLifecycleManager,
    private val activeRecognizerProvider: () -> SpeechRecognizer?
) {
    @Volatile
    private var currentUtteranceRecognizer: SpeechRecognizer? = null

    val isUtteranceActive: Boolean
        get() = currentUtteranceRecognizer != null

    suspend fun handleEvent(vadEv: VadEvent) {
        when (vadEv) {
            is VadEvent.SpeechStart -> {
                lifecycleManager.markActivity()
                lifecycleManager.ensureVoiceModelsLoaded(
                    voiceMode = VoiceMode.CONTINUOUS_VAD,
                    requireVad = true,
                    requireRecognizer = true
                )
                val recognizer = activeRecognizerProvider()
                    ?: throw IllegalStateException("语音识别器热拉起失败，请检查语音配置。")
                currentUtteranceRecognizer = recognizer
                recognizer.startSession()
            }
            is VadEvent.SpeechFrame -> {
                lifecycleManager.markActivity()
                val recognizer = currentUtteranceRecognizer ?: activeRecognizerProvider() ?: return
                recognizer.feedAudio(vadEv.pcm16)
            }
            is VadEvent.SpeechEnd -> {
                lifecycleManager.markActivity()
                val recognizer = currentUtteranceRecognizer ?: activeRecognizerProvider()
                currentUtteranceRecognizer = null
                recognizer?.finishSession()
            }
        }
    }

    fun resetUtterance() {
        currentUtteranceRecognizer = null
    }
}
