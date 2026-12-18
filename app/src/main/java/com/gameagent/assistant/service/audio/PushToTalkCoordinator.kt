package com.gameagent.assistant.service.audio

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Race-free Push-to-Talk (PTT) session state machine.
 * Prevents stuck-open microphone recording when the user releases the PTT button
 * before an asynchronous [SpeechRecognizer.startSession] finishes.
 */
class PushToTalkCoordinator(
    private val scope: CoroutineScope,
    private val onPrepareBargeIn: () -> Unit,
    private val createRecognizer: () -> SpeechRecognizer,
    private val releaseRecognizer: (SpeechRecognizer?) -> Unit,
    private val onRecognizerReady: (SpeechRecognizer) -> Unit,
    private val startRawAudioCapture: (
        onFrame: (ShortArray) -> Unit,
        onFatalError: (Throwable) -> Unit
    ) -> Unit,
    private val stopRawAudioCapture: () -> Unit,
    private val onListeningStateChanged: (isListening: Boolean, statusText: String) -> Unit,
    private val onError: (Throwable, String) -> Unit
) {
    private val lock = Any()
    private val pttPressed = AtomicBoolean(false)
    private val captureStarted = AtomicBoolean(false)

    @Volatile
    private var pttJob: Job? = null

    @Volatile
    private var activeRecognizer: SpeechRecognizer? = null

    @Volatile
    private var frameChannel: Channel<ShortArray>? = null

    @Volatile
    private var dispatchJob: Job? = null

    val isPressed: Boolean
        get() = pttPressed.get()

    val isCaptureActive: Boolean
        get() = captureStarted.get()

    fun onPressStart() {
        val oldJob: Job?
        val oldDispatch: Job?
        val oldChannel: Channel<ShortArray>?
        val oldRecognizer: SpeechRecognizer?
        synchronized(lock) {
            pttPressed.set(true)
            captureStarted.set(false)
            oldJob = pttJob
            pttJob = null
            oldDispatch = dispatchJob
            dispatchJob = null
            oldChannel = frameChannel
            frameChannel = null
            oldRecognizer = activeRecognizer
            activeRecognizer = null
        }

        oldJob?.cancel()
        oldChannel?.close()
        oldDispatch?.cancel()
        stopRawAudioCapture()
        releaseRecognizer(oldRecognizer)
        onPrepareBargeIn()

        val launched = scope.launch {
            var localRecognizer: SpeechRecognizer? = null
            var localChannel: Channel<ShortArray>? = null
            var localDispatch: Job? = null
            try {
                val created = createRecognizer()
                localRecognizer = created
                synchronized(lock) {
                    if (!pttPressed.get()) {
                        releaseRecognizer(created)
                        localRecognizer = null
                        return@launch
                    }
                    activeRecognizer = created
                }
                onRecognizerReady(created)

                created.startSession()

                // Critical race guard: user may have released during async startSession().
                if (!pttPressed.get() || !isActive) {
                    val toRelease = synchronized(lock) {
                        val r = activeRecognizer
                        activeRecognizer = null
                        r
                    } ?: created
                    releaseRecognizer(toRelease)
                    onListeningStateChanged(false, "按住说话已取消")
                    return@launch
                }

                val ch = Channel<ShortArray>(Channel.UNLIMITED)
                localChannel = ch
                val dJob = scope.launch {
                    try {
                        for (pcm in ch) {
                            created.feedAudio(pcm)
                        }
                        created.finishSession()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (err: Throwable) {
                        onError(err, "按住说话识别失败")
                    }
                }
                localDispatch = dJob

                synchronized(lock) {
                    if (!pttPressed.get() || !isActive) {
                        ch.close()
                        dJob.cancel()
                        val toRelease = activeRecognizer
                        activeRecognizer = null
                        releaseRecognizer(toRelease ?: created)
                        onListeningStateChanged(false, "按住说话已取消")
                        return@launch
                    }
                    frameChannel = ch
                    dispatchJob = dJob
                }

                startRawAudioCapture(
                    { pcm -> ch.trySend(pcm) },
                    { err ->
                        synchronized(lock) {
                            captureStarted.set(false)
                            if (frameChannel === ch) frameChannel = null
                        }
                        stopRawAudioCapture()
                        ch.close()
                        onListeningStateChanged(false, "按住说话录音失败")
                        onError(err, "按住说话录音失败")
                    }
                )

                // Guard against release occurring concurrently with startRawAudioCapture().
                if (!pttPressed.get() || !isActive) {
                    stopRawAudioCapture()
                    ch.close()
                    dJob.cancel()
                    synchronized(lock) {
                        if (frameChannel === ch) frameChannel = null
                        if (dispatchJob === dJob) dispatchJob = null
                        if (activeRecognizer === created) activeRecognizer = null
                    }
                    releaseRecognizer(created)
                    onListeningStateChanged(false, "按住说话已取消")
                    return@launch
                }

                captureStarted.set(true)
                onListeningStateChanged(true, "按住说话中...")
            } catch (e: CancellationException) {
                stopRawAudioCapture()
                localChannel?.close()
                localDispatch?.cancel()
                val toRelease = synchronized(lock) {
                    captureStarted.set(false)
                    if (frameChannel === localChannel) frameChannel = null
                    if (dispatchJob === localDispatch) dispatchJob = null
                    val r = if (activeRecognizer === localRecognizer) {
                        activeRecognizer = null
                        localRecognizer
                    } else null
                    r
                }
                releaseRecognizer(toRelease ?: localRecognizer)
                throw e
            } catch (err: Throwable) {
                stopRawAudioCapture()
                localChannel?.close()
                localDispatch?.cancel()
                val toRelease = synchronized(lock) {
                    captureStarted.set(false)
                    if (frameChannel === localChannel) frameChannel = null
                    if (dispatchJob === localDispatch) dispatchJob = null
                    if (activeRecognizer === localRecognizer) {
                        activeRecognizer = null
                    }
                    localRecognizer
                }
                releaseRecognizer(toRelease)
                onListeningStateChanged(false, "无法启动按住说话")
                onError(err, "无法启动按住说话")
            }
        }
        synchronized(lock) {
            if (pttPressed.get()) {
                pttJob = launched
            } else {
                // Released synchronously right before assignment
                launched.cancel()
            }
        }
    }

    fun onPressRelease() {
        val wasCaptureStarted: Boolean
        val jobToCancel: Job?
        val channelToClose: Channel<ShortArray>?
        val dispatchToCancel: Job?
        val recToRelease: SpeechRecognizer?

        synchronized(lock) {
            pttPressed.set(false)
            wasCaptureStarted = captureStarted.getAndSet(false)
            if (!wasCaptureStarted) {
                jobToCancel = pttJob
                pttJob = null
                channelToClose = frameChannel
                frameChannel = null
                dispatchToCancel = dispatchJob
                dispatchJob = null
                recToRelease = activeRecognizer
                activeRecognizer = null
            } else {
                jobToCancel = null
                channelToClose = frameChannel
                frameChannel = null
                dispatchToCancel = null
                recToRelease = null
            }
        }

        if (!wasCaptureStarted) {
            jobToCancel?.cancel()
            channelToClose?.close()
            dispatchToCancel?.cancel()
            stopRawAudioCapture()
            releaseRecognizer(recToRelease)
            onListeningStateChanged(false, "按住说话已取消")
            return
        }

        stopRawAudioCapture()
        onListeningStateChanged(false, "松手识别中...")
        channelToClose?.close()
    }

    fun forceStop() {
        val jobToCancel: Job?
        val channelToClose: Channel<ShortArray>?
        val dispatchToCancel: Job?
        val recToRelease: SpeechRecognizer?

        synchronized(lock) {
            pttPressed.set(false)
            captureStarted.set(false)
            jobToCancel = pttJob
            pttJob = null
            channelToClose = frameChannel
            frameChannel = null
            dispatchToCancel = dispatchJob
            dispatchJob = null
            recToRelease = activeRecognizer
            activeRecognizer = null
        }

        jobToCancel?.cancel()
        channelToClose?.close()
        dispatchToCancel?.cancel()
        stopRawAudioCapture()
        releaseRecognizer(recToRelease)
    }
}
