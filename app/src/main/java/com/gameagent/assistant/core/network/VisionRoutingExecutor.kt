package com.gameagent.assistant.core.network

import com.gameagent.assistant.core.config.ModelEndpointConfig
import com.gameagent.assistant.core.config.ValidatedConfig

data class DecisionRequestOptions(
    val useCompactProtocol: Boolean = false
)

data class GroundingRequestOptions(
    val isZoomCrop: Boolean = false
)

/**
 * Single-switch VLM/LLM routing executor:
 * - `visionModelEnabled == false`: `mainModel` exclusively handles screen reading, zoom-crop
 *   grounding, dialogue, and planning (requires `mainModel.supportsVision == true`, Fail-Loud otherwise).
 * - `visionModelEnabled == true`: `visionModel` exclusively handles screen reading and zoom-crop
 *   grounding (requires complete `visionModel` with `supportsVision == true`, Fail-Loud without
 *   silent fallback to `mainModel`), while `mainModel` focuses on planning, memory, distillation,
 *   and hot-patching.
 */
class VisionRoutingExecutor internal constructor(
    private val requestDecisionWithOptions: suspend (
        endpoint: ModelEndpointConfig,
        screenshotBase64Jpeg: String,
        userIntent: String,
        historySummary: String,
        uiTreeSummary: String,
        slidingContext: SlidingVisualContext?,
        memoryPromptContext: String,
        options: DecisionRequestOptions
    ) -> VlmActionDecision,
    private val requestGroundingWithOptions: suspend (
        groundingEndpoint: ModelEndpointConfig,
        screenshotBase64Jpeg: String,
        targetDescription: String,
        options: GroundingRequestOptions
    ) -> GroundingOnlyResult
) {
    constructor(
        requestDecision: suspend (
            endpoint: ModelEndpointConfig,
            screenshotBase64Jpeg: String,
            userIntent: String,
            historySummary: String,
            uiTreeSummary: String,
            slidingContext: SlidingVisualContext?,
            memoryPromptContext: String
        ) -> VlmActionDecision,
        requestGrounding: suspend (
            groundingEndpoint: ModelEndpointConfig,
            screenshotBase64Jpeg: String,
            targetDescription: String
        ) -> GroundingOnlyResult
    ) : this(
        requestDecisionWithOptions = { endpoint, screenshot, intent, history, uiTree, sliding, memory, _ ->
            requestDecision(endpoint, screenshot, intent, history, uiTree, sliding, memory)
        },
        requestGroundingWithOptions = { endpoint, screenshot, targetDesc, _ ->
            requestGrounding(endpoint, screenshot, targetDesc)
        }
    )

    suspend fun decideNextAction(
        config: ValidatedConfig,
        screenshotBase64Jpeg: String,
        userIntent: String,
        historySummary: String = "",
        uiTreeSummary: String = "",
        slidingContext: SlidingVisualContext? = null,
        memoryPromptContext: String = ""
    ): VlmActionDecision {
        val visionEndpoint = resolveExclusiveVisionEndpoint(config)
        val resolvedDecision = requestDecisionWithOptions(
            visionEndpoint,
            screenshotBase64Jpeg,
            userIntent,
            historySummary,
            uiTreeSummary,
            slidingContext,
            memoryPromptContext,
            DecisionRequestOptions(useCompactProtocol = config.compactActionProtocolEnabled)
        )

        slidingContext?.recordTurnAndPruneImages(
            userSummary = userIntent,
            assistantThought = resolvedDecision.thought,
            executionSummary = "action=${resolvedDecision.action}",
            assistantReply = resolvedDecision.reply.orEmpty()
        )
        return resolvedDecision
    }

    suspend fun locateZoomCropTarget(
        config: ValidatedConfig,
        zoomedCropBase64Jpeg: String,
        targetDescription: String
    ): GroundingOnlyResult {
        val visionEndpoint = resolveExclusiveVisionEndpoint(config)
        return requestGroundingWithOptions(
            visionEndpoint,
            zoomedCropBase64Jpeg,
            targetDescription,
            GroundingRequestOptions(isZoomCrop = true)
        )
    }

    private fun resolveExclusiveVisionEndpoint(config: ValidatedConfig): ModelEndpointConfig {
        if (config.visionModelEnabled) {
            val dedicated = config.visionModel?.takeIf { it.isComplete() && it.supportsVision }
                ?: config.effectiveGroundingModel.takeIf { it.isComplete() && it.supportsVision }
            return dedicated ?: throw IllegalStateException(
                "已开启独立视觉模型，但未配置完整或当前模型不支持图像输入，请前往「模型中心」检查独立视觉模型配置。"
            )
        }
        if (!config.mainModel.supportsVision) {
            throw IllegalStateException(
                "当前主模型不支持图像输入，且未开启独立视觉模型，请前往「模型中心」开启并配置独立视觉模型。"
            )
        }
        return config.mainModel
    }
}
