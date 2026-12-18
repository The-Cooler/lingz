package com.gameagent.assistant.service.capture

import com.gameagent.assistant.core.config.KillSwitchTriggerMode

/**
 * Highest-priority global emergency stop coordinator.
 * Synchronously clears pending gestures, cancels in-flight OkHttp calls,
 * halts Fast Path and Slow Path execution, and reports the stop to the UI/overlay.
 */
class GlobalKillSwitchController(
    private val cancelPendingGestures: () -> Unit,
    private val cancelInFlightNetwork: () -> Unit,
    private val stopFastPath: () -> Unit,
    private val stopSlowPath: (String) -> Unit,
    private val onKillSwitchActivated: (KillSwitchTriggerMode, String) -> Unit
) {
    fun trigger(mode: KillSwitchTriggerMode) {
        val reason = when (mode) {
            KillSwitchTriggerMode.VOLUME_DOWN_LONG_PRESS ->
                "物理音量下键长按急停已触发：已清空手势队列、取消在途请求并中止执行"
            KillSwitchTriggerMode.VOLUME_DOWN_DOUBLE_PRESS ->
                "物理音量下键双击急停已触发：已清空手势队列、取消在途请求并中止执行"
        }
        cancelPendingGestures()
        cancelInFlightNetwork()
        stopFastPath()
        stopSlowPath(reason)
        onKillSwitchActivated(mode, reason)
    }
}
