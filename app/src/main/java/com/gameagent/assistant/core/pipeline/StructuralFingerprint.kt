package com.gameagent.assistant.core.pipeline

import com.gameagent.assistant.service.accessibility.A11ySnapshot
import com.gameagent.assistant.service.accessibility.CompactUiElement
import com.gameagent.assistant.service.accessibility.PerceptionMode
import kotlinx.serialization.Serializable

/**
 * mobilerun-style structural screen fingerprint for regular Android apps.
 * Combines foreground package/activity identity with normalized UI element signatures
 * and enforces a Jaccard similarity guard (default >= 0.85).
 */
@Serializable
data class StructuralFingerprint(
    val packageName: String,
    val activityName: String = "",
    val elementSignatures: List<String> = emptyList(),
    val minJaccard: Double = DEFAULT_MIN_JACCARD
) {
    init {
        require(!minJaccard.isNaN() && minJaccard in 0.0..1.0) {
            "minJaccard must be in [0.0, 1.0], got $minJaccard"
        }
    }

    fun computeJaccard(other: StructuralFingerprint): Double {
        val pkgA = packageName.trim()
        val pkgB = other.packageName.trim()
        if (pkgA.isEmpty() || pkgB.isEmpty() || pkgA != pkgB) {
            return 0.0
        }
        val setA = elementSignatures.asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSet()
        val setB = other.elementSignatures.asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSet()
        if (setA.isEmpty() || setB.isEmpty()) {
            return 0.0
        }
        var intersection = 0
        for (item in setA) {
            if (item in setB) intersection++
        }
        val union = setA.size + setB.size - intersection
        return if (union <= 0) 0.0 else intersection.toDouble() / union.toDouble()
    }

    fun matches(current: StructuralFingerprint): Boolean {
        val pkgA = packageName.trim()
        val pkgB = current.packageName.trim()
        if (pkgA.isEmpty() || pkgB.isEmpty() || pkgA != pkgB) {
            return false
        }
        val actA = activityName.trim()
        val actB = current.activityName.trim()
        if (actA.isNotEmpty() && actB.isNotEmpty() && actA != actB) {
            return false
        }
        return computeJaccard(current) >= minJaccard
    }

    companion object {
        const val DEFAULT_MIN_JACCARD = 0.85

        fun fromA11ySnapshot(
            snapshot: A11ySnapshot,
            minJaccard: Double = DEFAULT_MIN_JACCARD
        ): StructuralFingerprint {
            if (snapshot.degraded || snapshot.perceptionMode != PerceptionMode.HYBRID_A11Y_AND_VISION) {
                return StructuralFingerprint(
                    packageName = snapshot.packageName.trim(),
                    activityName = snapshot.activityName.trim(),
                    elementSignatures = emptyList(),
                    minJaccard = minJaccard
                )
            }
            val signatures = snapshot.elements
                .mapNotNull { elementToSignature(it) }
                .distinct()
                .sorted()
            return StructuralFingerprint(
                packageName = snapshot.packageName.trim(),
                activityName = snapshot.activityName.trim(),
                elementSignatures = signatures,
                minJaccard = minJaccard
            )
        }

        internal fun elementToSignature(element: CompactUiElement): String? {
            val viewId = element.viewId.trim()
            val text = normalizeLabel(element.text)
            val desc = normalizeLabel(element.contentDesc)
            if (viewId.isEmpty() && text.isEmpty() && desc.isEmpty() && !element.clickable && !element.editable) {
                return null
            }
            return buildString {
                append("id=").append(viewId)
                append("|t=").append(text)
                append("|d=").append(desc)
                append("|c=").append(if (element.clickable) 1 else 0)
                append("|s=").append(if (element.scrollable) 1 else 0)
                append("|e=").append(if (element.editable) 1 else 0)
            }
        }

        private fun normalizeLabel(raw: String): String {
            return raw.trim()
                .replace(Regex("\\s+"), " ")
                .take(64)
        }
    }
}
