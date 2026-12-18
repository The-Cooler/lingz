package com.gameagent.assistant.service.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Full-duplex audio capture pipeline with hardware AcousticEchoCanceler (AEC)
 * and NoiseSuppressor (NS). Never requests exclusive AudioFocus so game BGM
 * continues playing uninterrupted.
 */
class AudioCapturePipeline(
    private val vadEngine: SileroVadEngine,
    private val scope: CoroutineScope
) {
    private var audioRecord: AudioRecord? = null
    private var aec: AcousticEchoCanceler? = null
    private var ns: NoiseSuppressor? = null
    private var captureJob: Job? = null

    val isRunning: Boolean
        get() = captureJob?.isActive == true

    @SuppressLint("MissingPermission")
    fun startRawPtt(
        enableAec: Boolean = true,
        onAudioFrame: (ShortArray) -> Unit,
        onFatalError: (Throwable) -> Unit
    ) {
        if (isRunning) stop()
        val record = createConfiguredAudioRecord(enableAec)
        audioRecord = record
        record.startRecording()
        if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            stop()
            throw IllegalStateException("AudioRecord 无法进入按住说话录音状态，可能被系统后台策略拦截。")
        }

        captureJob = scope.launch(Dispatchers.IO) {
            val frame = ShortArray(SileroVadEngine.FRAME_SAMPLES)
            try {
                while (isActive) {
                    val readCount = record.read(frame, 0, frame.size, AudioRecord.READ_BLOCKING)
                    if (readCount < 0) {
                        throw IllegalStateException("AudioRecord 读取失败 (code=$readCount)")
                    }
                    if (readCount == frame.size) {
                        onAudioFrame(frame.copyOf())
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                if (isActive) {
                    onFatalError(t)
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun start(
        enableAec: Boolean = true,
        speechThreshold: Float? = null,
        silenceHangoverFrames: Int? = null,
        onVadEvent: (VadEvent) -> Unit,
        onFatalError: (Throwable) -> Unit
    ) {
        if (isRunning) return

        if (speechThreshold != null && silenceHangoverFrames != null) {
            vadEngine.updateConfig(speechThreshold, silenceHangoverFrames)
        }
        vadEngine.initializeOrThrow()

        val record = createConfiguredAudioRecord(enableAec)
        audioRecord = record
        record.startRecording()
        if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            stop()
            throw IllegalStateException("AudioRecord 无法进入录音状态，可能被系统后台策略拦截。")
        }

        captureJob = scope.launch(Dispatchers.IO) {
            val frame = ShortArray(SileroVadEngine.FRAME_SAMPLES)
            try {
                while (isActive) {
                    val readCount = record.read(frame, 0, frame.size, AudioRecord.READ_BLOCKING)
                    if (readCount < 0) {
                        throw IllegalStateException("AudioRecord 读取失败 (code=$readCount)")
                    }
                    if (readCount == frame.size) {
                        val events = vadEngine.processFrame(frame.copyOf())
                        for (ev in events) {
                            onVadEvent(ev)
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                if (isActive) {
                    onFatalError(t)
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun createConfiguredAudioRecord(enableAec: Boolean): AudioRecord {
        val minBuf = AudioRecord.getMinBufferSize(
            SileroVadEngine.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf == AudioRecord.ERROR || minBuf == AudioRecord.ERROR_BAD_VALUE) {
            throw IllegalStateException("设备不支持 16kHz 单声道 PCM16 录音 (AudioRecord minBuffer=$minBuf)。")
        }

        val audioSource = if (enableAec) {
            MediaRecorder.AudioSource.VOICE_COMMUNICATION
        } else {
            MediaRecorder.AudioSource.MIC
        }
        val bufferSize = maxOf(minBuf * 2, SileroVadEngine.FRAME_SAMPLES * 4)
        val record = AudioRecord(
            audioSource,
            SileroVadEngine.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            bufferSize
        )
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            throw IllegalStateException("AudioRecord 初始化失败，请检查录音权限 (RECORD_AUDIO) 或麦克风占用状态。")
        }

        if (enableAec) {
            val sessionId = record.audioSessionId
            if (AcousticEchoCanceler.isAvailable()) {
                aec = AcousticEchoCanceler.create(sessionId)?.apply { enabled = true }
            }
            if (NoiseSuppressor.isAvailable()) {
                ns = NoiseSuppressor.create(sessionId)?.apply { enabled = true }
            }
        }
        return record
    }

    fun stop() {
        captureJob?.cancel()
        captureJob = null
        releaseSafely { audioRecord?.stop() }
        releaseSafely { audioRecord?.release() }
        audioRecord = null
        releaseSafely { aec?.release() }
        aec = null
        releaseSafely { ns?.release() }
        ns = null
        vadEngine.resetState()
    }

    private inline fun releaseSafely(action: () -> Unit) {
        try {
            action()
        } catch (_: IllegalStateException) {
            // AudioRecord/AudioEffect may already be stopped or uninitialized during teardown.
        }
    }
}
