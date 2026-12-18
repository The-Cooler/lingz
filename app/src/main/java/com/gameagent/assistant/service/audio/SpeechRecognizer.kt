package com.gameagent.assistant.service.audio

import kotlinx.coroutines.flow.Flow

sealed interface AsrEvent {
    data class PartialResult(val text: String) : AsrEvent
    data class FinalResult(val text: String) : AsrEvent
    data class Error(val message: String, val cause: Throwable? = null) : AsrEvent
}

interface SpeechRecognizer {
    val events: Flow<AsrEvent>
    suspend fun startSession()
    suspend fun feedAudio(pcm16: ShortArray)
    suspend fun finishSession()
    fun cancel()
}
