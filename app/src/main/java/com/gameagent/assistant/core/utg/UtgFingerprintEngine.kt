package com.gameagent.assistant.core.utg

import com.gameagent.assistant.core.memory.PrivacySanitizer
import com.gameagent.assistant.service.accessibility.A11ySnapshot
import com.gameagent.assistant.service.accessibility.CompactUiElement
import com.gameagent.assistant.service.accessibility.PerceptionMode
import java.security.MessageDigest

/**
 * Dual-mode page state fingerprinting engine:
 * - Mode A (A11Y_TREE): AutoDroid-style denoised structureId + stateId SHA-256 hashes.
 * - Mode B (GAME_CANVAS): Pure-Kotlin 64-bit global dHash + 3x3 grid dHash (zero OCR).
 */
object UtgFingerprintEngine {

    private val GAME_SURFACE_CLASS_MARKERS = listOf(
        "SurfaceView",
        "GLSurfaceView",
        "TextureView",
        "UnityPlayer",
        "Cocos2dxGLSurfaceView",
        "Unreal"
    )

    private val FULL_DATE_REGEX = Regex("""\b\d{4}[-/.]\d{1,2}[-/.]\d{1,2}\b""")
    private val SHORT_DATE_REGEX = Regex("""\b\d{1,2}[-/]\d{1,2}\b""")
    private val CJK_DATE_REGEX = Regex("""(?:\d{4}年)?\d{1,2}月\d{1,2}[日号]?""")
    private val TIME_REGEX = Regex("""\b\d{1,2}:\d{2}(?::\d{2})?\b""")
    private val COUNTDOWN_CJK_REGEX = Regex("""\d+\s*(?:天|小时|分钟|秒钟|时|分|秒)""")
    private val COUNTDOWN_UNIT_REGEX = Regex("""\b\d+\s*(?:ms|sec|min|hr|[hms])\b""", RegexOption.IGNORE_CASE)
    private val PERCENT_REGEX = Regex("""\d+(?:\.\d+)?\s*%""")
    private val DYNAMIC_NUMBER_REGEX = Regex("""\b[+-]?\d+(?:[.,]\d+)*\+?""")
    private val MULTI_SPACE_REGEX = Regex("""\s+""")

    fun resolveRenderMode(snapshot: A11ySnapshot?): UtgRenderMode {
        if (snapshot == null ||
            snapshot.degraded ||
            snapshot.perceptionMode == PerceptionMode.PURE_VISION ||
            snapshot.elements.isEmpty()
        ) {
            return UtgRenderMode.GAME_CANVAS
        }
        val hasNonSurfaceElement = snapshot.elements.any { !isGameSurfaceElement(it) }
        return if (hasNonSurfaceElement) UtgRenderMode.A11Y_TREE else UtgRenderMode.GAME_CANVAS
    }

    fun isGameSurfaceElement(element: CompactUiElement): Boolean {
        if (element.text.isNotBlank() || element.contentDesc.isNotBlank()) {
            return false
        }
        val cls = element.className.trim()
        if (cls.isEmpty()) return false
        return GAME_SURFACE_CLASS_MARKERS.any { marker ->
            cls.endsWith(marker) || cls.contains(marker)
        }
    }

    fun fromSnapshotAndPixels(
        snapshot: A11ySnapshot?,
        pixelBuffer: PixelBuffer?,
        fallbackPackageName: String = "",
        fallbackActivityName: String = ""
    ): UtgPageFingerprint? {
        val pkg = snapshot?.packageName?.trim()?.takeIf { it.isNotEmpty() }
            ?: fallbackPackageName.trim()
        val act = snapshot?.activityName?.trim()?.takeIf { it.isNotEmpty() }
            ?: fallbackActivityName.trim()
        val mode = resolveRenderMode(snapshot)
        return when (mode) {
            UtgRenderMode.A11Y_TREE -> {
                val snap = snapshot ?: return null
                fromA11ySnapshot(
                    snapshot = if (snap.packageName.isBlank() || snap.activityName.isBlank()) {
                        snap.copy(packageName = pkg, activityName = act)
                    } else {
                        snap
                    }
                )
            }
            UtgRenderMode.GAME_CANVAS -> {
                val buf = pixelBuffer ?: return null
                fromPixelBuffer(buffer = buf, packageName = pkg, activityName = act)
            }
        }
    }

    fun fromA11ySnapshot(snapshot: A11ySnapshot): UtgPageFingerprint {
        val pkg = snapshot.packageName.trim()
        val act = snapshot.activityName.trim()
        val shortAct = shortActivityName(pkg, act)

        val structureTokens = snapshot.elements
            .mapNotNull { el ->
                val cls = el.className.trim()
                val vid = el.viewId.trim()
                if (cls.isEmpty() && vid.isEmpty()) null else "$cls|$vid"
            }
            .distinct()
            .sorted()

        val stateTokens = snapshot.elements
            .map { el ->
                val role = resolveElementRole(el)
                val combinedText = buildString {
                    val t = el.text.trim()
                    val d = el.contentDesc.trim()
                    if (t.isNotEmpty()) append(t)
                    if (d.isNotEmpty() && d != t) {
                        if (isNotEmpty()) append(' ')
                        append(d)
                    }
                }
                val denoised = denoiseText(combinedText)
                "$role|$denoised|chk=${el.checked}"
            }
            .distinct()
            .sorted()

        val structureId = sha256Hex(buildString {
            append("act=").append(shortAct)
            structureTokens.forEach { append('\n').append(it) }
        })
        val stateId = sha256Hex(buildString {
            append("act=").append(shortAct)
            stateTokens.forEach { append('\n').append(it) }
        })

        return UtgPageFingerprint(
            renderMode = UtgRenderMode.A11Y_TREE,
            packageName = pkg,
            activity = act,
            structureId = structureId,
            stateId = stateId,
            summary = buildSafeA11ySummary(shortAct, snapshot.elements)
        )
    }

    fun fromPixelBuffer(
        buffer: PixelBuffer,
        packageName: String = "",
        activityName: String = ""
    ): UtgPageFingerprint {
        val globalHash = GameCanvasDHash.computeGlobalDHash(buffer)
        val gridHashes = GameCanvasDHash.computeGridDHash(buffer)
        val globalHex = GameCanvasDHash.toHex64(globalHash)
        val gridHex = GameCanvasDHash.gridToHex(gridHashes)
        val stateId = sha256Hex("$globalHex|$gridHex")
        val shortAct = shortActivityName(packageName, activityName)
        return UtgPageFingerprint(
            renderMode = UtgRenderMode.GAME_CANVAS,
            packageName = packageName.trim(),
            activity = activityName.trim(),
            structureId = globalHex,
            stateId = stateId,
            dhashHex = globalHex,
            dhashBits = globalHash,
            gridDhashHex = gridHex,
            gridDhashBits = gridHashes,
            summary = if (shortAct.isNotBlank()) "画面:$shortAct" else "游戏画面"
        )
    }

    fun shortActivityName(packageName: String, activityName: String): String {
        val cleanAct = activityName.trim()
        if (cleanAct.isEmpty()) return ""
        val cleanPkg = packageName.trim()
        val stripped = if (cleanPkg.isNotEmpty() && cleanAct.startsWith(cleanPkg)) {
            cleanAct.removePrefix(cleanPkg).trimStart('.')
        } else {
            cleanAct.substringAfterLast('.')
        }
        return stripped.ifBlank { cleanAct }
    }

    fun denoiseText(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        var out = trimmed
        out = CJK_DATE_REGEX.replace(out, "<DATE>")
        out = FULL_DATE_REGEX.replace(out, "<DATE>")
        out = SHORT_DATE_REGEX.replace(out, "<DATE>")
        out = TIME_REGEX.replace(out, "<TIME>")
        out = COUNTDOWN_CJK_REGEX.replace(out, "<TIME>")
        out = COUNTDOWN_UNIT_REGEX.replace(out, "<TIME>")
        out = PERCENT_REGEX.replace(out, "<PCT>")
        out = DYNAMIC_NUMBER_REGEX.replace(out, "<NUM>")
        return MULTI_SPACE_REGEX.replace(out, " ").trim()
    }

    fun isSameStateNoChange(before: UtgPageFingerprint, after: UtgPageFingerprint): Boolean {
        if (before.renderMode != after.renderMode) return false
        return when (before.renderMode) {
            UtgRenderMode.A11Y_TREE -> before.stateId == after.stateId
            UtgRenderMode.GAME_CANVAS -> {
                val dist = GameCanvasDHash.hammingDistance(before.dhashBits, after.dhashBits)
                dist <= GameCanvasDHash.NO_CHANGE_HAMMING_THRESHOLD &&
                    !GameCanvasDHash.hasSignificantGridChange(before.gridDhashBits, after.gridDhashBits)
            }
        }
    }

    fun matchesExpectedNode(actual: UtgPageFingerprint, expected: UtgNode): Boolean {
        if (actual.renderMode != expected.renderMode) return false
        return when (actual.renderMode) {
            UtgRenderMode.A11Y_TREE -> {
                if (expected.stateId.isNotEmpty()) {
                    actual.stateId == expected.stateId
                } else {
                    actual.structureId.isNotEmpty() && actual.structureId == expected.structureId
                }
            }
            UtgRenderMode.GAME_CANVAS -> {
                val expectedGlobal = GameCanvasDHash.parseHex64(expected.dhashHex)
                    ?: GameCanvasDHash.parseHex64(expected.structureId)
                    ?: return false
                val globalDist = GameCanvasDHash.hammingDistance(actual.dhashBits, expectedGlobal)
                if (globalDist > GameCanvasDHash.GLOBAL_CLUSTER_HAMMING_THRESHOLD) {
                    return false
                }
                val expectedGrid = GameCanvasDHash.parseGridHex(expected.gridDhashHex)
                if (expectedGrid != null && actual.gridDhashBits.isNotEmpty()) {
                    !GameCanvasDHash.hasSignificantGridChange(actual.gridDhashBits, expectedGrid)
                } else {
                    true
                }
            }
        }
    }

    fun matchesClusterNode(actual: UtgPageFingerprint, existing: UtgNode): Boolean {
        if (actual.renderMode != existing.renderMode) return false
        return when (actual.renderMode) {
            UtgRenderMode.A11Y_TREE -> {
                if (existing.stateId.isNotEmpty()) {
                    actual.stateId == existing.stateId
                } else {
                    actual.structureId == existing.structureId
                }
            }
            UtgRenderMode.GAME_CANVAS -> matchesExpectedNode(actual, existing)
        }
    }

    private fun resolveElementRole(el: CompactUiElement): String {
        val cls = el.className.trim().substringAfterLast('.')
        val flags = buildString {
            if (el.clickable) append('C')
            if (el.scrollable) append('S')
            if (el.editable) append('E')
            if (el.checkable) append('K')
        }
        return when {
            cls.isNotEmpty() && flags.isNotEmpty() -> "$cls[$flags]"
            cls.isNotEmpty() -> cls
            flags.isNotEmpty() -> "Node[$flags]"
            else -> "Node"
        }
    }

    private fun buildSafeA11ySummary(shortAct: String, elements: List<CompactUiElement>): String {
        val rawTitles = elements.asSequence()
            .mapNotNull { el ->
                val txt = el.text.trim().ifEmpty { el.contentDesc.trim() }
                txt.takeIf { it.isNotEmpty() }?.take(20)
            }
            .distinct()
            .take(3)
            .joinToString(" / ")
        val raw = listOf(shortAct, rawTitles).filter { it.isNotBlank() }.joinToString(": ").take(60)
        if (raw.isEmpty()) return ""
        val sanitized = PrivacySanitizer.sanitizeForMemory(raw, "utg.json")
        return if (sanitized.rejected) shortAct.take(40) else sanitized.sanitizedText.take(60)
    }

    fun sha256Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val bytes = digest.digest(input.toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }
}
