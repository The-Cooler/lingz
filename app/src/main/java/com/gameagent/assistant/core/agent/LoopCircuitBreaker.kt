package com.gameagent.assistant.core.agent

import com.gameagent.assistant.core.config.AppConfig
import com.gameagent.assistant.core.network.VlmActionDecision
import com.gameagent.assistant.core.network.VlmActionType

sealed class CircuitBreakerDecision {
    data object Continue : CircuitBreakerDecision()

    sealed class Tripped(val userMessage: String) : CircuitBreakerDecision() {
        data class MaxStepsReached(val maxSteps: Int) : Tripped(
            userMessage = "已达到单任务最大步数（$maxSteps 步），已自动停止任务"
        )

        data class ConsecutiveFailuresHandover(
            val consecutiveFailures: Int,
            val lastReason: String
        ) : Tripped(
            userMessage = "连续 $consecutiveFailures 次操作未能推进画面（$lastReason），请您协助处理当前界面后点击继续"
        )

        data class RepeatedIdenticalAction(
            val actionSignature: String,
            val repeatCount: Int
        ) : Tripped(
            userMessage = "检测到连续 $repeatCount 次重复执行相同操作，已自动停止以防止死循环"
        )
    }
}

/**
 * Three mechanical local circuit breakers:
 * 1. Maximum steps per task (`maxSteps`, default 30, configurable via [AppConfig]).
 * 2. Consecutive failures (`B`/`C` from [LocalActionReflector]) >= 3 -> pause & hand over to human.
 * 3. Consecutive identical actions >= 3 (explicitly excluding `swipe` and `back`) -> stop loop immediately.
 */
class LoopCircuitBreaker(
    val maxSteps: Int = AppConfig.DEFAULT_MAX_STEPS_PER_TASK,
    val maxConsecutiveFailures: Int = DEFAULT_MAX_CONSECUTIVE_FAILURES,
    val maxRepeatedIdenticalActions: Int = DEFAULT_MAX_REPEATED_IDENTICAL_ACTIONS
) {
    private var consecutiveFailures = 0
    private var lastActionSignature: String? = null
    private var identicalActionStreak = 0

    init {
        require(maxSteps >= 1) { "maxSteps 必须 >= 1: $maxSteps" }
        require(maxConsecutiveFailures >= 1) { "maxConsecutiveFailures 必须 >= 1: $maxConsecutiveFailures" }
        require(maxRepeatedIdenticalActions >= 2) {
            "maxRepeatedIdenticalActions 必须 >= 2: $maxRepeatedIdenticalActions"
        }
    }

    @Synchronized
    fun checkStepBudget(stepIndex: Int): CircuitBreakerDecision {
        return if (stepIndex > maxSteps) {
            CircuitBreakerDecision.Tripped.MaxStepsReached(maxSteps)
        } else {
            CircuitBreakerDecision.Continue
        }
    }

    @Synchronized
    fun checkAndRecordAction(decision: VlmActionDecision): CircuitBreakerDecision {
        val sig = canonicalSignatureFor(decision)
        if (sig == null) {
            // swipe / back / terminal control actions are explicitly excluded from repeated-action breaker
            lastActionSignature = null
            identicalActionStreak = 0
            return CircuitBreakerDecision.Continue
        }
        if (sig == lastActionSignature) {
            identicalActionStreak += 1
        } else {
            lastActionSignature = sig
            identicalActionStreak = 1
        }
        return if (identicalActionStreak >= maxRepeatedIdenticalActions) {
            CircuitBreakerDecision.Tripped.RepeatedIdenticalAction(
                actionSignature = sig,
                repeatCount = identicalActionStreak
            )
        } else {
            CircuitBreakerDecision.Continue
        }
    }

    @Synchronized
    fun recordReflectionOutcome(
        outcome: ReflectionOutcome,
        reason: String = ""
    ): CircuitBreakerDecision {
        if (outcome == ReflectionOutcome.EXPECTED_PROGRESS) {
            consecutiveFailures = 0
            return CircuitBreakerDecision.Continue
        }
        consecutiveFailures += 1
        return if (consecutiveFailures >= maxConsecutiveFailures) {
            CircuitBreakerDecision.Tripped.ConsecutiveFailuresHandover(
                consecutiveFailures = consecutiveFailures,
                lastReason = reason.ifBlank { "界面无有效推进" }
            )
        } else {
            CircuitBreakerDecision.Continue
        }
    }

    @Synchronized
    fun resetAfterHumanTakeOver() {
        consecutiveFailures = 0
        lastActionSignature = null
        identicalActionStreak = 0
    }

    @Synchronized
    fun reset() {
        consecutiveFailures = 0
        lastActionSignature = null
        identicalActionStreak = 0
    }

    private fun canonicalSignatureFor(decision: VlmActionDecision): String? {
        return when (decision.actionType()) {
            VlmActionType.SWIPE,
            VlmActionType.BACK,
            VlmActionType.DONE,
            VlmActionType.REPLY,
            VlmActionType.NEED_MANUAL_PIN,
            VlmActionType.TAKE_OVER -> null
            VlmActionType.TAP -> {
                val box = decision.targetBoxOrNull() ?: return null
                "tap:${box.x1},${box.y1},${box.x2},${box.y2}"
            }
            VlmActionType.WAIT -> "wait:${decision.waitMs}"
            VlmActionType.READ_PLAYBOOK -> {
                val docs = decision.resolvedDocIds().joinToString(",")
                "read_playbook:$docs"
            }
            VlmActionType.CALL_SHORTCUT -> {
                val id = decision.shortcutId?.trim().orEmpty()
                val args = decision.resolvedShortcutArgs().entries
                    .sortedBy { it.key }
                    .joinToString(",") { "${it.key}=${it.value}" }
                "call_shortcut:$id:$args"
            }
        }
    }

    companion object {
        const val DEFAULT_MAX_CONSECUTIVE_FAILURES = 3
        const val DEFAULT_MAX_REPEATED_IDENTICAL_ACTIONS = 3
    }
}
