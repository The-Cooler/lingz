package com.gameagent.assistant.service.agent

import android.content.Context
import android.graphics.Bitmap
import com.gameagent.assistant.core.network.GroundingBox
import com.gameagent.assistant.service.accessibility.A11ySnapshot
import com.gameagent.assistant.service.accessibility.CompactUiElement
import com.gameagent.assistant.service.accessibility.NormalizedPoint
import com.gameagent.assistant.service.accessibility.PerceptionMode
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

@Serializable
data class NormalizedPointRecord(
    val x: Float,
    val y: Float
)

@Serializable
data class TrajectoryStepRecord(
    val stepIndex: Int,
    val timestampMs: Long,
    val source: String,
    val userIntent: String,
    val actionType: String,
    val targetBox: GroundingBox? = null,
    val point: NormalizedPointRecord? = null,
    val beforeImagePath: String,
    val afterImagePath: String,
    val packageName: String = "",
    val activityName: String = "",
    val compactElements: List<CompactUiElement> = emptyList(),
    val perceptionMode: PerceptionMode = PerceptionMode.PURE_VISION,
    val isHumanCorrection: Boolean = (source == "HUMAN_ANNOTATION"),
    val endBox: GroundingBox? = null
)

data class TrajectorySessionSummary(
    val sessionId: String,
    val stepCount: Int,
    val lastModifiedMs: Long
)

/**
 * Learning from Demonstration (LfD) & Multimodal Alignment Recorder.
 * Aligns voice intent transcripts with before/after screenshots, normalized gesture boxes,
 * foreground A11ySnapshot metadata (package/activity/elements), and human correction markers.
 */
class DemonstrationRecorder(private val trajectoriesRoot: File) {

    constructor(context: Context) : this(File(context.applicationContext.filesDir, "trajectories"))

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    var activeSessionId: String? = null
        private set

    private var stepCounter = 0

    val currentStepCount: Int
        get() = stepCounter

    @Volatile
    private var onStepRecordedListener: ((Int) -> Unit)? = null

    fun setOnStepRecordedListener(listener: ((Int) -> Unit)?) {
        onStepRecordedListener = listener
    }

    fun startNewSession(sessionId: String = "traj_${System.currentTimeMillis()}"): String {
        val dir = sessionDir(sessionId)
        val framesDir = File(dir, "frames")
        if (!framesDir.exists() && !framesDir.mkdirs()) {
            throw IllegalStateException("无法创建轨迹录制目录: ${framesDir.absolutePath}")
        }
        activeSessionId = sessionId
        stepCounter = 0
        onStepRecordedListener?.invoke(0)
        return sessionId
    }

    fun stopSession(): String? {
        val finished = activeSessionId
        activeSessionId = null
        stepCounter = 0
        onStepRecordedListener?.invoke(0)
        return finished
    }

    fun recordStep(
        source: String,
        userIntent: String,
        actionType: String,
        targetBox: GroundingBox?,
        point: NormalizedPoint?,
        beforeBitmap: Bitmap,
        afterBitmap: Bitmap,
        a11ySnapshot: A11ySnapshot? = null,
        isHumanCorrection: Boolean = (source == "HUMAN_ANNOTATION"),
        endBox: GroundingBox? = null
    ): TrajectoryStepRecord {
        val sid = activeSessionId ?: startNewSession()
        val dir = sessionDir(sid)
        val framesDir = File(dir, "frames").apply { mkdirs() }
        val idx = ++stepCounter

        val beforeFile = File(framesDir, "step_${idx}_before.jpg")
        val afterFile = File(framesDir, "step_${idx}_after.jpg")
        saveJpeg(beforeBitmap, beforeFile)
        saveJpeg(afterBitmap, afterFile)

        val validA11y = a11ySnapshot != null &&
            !a11ySnapshot.degraded &&
            a11ySnapshot.perceptionMode == PerceptionMode.HYBRID_A11Y_AND_VISION

        val record = TrajectoryStepRecord(
            stepIndex = idx,
            timestampMs = System.currentTimeMillis(),
            source = source,
            userIntent = userIntent,
            actionType = actionType,
            targetBox = targetBox,
            point = point?.let { NormalizedPointRecord(it.x.toFloat(), it.y.toFloat()) },
            beforeImagePath = beforeFile.absolutePath,
            afterImagePath = afterFile.absolutePath,
            packageName = a11ySnapshot?.packageName.orEmpty(),
            activityName = a11ySnapshot?.activityName.orEmpty(),
            compactElements = if (validA11y) a11ySnapshot.elements else emptyList(),
            perceptionMode = if (validA11y) PerceptionMode.HYBRID_A11Y_AND_VISION else PerceptionMode.PURE_VISION,
            isHumanCorrection = isHumanCorrection,
            endBox = endBox
        )

        val jsonlFile = File(dir, "events.jsonl")
        jsonlFile.appendText(json.encodeToString(record) + "\n")
        onStepRecordedListener?.invoke(idx)
        return record
    }

    fun listSessions(): List<TrajectorySessionSummary> {
        if (!trajectoriesRoot.exists()) return emptyList()
        return trajectoriesRoot.listFiles()
            ?.filter { it.isDirectory && File(it, "events.jsonl").exists() }
            ?.map { dir ->
                val eventsFile = File(dir, "events.jsonl")
                val count = eventsFile.readLines().count { it.isNotBlank() }
                TrajectorySessionSummary(
                    sessionId = dir.name,
                    stepCount = count,
                    lastModifiedMs = eventsFile.lastModified()
                )
            }
            ?.sortedByDescending { it.lastModifiedMs }
            .orEmpty()
    }

    fun loadSession(sessionId: String): List<TrajectoryStepRecord> {
        val eventsFile = File(sessionDir(sessionId), "events.jsonl")
        if (!eventsFile.exists()) {
            throw IllegalStateException("找不到轨迹会话: $sessionId")
        }
        return eventsFile.readLines()
            .filter { it.isNotBlank() }
            .map { json.decodeFromString(TrajectoryStepRecord.serializer(), it) }
    }

    fun deleteStep(sessionId: String, stepIndex: Int): List<TrajectoryStepRecord> {
        val dir = sessionDir(sessionId)
        val eventsFile = File(dir, "events.jsonl")
        if (!eventsFile.exists()) {
            throw IllegalStateException("找不到轨迹会话: $sessionId")
        }
        val current = loadSession(sessionId)
        val toRemove = current.filter { it.stepIndex == stepIndex }
        if (toRemove.isEmpty()) {
            throw IllegalStateException("轨迹会话 $sessionId 中不存在步骤 #$stepIndex")
        }
        val remaining = current.filterNot { it.stepIndex == stepIndex }
        val payload = buildString {
            for (step in remaining) {
                append(json.encodeToString(step))
                append('\n')
            }
        }
        val tmpFile = File(dir, "events.jsonl.tmp")
        tmpFile.writeText(payload)
        try {
            try {
                Files.move(
                    tmpFile.toPath(),
                    eventsFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(
                    tmpFile.toPath(),
                    eventsFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING
                )
            }
        } catch (err: Exception) {
            tmpFile.delete()
            throw IllegalStateException("原子更新轨迹步骤失败: ${err.message}", err)
        }

        val sessionRootPath = dir.canonicalFile.toPath()
        for (removed in toRemove) {
            deleteFileInsideSession(sessionRootPath, removed.beforeImagePath)
            deleteFileInsideSession(sessionRootPath, removed.afterImagePath)
        }
        return remaining
    }

    fun deleteSession(sessionId: String): Boolean {
        val dir = sessionDir(sessionId)
        if (activeSessionId == sessionId) {
            stopSession()
        }
        if (!dir.exists()) return false
        return dir.deleteRecursively()
    }

    fun validateSessionId(sessionId: String) {
        require(sessionId.isNotBlank()) { "轨迹会话 ID 不能为空" }
        require(sessionId != "." && sessionId != ".." && !sessionId.contains("..")) {
            "非法的轨迹会话 ID (禁止路径穿越): $sessionId"
        }
        require(!sessionId.contains('/') && !sessionId.contains('\\') && !sessionId.contains('\u0000')) {
            "非法的轨迹会话 ID (禁止路径分隔符): $sessionId"
        }
        val rootCanon = trajectoriesRoot.canonicalFile
        val targetCanon = File(rootCanon, sessionId).canonicalFile
        require(targetCanon.parentFile == rootCanon) {
            "非法的轨迹目录越界: $sessionId"
        }
    }

    private fun sessionDir(sessionId: String): File {
        validateSessionId(sessionId)
        return File(trajectoriesRoot, sessionId)
    }

    private fun deleteFileInsideSession(sessionRootPath: java.nio.file.Path, rawPath: String) {
        if (rawPath.isBlank()) return
        val file = File(rawPath)
        if (!file.exists() || !file.isFile) return
        val canonPath = file.canonicalFile.toPath()
        if (canonPath.startsWith(sessionRootPath)) {
            file.delete()
        }
    }

    private fun saveJpeg(bitmap: Bitmap, target: File) {
        FileOutputStream(target).use { out ->
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 88, out)) {
                throw IllegalStateException("轨迹截图压缩写入失败: ${target.absolutePath}")
            }
        }
    }
}
