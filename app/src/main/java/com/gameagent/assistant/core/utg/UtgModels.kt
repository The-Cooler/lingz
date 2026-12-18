package com.gameagent.assistant.core.utg

import kotlinx.serialization.Serializable

@Serializable
enum class UtgRenderMode {
    A11Y_TREE,
    GAME_CANVAS
}

@Serializable
data class UtgSelector(
    val normCenter: List<Float>,
    val endNormCenter: List<Float>? = null,
    val patchDhash: String = "",
    val viewId: String = "",
    val text: String = "",
    val className: String = ""
) {
    init {
        require(normCenter.size == 2) {
            "UtgSelector.normCenter must have 2 floats [x, y], got ${normCenter.size}"
        }
        require(normCenter[0] in 0f..1f && normCenter[1] in 0f..1f) {
            "UtgSelector.normCenter must be in [0f..1f], got $normCenter"
        }
        if (endNormCenter != null) {
            require(endNormCenter.size == 2) {
                "UtgSelector.endNormCenter must have 2 floats [x, y], got ${endNormCenter.size}"
            }
            require(endNormCenter[0] in 0f..1f && endNormCenter[1] in 0f..1f) {
                "UtgSelector.endNormCenter must be in [0f..1f], got $endNormCenter"
            }
        }
    }
}

@Serializable
data class UtgNode(
    val nodeId: String,
    val structureId: String,
    val stateId: String = "",
    val renderMode: UtgRenderMode,
    val activity: String = "",
    val dhashHex: String = "",
    val gridDhashHex: String = "",
    val summary: String = "",
    val visitCount: Int = 1,
    val lastSeenAt: Long = 0L
)

@Serializable
data class UtgEdge(
    val fromId: String,
    val toId: String,
    val actionType: String,
    val selector: UtgSelector,
    val successCount: Int = 1,
    val failCount: Int = 0,
    val lastUsedAt: Long = 0L
) {
    val totalAttempts: Int
        get() = (successCount + failCount).coerceAtLeast(0)

    val successRate: Double
        get() = if (totalAttempts <= 0) 1.0 else successCount.toDouble() / totalAttempts.toDouble()

    fun shouldPruneZombie(
        minFailCount: Int = DEFAULT_ZOMBIE_FAIL_COUNT,
        minSuccessRate: Double = DEFAULT_ZOMBIE_MIN_SUCCESS_RATE
    ): Boolean {
        return failCount >= minFailCount && totalAttempts > 0 && successRate < minSuccessRate
    }

    companion object {
        const val DEFAULT_ZOMBIE_FAIL_COUNT = 3
        const val DEFAULT_ZOMBIE_MIN_SUCCESS_RATE = 0.3
    }
}

@Serializable
data class UtgGraph(
    val schemaVersion: Int = 1,
    val packageName: String = "",
    val nodes: List<UtgNode> = emptyList(),
    val edges: List<UtgEdge> = emptyList()
)

data class UtgPageFingerprint(
    val renderMode: UtgRenderMode,
    val packageName: String,
    val activity: String,
    val structureId: String,
    val stateId: String,
    val dhashHex: String = "",
    val dhashBits: Long = 0L,
    val gridDhashHex: String = "",
    val gridDhashBits: LongArray = LongArray(0),
    val summary: String = ""
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is UtgPageFingerprint) return false
        return renderMode == other.renderMode &&
            packageName == other.packageName &&
            activity == other.activity &&
            structureId == other.structureId &&
            stateId == other.stateId &&
            dhashHex == other.dhashHex &&
            dhashBits == other.dhashBits &&
            gridDhashHex == other.gridDhashHex &&
            gridDhashBits.contentEquals(other.gridDhashBits) &&
            summary == other.summary
    }

    override fun hashCode(): Int {
        var result = renderMode.hashCode()
        result = 31 * result + packageName.hashCode()
        result = 31 * result + activity.hashCode()
        result = 31 * result + structureId.hashCode()
        result = 31 * result + stateId.hashCode()
        result = 31 * result + dhashHex.hashCode()
        result = 31 * result + dhashBits.hashCode()
        result = 31 * result + gridDhashHex.hashCode()
        result = 31 * result + gridDhashBits.contentHashCode()
        result = 31 * result + summary.hashCode()
        return result
    }
}
