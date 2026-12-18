package com.gameagent.assistant.service.accessibility

import com.gameagent.assistant.core.config.KillSwitchTriggerMode

enum class HardwareKeyAction {
    DOWN,
    UP
}

/**
 * Pure-Kotlin hardware Volume-Down key Kill Switch detector.
 * Supports injectable [clock] and runtime switching between:
 * - [KillSwitchTriggerMode.VOLUME_DOWN_LONG_PRESS] (default >= 600ms)
 * - [KillSwitchTriggerMode.VOLUME_DOWN_DOUBLE_PRESS] (default <= 400ms between two DOWN presses)
 */
class VolumeKeyKillSwitchDetector(
    initialMode: KillSwitchTriggerMode = KillSwitchTriggerMode.VOLUME_DOWN_LONG_PRESS,
    val longPressThresholdMs: Long = DEFAULT_LONG_PRESS_THRESHOLD_MS,
    val doublePressWindowMs: Long = DEFAULT_DOUBLE_PRESS_WINDOW_MS,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
    private val onKillSwitchTriggered: (KillSwitchTriggerMode) -> Unit
) {
    init {
        require(longPressThresholdMs > 0L) { "longPressThresholdMs must be positive" }
        require(doublePressWindowMs > 0L) { "doublePressWindowMs must be positive" }
    }

    @Volatile
    var triggerMode: KillSwitchTriggerMode = initialMode
        private set

    private var activeDownAtMs: Long? = null
    private var longPressFiredForCurrentHold: Boolean = false
    private var lastDoublePressDownAtMs: Long? = null

    @Synchronized
    fun setTriggerMode(newMode: KillSwitchTriggerMode) {
        if (triggerMode != newMode) {
            triggerMode = newMode
            resetState()
        }
    }

    @Synchronized
    fun resetState() {
        activeDownAtMs = null
        longPressFiredForCurrentHold = false
        lastDoublePressDownAtMs = null
    }

    /**
     * Processes a hardware key event. Returns true if the event triggered (or is part of an
     * already-triggered) Kill Switch and should be consumed by AccessibilityService.
     */
    @Synchronized
    fun onKeyEvent(
        keyCode: Int,
        action: HardwareKeyAction,
        repeatCount: Int = 0,
        eventTimeMs: Long = clock()
    ): Boolean {
        if (keyCode != KEYCODE_VOLUME_DOWN) {
            return false
        }

        return when (triggerMode) {
            KillSwitchTriggerMode.VOLUME_DOWN_LONG_PRESS -> handleLongPressEvent(action, repeatCount, eventTimeMs)
            KillSwitchTriggerMode.VOLUME_DOWN_DOUBLE_PRESS -> handleDoublePressEvent(action, repeatCount, eventTimeMs)
        }
    }

    /**
     * Called by a scheduled timer after [longPressThresholdMs] so holding Volume-Down triggers
     * immediately at 600ms even if the device does not emit repeat ACTION_DOWN events.
     */
    @Synchronized
    fun checkLongPressTimeout(nowMs: Long = clock()): Boolean {
        if (triggerMode != KillSwitchTriggerMode.VOLUME_DOWN_LONG_PRESS) {
            return false
        }
        val downAt = activeDownAtMs ?: return false
        if (longPressFiredForCurrentHold) return false
        if (nowMs - downAt >= longPressThresholdMs) {
            longPressFiredForCurrentHold = true
            onKillSwitchTriggered(KillSwitchTriggerMode.VOLUME_DOWN_LONG_PRESS)
            return true
        }
        return false
    }

    /**
     * Returns remaining milliseconds until long-press threshold if a Volume-Down hold is active
     * and has not fired yet (at least 1ms so callers can reschedule without busy-spinning), or
     * null when not waiting on a long press.
     */
    @Synchronized
    fun remainingLongPressMs(nowMs: Long = clock()): Long? {
        if (triggerMode != KillSwitchTriggerMode.VOLUME_DOWN_LONG_PRESS) {
            return null
        }
        val downAt = activeDownAtMs ?: return null
        if (longPressFiredForCurrentHold) {
            return null
        }
        val remaining = longPressThresholdMs - (nowMs - downAt)
        return remaining.coerceAtLeast(1L)
    }

    private fun handleLongPressEvent(
        action: HardwareKeyAction,
        repeatCount: Int,
        eventTimeMs: Long
    ): Boolean {
        return when (action) {
            HardwareKeyAction.DOWN -> {
                if (activeDownAtMs == null || repeatCount == 0) {
                    activeDownAtMs = eventTimeMs
                    longPressFiredForCurrentHold = false
                    false
                } else {
                    val downAt = activeDownAtMs ?: return false
                    if (!longPressFiredForCurrentHold && (eventTimeMs - downAt) >= longPressThresholdMs) {
                        longPressFiredForCurrentHold = true
                        onKillSwitchTriggered(KillSwitchTriggerMode.VOLUME_DOWN_LONG_PRESS)
                        true
                    } else {
                        longPressFiredForCurrentHold
                    }
                }
            }
            HardwareKeyAction.UP -> {
                val downAt = activeDownAtMs
                val alreadyFired = longPressFiredForCurrentHold
                activeDownAtMs = null
                longPressFiredForCurrentHold = false

                if (alreadyFired) {
                    return true
                }
                if (downAt != null && (eventTimeMs - downAt) >= longPressThresholdMs) {
                    onKillSwitchTriggered(KillSwitchTriggerMode.VOLUME_DOWN_LONG_PRESS)
                    return true
                }
                false
            }
        }
    }

    private fun handleDoublePressEvent(
        action: HardwareKeyAction,
        repeatCount: Int,
        eventTimeMs: Long
    ): Boolean {
        if (action != HardwareKeyAction.DOWN || repeatCount > 0) {
            return false
        }
        val prevDown = lastDoublePressDownAtMs
        if (prevDown != null && (eventTimeMs - prevDown) in 0L..doublePressWindowMs) {
            lastDoublePressDownAtMs = null
            onKillSwitchTriggered(KillSwitchTriggerMode.VOLUME_DOWN_DOUBLE_PRESS)
            return true
        }
        lastDoublePressDownAtMs = eventTimeMs
        return false
    }

    companion object {
        /** Matches [android.view.KeyEvent.KEYCODE_VOLUME_DOWN]. */
        const val KEYCODE_VOLUME_DOWN = 25
        const val DEFAULT_LONG_PRESS_THRESHOLD_MS = 600L
        const val DEFAULT_DOUBLE_PRESS_WINDOW_MS = 400L
    }
}
