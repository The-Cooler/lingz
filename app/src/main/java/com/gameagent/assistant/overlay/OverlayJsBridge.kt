package com.gameagent.assistant.overlay

import android.webkit.JavascriptInterface

class OverlayJsBridge(
    private val onToggleAnnotation: () -> Unit,
    private val onToggleCollapse: () -> Unit,
    private val onOpenTextCommand: () -> Unit = {},
    private val onToggleVoice: () -> Unit,
    private val onStartPushToTalk: () -> Unit,
    private val onStopPushToTalk: () -> Unit,
    private val onToggleRecording: () -> Unit,
    private val onSubmitCommand: (String) -> Unit,
    private val onSetInputFocusable: (Boolean) -> Unit,
    private val onStartPipeline: (String) -> Unit = {},
    private val onStopPipeline: () -> Unit = {},
    private val onConfirmPatch: () -> Unit,
    private val onDiscardPatch: () -> Unit = {},
    private val onRollbackPatch: () -> Unit,
    private val onRollbackSnapshot: (String) -> Unit = {},
    private val onResumeTakeOver: () -> Unit = {},
    private val onClearAnnotationHighlight: () -> Unit = {},
    private val onClearConversation: () -> Unit = {},
    private val onEmergencyStop: () -> Unit,
    private val onStopService: () -> Unit
) {
    @JavascriptInterface
    fun toggleAnnotation() = onToggleAnnotation()

    @JavascriptInterface
    fun toggleCollapse() = onToggleCollapse()

    @JavascriptInterface
    fun openTextCommand() = onOpenTextCommand()

    @JavascriptInterface
    fun toggleVoice() = onToggleVoice()

    @JavascriptInterface
    fun startPushToTalk() = onStartPushToTalk()

    @JavascriptInterface
    fun stopPushToTalk() = onStopPushToTalk()

    @JavascriptInterface
    fun toggleRecording() = onToggleRecording()

    @JavascriptInterface
    fun submitCommand(text: String) = onSubmitCommand(text)

    @JavascriptInterface
    fun setInputFocusable(focusable: Boolean) = onSetInputFocusable(focusable)

    @JavascriptInterface
    fun startPipeline(pipelineId: String) = onStartPipeline(pipelineId)

    @JavascriptInterface
    fun stopPipeline() = onStopPipeline()

    @JavascriptInterface
    fun confirmHotPatch() = onConfirmPatch()

    @JavascriptInterface
    fun discardHotPatch() = onDiscardPatch()

    @JavascriptInterface
    fun rollbackHotPatch() = onRollbackPatch()

    @JavascriptInterface
    fun rollbackSnapshot(snapshotId: String) = onRollbackSnapshot(snapshotId)

    @JavascriptInterface
    fun resumeAfterTakeOver() = onResumeTakeOver()

    @JavascriptInterface
    fun clearAnnotationHighlight() = onClearAnnotationHighlight()

    @JavascriptInterface
    fun clearConversation() = onClearConversation()

    @JavascriptInterface
    fun emergencyStop() = onEmergencyStop()

    @JavascriptInterface
    fun stopService() = onStopService()
}
