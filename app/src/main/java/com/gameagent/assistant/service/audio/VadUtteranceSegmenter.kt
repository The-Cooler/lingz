package com.gameagent.assistant.service.audio

import com.gameagent.assistant.core.config.AppConfig

/**
 * Pure-Kotlin Silero VAD utterance state machine with:
 * - Configurable speech threshold and silence hangover frame count
 * - Ring-buffered pre-roll frames so initial syllables are not clipped
 * - Immediate SpeechStart (for millisecond-level Barge-in) and SpeechEnd segmentation
 */
class VadUtteranceSegmenter(
    speechThreshold: Float = AppConfig.DEFAULT_VAD_SPEECH_THRESHOLD,
    silenceHangoverFrames: Int = DEFAULT_SILENCE_HANGOVER_FRAMES,
    private val preRollFrames: Int = DEFAULT_PRE_ROLL_FRAMES
) {
    @Volatile
    var speechThreshold: Float = validateThreshold(speechThreshold)
        private set

    @Volatile
    var silenceHangoverFrames: Int = validateHangover(silenceHangoverFrames)
        private set

    private data class BufferedFrame(
        val pcm16: ShortArray,
        val probability: Float
    )

    private val preRollBuffer = ArrayDeque<BufferedFrame>()
    private var isSpeaking = false
    private var silenceCounter = 0

    init {
        require(preRollFrames >= 0) { "preRollFrames 不能为负数: $preRollFrames" }
    }

    @Synchronized
    fun updateConfig(speechThreshold: Float, silenceHangoverFrames: Int) {
        this.speechThreshold = validateThreshold(speechThreshold)
        this.silenceHangoverFrames = validateHangover(silenceHangoverFrames)
    }

    @Synchronized
    fun reset() {
        isSpeaking = false
        silenceCounter = 0
        preRollBuffer.clear()
    }

    @Synchronized
    fun onProbability(pcm16: ShortArray, probability: Float): List<VadEvent> {
        val events = mutableListOf<VadEvent>()
        val threshold = speechThreshold
        val hangover = silenceHangoverFrames

        if (probability >= threshold) {
            silenceCounter = 0
            if (!isSpeaking) {
                isSpeaking = true
                events += VadEvent.SpeechStart
                while (preRollBuffer.isNotEmpty()) {
                    val pre = preRollBuffer.removeFirst()
                    events += VadEvent.SpeechFrame(pre.pcm16, pre.probability)
                }
            }
            events += VadEvent.SpeechFrame(pcm16, probability)
        } else if (isSpeaking) {
            silenceCounter++
            events += VadEvent.SpeechFrame(pcm16, probability)
            if (silenceCounter >= hangover) {
                isSpeaking = false
                silenceCounter = 0
                events += VadEvent.SpeechEnd
            }
        } else if (preRollFrames > 0) {
            preRollBuffer.addLast(BufferedFrame(pcm16.copyOf(), probability))
            while (preRollBuffer.size > preRollFrames) {
                preRollBuffer.removeFirst()
            }
        }
        return events
    }

    private fun validateThreshold(value: Float): Float {
        require(!value.isNaN() && value in 0.01f..0.99f) {
            "Silero VAD 阈值必须在 [0.01, 0.99] 范围内，当前: $value"
        }
        return value
    }

    private fun validateHangover(frames: Int): Int {
        require(frames >= 1) {
            "Silero VAD 静音断句帧数必须 >= 1，当前: $frames"
        }
        return frames
    }

    companion object {
        const val DEFAULT_SILENCE_HANGOVER_FRAMES = 15
        const val DEFAULT_PRE_ROLL_FRAMES = 6
    }
}
