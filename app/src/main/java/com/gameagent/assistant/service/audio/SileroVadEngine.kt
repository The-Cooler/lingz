package com.gameagent.assistant.service.audio

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import com.gameagent.assistant.core.assets.ModelAssetDownloader
import com.gameagent.assistant.core.assets.ModelAssetGroup
import java.io.File
import java.nio.FloatBuffer
import java.nio.LongBuffer

sealed interface VadEvent {
    data object SpeechStart : VadEvent
    data class SpeechFrame(val pcm16: ShortArray, val probability: Float) : VadEvent
    data object SpeechEnd : VadEvent
}

internal interface VadSessionHandle : AutoCloseable {
    fun inferSpeechProbability(floatInput: FloatArray, state: FloatArray): Float
}

internal fun interface VadSessionBackend {
    fun openSession(modelFile: File): VadSessionHandle
}

/**
 * End-side Silero VAD v5 inference powered by ONNX Runtime.
 * Operates on 16kHz mono PCM16 frames (512 samples = 32ms) and delegates
 * threshold/hangover/pre-roll segmentation to [VadUtteranceSegmenter].
 *
 * All ORT session lifecycle operations ([initializeOrThrow], [updateConfig], [resetState],
 * [processFrame], [close]) are serialized on [sessionLock] so [close]/[resetState] wait for any
 * in-flight inference and never cause native [OrtSession] use-after-free.
 */
class SileroVadEngine internal constructor(
    private val assetDownloader: ModelAssetDownloader,
    speechThreshold: Float = 0.5f,
    silenceHangoverFrames: Int = VadUtteranceSegmenter.DEFAULT_SILENCE_HANGOVER_FRAMES,
    preRollFrames: Int = VadUtteranceSegmenter.DEFAULT_PRE_ROLL_FRAMES,
    private val backend: VadSessionBackend = OrtVadSessionBackend()
) : AutoCloseable {

    constructor(
        assetDownloader: ModelAssetDownloader,
        speechThreshold: Float = 0.5f,
        silenceHangoverFrames: Int = VadUtteranceSegmenter.DEFAULT_SILENCE_HANGOVER_FRAMES,
        preRollFrames: Int = VadUtteranceSegmenter.DEFAULT_PRE_ROLL_FRAMES
    ) : this(
        assetDownloader = assetDownloader,
        speechThreshold = speechThreshold,
        silenceHangoverFrames = silenceHangoverFrames,
        preRollFrames = preRollFrames,
        backend = OrtVadSessionBackend()
    )

    private val sessionLock = Any()

    @Volatile
    private var closed = false
    private var sessionHandle: VadSessionHandle? = null
    private var state = FloatArray(2 * 1 * 128)
    private var context = FloatArray(CONTEXT_SAMPLES)
    private val segmenter = VadUtteranceSegmenter(
        speechThreshold = speechThreshold,
        silenceHangoverFrames = silenceHangoverFrames,
        preRollFrames = preRollFrames
    )

    val currentSpeechThreshold: Float
        get() = synchronized(sessionLock) { segmenter.speechThreshold }

    val currentSilenceHangoverFrames: Int
        get() = synchronized(sessionLock) { segmenter.silenceHangoverFrames }

    val isLoaded: Boolean
        get() = synchronized(sessionLock) { sessionHandle != null && !closed }

    fun updateConfig(speechThreshold: Float, silenceHangoverFrames: Int) {
        synchronized(sessionLock) {
            segmenter.updateConfig(speechThreshold, silenceHangoverFrames)
        }
    }

    fun initializeOrThrow() {
        synchronized(sessionLock) {
            if (sessionHandle != null && !closed) return
            val dir = assetDownloader.requireReady(ModelAssetGroup.SILERO_VAD)
            val modelFile = File(dir, "silero_vad.onnx")
            sessionHandle = backend.openSession(modelFile)
            closed = false
            resetStateLocked()
        }
    }

    fun resetState() {
        synchronized(sessionLock) {
            resetStateLocked()
        }
    }

    private fun resetStateLocked() {
        state = FloatArray(2 * 1 * 128)
        context = FloatArray(CONTEXT_SAMPLES)
        segmenter.reset()
    }

    fun processFrame(pcm16: ShortArray): List<VadEvent> {
        require(pcm16.size == FRAME_SAMPLES) {
            "Silero VAD 需要 $FRAME_SAMPLES 个采样点 (16kHz 32ms)，当前: ${pcm16.size}"
        }

        synchronized(sessionLock) {
            if (closed) {
                throw IllegalStateException("SileroVadEngine 已关闭，无法继续处理音频帧。")
            }
            val activeHandle = sessionHandle
                ?: throw IllegalStateException("SileroVadEngine 未初始化，请先调用 initializeOrThrow()。")

            val totalSamples = CONTEXT_SAMPLES + FRAME_SAMPLES
            val floatInput = FloatArray(totalSamples)
            System.arraycopy(context, 0, floatInput, 0, CONTEXT_SAMPLES)
            for (i in 0 until FRAME_SAMPLES) {
                floatInput[CONTEXT_SAMPLES + i] = pcm16[i] / 32768.0f
            }
            System.arraycopy(floatInput, totalSamples - CONTEXT_SAMPLES, context, 0, CONTEXT_SAMPLES)

            val prob = activeHandle.inferSpeechProbability(floatInput, state)
            return segmenter.onProbability(pcm16, prob)
        }
    }

    override fun close() {
        synchronized(sessionLock) {
            closed = true
            sessionHandle?.close()
            sessionHandle = null
            resetStateLocked()
        }
    }

    private class OrtVadSessionBackend : VadSessionBackend {
        override fun openSession(modelFile: File): VadSessionHandle {
            val env = OrtEnvironment.getEnvironment()
            val session = OrtSession.SessionOptions().use { opts ->
                env.createSession(modelFile.absolutePath, opts)
            }
            return OrtVadSessionHandle(env, session)
        }
    }

    private class OrtVadSessionHandle(
        private val env: OrtEnvironment,
        private val session: OrtSession
    ) : VadSessionHandle {

        override fun inferSpeechProbability(floatInput: FloatArray, state: FloatArray): Float {
            val inputTensor = OnnxTensor.createTensor(
                env,
                FloatBuffer.wrap(floatInput),
                longArrayOf(1L, floatInput.size.toLong())
            )
            val stateTensor = OnnxTensor.createTensor(
                env,
                FloatBuffer.wrap(state),
                longArrayOf(2L, 1L, 128L)
            )
            val srInfo = session.inputInfo["sr"]?.info as? TensorInfo
            val srShape = if (srInfo != null && srInfo.shape.isEmpty()) longArrayOf() else longArrayOf(1L)
            val srTensor = OnnxTensor.createTensor(
                env,
                LongBuffer.wrap(longArrayOf(SAMPLE_RATE.toLong())),
                srShape
            )

            return try {
                val inputs = mapOf(
                    "input" to inputTensor,
                    "state" to stateTensor,
                    "sr" to srTensor
                )
                session.run(inputs).use { results ->
                    @Suppress("UNCHECKED_CAST")
                    val outputArr = results[0].value as Array<FloatArray>
                    val prob = outputArr[0][0]
                    @Suppress("UNCHECKED_CAST")
                    val newState = results[1].value as Array<Array<FloatArray>>
                    var idx = 0
                    for (i in 0 until 2) {
                        for (k in 0 until 128) {
                            state[idx++] = newState[i][0][k]
                        }
                    }
                    prob
                }
            } finally {
                inputTensor.close()
                stateTensor.close()
                srTensor.close()
            }
        }

        override fun close() {
            session.close()
        }
    }

    companion object {
        const val SAMPLE_RATE = 16000
        const val FRAME_SAMPLES = 512
        const val CONTEXT_SAMPLES = 64
    }
}
