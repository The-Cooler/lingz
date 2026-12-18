package com.gameagent.assistant.core.agent

import com.gameagent.assistant.core.memory.SensitiveAppBlacklist
import com.gameagent.assistant.core.network.VlmActionType
import com.gameagent.assistant.core.utg.GameCanvasDHash
import com.gameagent.assistant.core.utg.UtgFingerprintEngine
import com.gameagent.assistant.core.utg.UtgPageFingerprint
import com.gameagent.assistant.core.utg.UtgRenderMode
import com.gameagent.assistant.core.vision.FrameFingerprint

enum class ReflectionOutcome(val code: String) {
    EXPECTED_PROGRESS("A"),
    WRONG_PAGE_OR_ERROR("B"),
    NO_CHANGE("C")
}

data class ReflectionAssessment(
    val outcome: ReflectionOutcome,
    val reason: String,
    val consecutiveTapNoChangeCount: Int,
    val consecutiveFailureCount: Int,
    val lastTapWasPureVisionNoChange: Boolean,
    val promptHint: String
)

/**
 * Zero-Token local post-action reflector.
 *
 * Classifies every executed step locally into:
 * - `A` ([ReflectionOutcome.EXPECTED_PROGRESS]): stateId / UI tree / global dHash / 3x3 grid / local patch changed.
 * - `B` ([ReflectionOutcome.WRONG_PAGE_OR_ERROR]): gesture failed or jumped into an unexpected package.
 * - `C` ([ReflectionOutcome.NO_CHANGE]): screen state and visual hashes showed virtually zero change.
 */
class LocalActionReflector(
    private val blacklistProvider: () -> List<String> = { SensitiveAppBlacklist.DEFAULT_RULES }
) {
    private var consecutiveTapNoChangeCount = 0
    private var consecutiveFailureCount = 0
    private var lastTapWasPureVisionNoChange = false
    private var pendingPromptHint = ""

    @Synchronized
    fun evaluateAfterAction(
        actionType: VlmActionType,
        actionDispatched: Boolean,
        beforePackage: String = "",
        afterPackage: String = "",
        beforeActivity: String = "",
        afterActivity: String = "",
        beforeFingerprint: UtgPageFingerprint? = null,
        afterFingerprint: UtgPageFingerprint? = null,
        beforeFrameFingerprint: FrameFingerprint? = null,
        afterFrameFingerprint: FrameFingerprint? = null,
        beforePatchDhash: String? = null,
        afterPatchDhash: String? = null,
        expectedPackage: String? = null,
        renderMode: UtgRenderMode? = beforeFingerprint?.renderMode,
        actionDescription: String = actionType.wireName
    ): ReflectionAssessment {
        val cleanBeforePkg = beforePackage.trim()
        val cleanAfterPkg = afterPackage.trim()
        val cleanAfterAct = afterActivity.trim()
        val effectiveRenderMode = renderMode ?: afterFingerprint?.renderMode ?: UtgRenderMode.GAME_CANVAS

        val (outcome, reason) = when {
            !actionDispatched -> {
                ReflectionOutcome.WRONG_PAGE_OR_ERROR to "手势或系统动作执行失败（$actionDescription）"
            }
            isUnexpectedPackageJump(
                actionType = actionType,
                beforePackage = cleanBeforePkg,
                afterPackage = cleanAfterPkg,
                expectedPackage = expectedPackage?.trim().orEmpty(),
                isAfterSensitive = cleanAfterPkg.isNotBlank() &&
                    SensitiveAppBlacklist.isSensitive(cleanAfterPkg, cleanAfterAct, blacklistProvider())
            ) -> {
                ReflectionOutcome.WRONG_PAGE_OR_ERROR to "跳入非预期应用页面（$cleanAfterPkg）"
            }
            hasEffectiveStateChange(
                beforePackage = cleanBeforePkg,
                afterPackage = cleanAfterPkg,
                beforeFingerprint = beforeFingerprint,
                afterFingerprint = afterFingerprint,
                beforeFrameFingerprint = beforeFrameFingerprint,
                afterFrameFingerprint = afterFrameFingerprint,
                beforePatchDhash = beforePatchDhash,
                afterPatchDhash = afterPatchDhash
            ) -> {
                ReflectionOutcome.EXPECTED_PROGRESS to "画面或页面结构已推进"
            }
            else -> {
                ReflectionOutcome.NO_CHANGE to "动作执行后画面与控件树均无明显变化"
            }
        }

        when (outcome) {
            ReflectionOutcome.EXPECTED_PROGRESS -> {
                consecutiveFailureCount = 0
                consecutiveTapNoChangeCount = 0
                lastTapWasPureVisionNoChange = false
                pendingPromptHint = ""
            }
            ReflectionOutcome.NO_CHANGE -> {
                consecutiveFailureCount += 1
                if (actionType == VlmActionType.TAP) {
                    consecutiveTapNoChangeCount += 1
                    lastTapWasPureVisionNoChange = (effectiveRenderMode == UtgRenderMode.GAME_CANVAS)
                } else {
                    consecutiveTapNoChangeCount = 0
                    lastTapWasPureVisionNoChange = false
                }
                pendingPromptHint = buildCorrectionOrReflectionHint(
                    outcome = outcome,
                    reason = reason,
                    actionDescription = actionDescription
                )
            }
            ReflectionOutcome.WRONG_PAGE_OR_ERROR -> {
                consecutiveFailureCount += 1
                consecutiveTapNoChangeCount = 0
                lastTapWasPureVisionNoChange = false
                pendingPromptHint = buildCorrectionOrReflectionHint(
                    outcome = outcome,
                    reason = reason,
                    actionDescription = actionDescription
                )
            }
        }

        return ReflectionAssessment(
            outcome = outcome,
            reason = reason,
            consecutiveTapNoChangeCount = consecutiveTapNoChangeCount,
            consecutiveFailureCount = consecutiveFailureCount,
            lastTapWasPureVisionNoChange = lastTapWasPureVisionNoChange,
            promptHint = pendingPromptHint
        )
    }

    @Synchronized
    fun shouldZoomCropForPreviousTapNoChange(): Boolean = lastTapWasPureVisionNoChange

    @Synchronized
    fun consumePendingHint(): String {
        val hint = pendingPromptHint
        pendingPromptHint = ""
        return hint
    }

    @Synchronized
    fun resetFailureCountersAfterTakeOver() {
        consecutiveFailureCount = 0
        consecutiveTapNoChangeCount = 0
        lastTapWasPureVisionNoChange = false
        pendingPromptHint = ""
    }

    @Synchronized
    fun reset() {
        consecutiveTapNoChangeCount = 0
        consecutiveFailureCount = 0
        lastTapWasPureVisionNoChange = false
        pendingPromptHint = ""
    }

    private fun buildCorrectionOrReflectionHint(
        outcome: ReflectionOutcome,
        reason: String,
        actionDescription: String
    ): String = buildString {
        if (consecutiveTapNoChangeCount >= 2) {
            append("[操作纠偏提示] 连续 ")
                .append(consecutiveTapNoChangeCount)
                .append(" 次点击后画面均无明显变化（可能存在目标过小偏移、按钮置灰或正在加载）。建议：调整更精准的点击位置、改用滑动 (swipe) 展开区域，或使用返回 (back) 更换操作路径。")
        }
        if (outcome == ReflectionOutcome.WRONG_PAGE_OR_ERROR || consecutiveFailureCount >= 2) {
            if (isNotEmpty()) append('\n')
            append("[单步反思提示] 上一步动作（")
                .append(actionDescription)
                .append("）未达到预期效果（")
                .append(reason)
                .append("）。请结合当前最新截图重新判断页面状态；若误入广告或无关页面，请优先执行 back 返回上一页或重新选择入口。")
        }
    }

    private fun isUnexpectedPackageJump(
        actionType: VlmActionType,
        beforePackage: String,
        afterPackage: String,
        expectedPackage: String,
        isAfterSensitive: Boolean
    ): Boolean {
        if (afterPackage.isEmpty()) return false
        if (expectedPackage.isNotEmpty() && afterPackage != expectedPackage) {
            return !isSystemDialogPackage(afterPackage)
        }
        if (beforePackage.isEmpty() || afterPackage == beforePackage) return false
        if (actionType == VlmActionType.BACK) return false
        if (isLauncherPackage(beforePackage) || isSystemDialogPackage(afterPackage)) return false
        if (isKnownRedirectOrBrowserPackage(afterPackage)) return true
        // When entering a sensitive payment/auth app (or returning from one), treat as intentional handoff unless expectedPackage was locked.
        if (isAfterSensitive) return false
        return false
    }

    private fun isKnownRedirectOrBrowserPackage(pkg: String): Boolean {
        val lower = pkg.lowercase()
        return lower.contains("browser") ||
            lower.contains("chrome") ||
            lower == "com.android.vending" ||
            lower.contains(".market") ||
            lower.contains("appmarket") ||
            lower.contains("appstore") ||
            lower.contains("samsungapps") ||
            lower == "com.tencent.mtt" ||
            lower == "com.ucmobile"
    }

    private fun hasEffectiveStateChange(
        beforePackage: String,
        afterPackage: String,
        beforeFingerprint: UtgPageFingerprint?,
        afterFingerprint: UtgPageFingerprint?,
        beforeFrameFingerprint: FrameFingerprint?,
        afterFrameFingerprint: FrameFingerprint?,
        beforePatchDhash: String?,
        afterPatchDhash: String?
    ): Boolean {
        if (beforePackage.isNotBlank() && afterPackage.isNotBlank() && beforePackage != afterPackage) {
            return true
        }
        if (beforeFingerprint != null && afterFingerprint != null) {
            if (!UtgFingerprintEngine.isSameStateNoChange(beforeFingerprint, afterFingerprint)) {
                return true
            }
            if (!beforePatchDhash.isNullOrBlank() && !afterPatchDhash.isNullOrBlank()) {
                val patchDist = GameCanvasDHash.hammingDistanceHex(beforePatchDhash, afterPatchDhash)
                if (patchDist != null && patchDist > GameCanvasDHash.NO_CHANGE_HAMMING_THRESHOLD) {
                    return true
                }
            }
            if (beforeFrameFingerprint != null && afterFrameFingerprint != null) {
                val sim = FrameFingerprint.computeSimilarity(beforeFrameFingerprint, afterFrameFingerprint)
                if (sim < FRAME_SIMILARITY_NO_CHANGE_THRESHOLD) {
                    return true
                }
            }
            return false
        }
        if (beforeFrameFingerprint != null && afterFrameFingerprint != null) {
            val sim = FrameFingerprint.computeSimilarity(beforeFrameFingerprint, afterFrameFingerprint)
            return sim < FRAME_SIMILARITY_NO_CHANGE_THRESHOLD
        }
        return false
    }

    private fun isLauncherPackage(pkg: String): Boolean {
        val lower = pkg.lowercase()
        return lower.contains("launcher") ||
            lower == "com.miui.home" ||
            lower == "com.huawei.android.launcher" ||
            lower == "com.oppo.launcher" ||
            lower == "com.bbk.launcher2" ||
            lower == "com.sec.android.app.launcher"
    }

    private fun isSystemDialogPackage(pkg: String): Boolean {
        val lower = pkg.lowercase()
        return lower.contains("permissioncontroller") ||
            lower.contains("packageinstaller") ||
            lower == "com.android.systemui" ||
            lower == "android"
    }

    companion object {
        const val FRAME_SIMILARITY_NO_CHANGE_THRESHOLD = 0.992
    }
}
