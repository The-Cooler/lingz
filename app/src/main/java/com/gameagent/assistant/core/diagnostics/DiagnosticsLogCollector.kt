package com.gameagent.assistant.core.diagnostics

import com.gameagent.assistant.core.config.AppConfig
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class DiagnosticLogEntry(
    val timestampMs: Long,
    val level: String,
    val module: String,
    val message: String
)

/**
 * Thread-safe ring-buffered diagnostics collector (capacity = 200) that enforces
 * API-key / token redaction on BOTH ingestion and report export.
 */
class DiagnosticsLogCollector(
    private val maxCapacity: Int = DEFAULT_CAPACITY
) {
    init {
        require(maxCapacity > 0) { "DiagnosticsLogCollector maxCapacity must be > 0" }
    }

    private val lock = Any()
    private val entries = ArrayDeque<DiagnosticLogEntry>(maxCapacity)

    fun record(
        level: String,
        module: String,
        message: String,
        knownSecrets: Collection<String> = emptyList(),
        timestampMs: Long = System.currentTimeMillis()
    ) {
        val sanitizedMsg = sanitizeText(message, knownSecrets)
        val cleanLevel = level.trim().ifEmpty { "INFO" }
        val cleanModule = module.trim().ifEmpty { "App" }
        synchronized(lock) {
            if (entries.size >= maxCapacity) {
                entries.removeFirst()
            }
            entries.addLast(
                DiagnosticLogEntry(
                    timestampMs = timestampMs,
                    level = cleanLevel,
                    module = cleanModule,
                    message = sanitizedMsg
                )
            )
        }
    }

    fun info(module: String, message: String, knownSecrets: Collection<String> = emptyList()) {
        record("INFO", module, message, knownSecrets)
    }

    fun warn(module: String, message: String, knownSecrets: Collection<String> = emptyList()) {
        record("WARN", module, message, knownSecrets)
    }

    fun error(module: String, message: String, knownSecrets: Collection<String> = emptyList()) {
        record("ERROR", module, message, knownSecrets)
    }

    fun snapshotEntries(): List<DiagnosticLogEntry> = synchronized(lock) { entries.toList() }

    fun clear() {
        synchronized(lock) {
            entries.clear()
        }
    }

    fun buildSanitizedReport(
        appVersion: String,
        sdkInt: Int,
        deviceModel: String,
        permissionsSummary: String,
        config: AppConfig,
        recentLogs: List<DiagnosticLogEntry> = snapshotEntries()
    ): String {
        val knownSecrets = collectKnownSecrets(config)
        val timeFmt = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)

        val rawReport = buildString {
            appendLine("===== 灵指诊断日志（已自动脱敏）=====")
            appendLine("应用版本: $appVersion")
            appendLine("系统环境: Android API $sdkInt · 设备 $deviceModel")
            appendLine("权限状态: $permissionsSummary")
            appendLine("语音交互模式: ${config.voiceMode.displayName} (${config.asrProvider.displayName})")
            appendLine("外观主题: ${config.themeMode.displayName}")
            appendLine("触控档位: ${config.humanizedTouchProfile.displayName}")
            appendLine("急停方式: ${config.killSwitchTriggerMode.displayName}")
            appendLine("划掉后台保活: ${if (config.allowBackgroundAfterSwipeKill) "开启" else "关闭"}")
            appendLine(
                "主模型: url=${config.mainModel.baseUrl.ifBlank { "未填写" }}, " +
                    "model=${config.mainModel.model.ifBlank { "未填写" }}, " +
                    "key=${maskConfigKey(config.mainModel.apiKey)}, " +
                    "支持图像=${config.mainModel.supportsVision}"
            )
            appendLine(
                "独立视觉模型: 启用=${if (config.visionModelEnabled) "开启" else "关闭"}, " +
                    "url=${config.groundingModel.baseUrl.ifBlank { "未填写" }}, " +
                    "model=${config.groundingModel.model.ifBlank { "未填写" }}, " +
                    "key=${maskConfigKey(config.groundingModel.apiKey)}, " +
                    "支持图像=${config.groundingModel.supportsVision}"
            )
            appendLine(
                "紧凑输出协议: ${if (config.compactActionProtocolEnabled) "开启" else "关闭"}"
            )
            appendLine("阿里云语音密钥: ${maskConfigKey(config.dashscopeApiKey)}")
            appendLine("Whisper语音密钥: ${maskConfigKey(config.whisperApiKey)}")
            appendLine("--- 最近运行日志 (${recentLogs.size} 条) ---")
            if (recentLogs.isEmpty()) {
                appendLine("(暂无运行事件记录)")
            } else {
                for (entry in recentLogs) {
                    val ts = timeFmt.format(Date(entry.timestampMs))
                    val safeMsg = sanitizeText(entry.message, knownSecrets)
                    appendLine("[$ts] [${entry.level}] [${entry.module}] $safeMsg")
                }
            }
        }
        return sanitizeText(rawReport, knownSecrets)
    }

    companion object {
        const val DEFAULT_CAPACITY = 200

        val shared: DiagnosticsLogCollector = DiagnosticsLogCollector(DEFAULT_CAPACITY)

        private val BEARER_TOKEN_REGEX = Regex("""(?i)\bBearer\s+[A-Za-z0-9._\-+/=]{4,}""")
        private val SK_KEY_REGEX = Regex("""\bsk-[A-Za-z0-9_-]{6,}\b""")
        private val KEY_VALUE_SECRET_REGEX = Regex(
            """(?i)(["']?(?:api[_-]?key|access[_-]?token|secret[_-]?key|x-api-key)["']?\s*[:=]\s*["']?)([^\s"',}\]]+)"""
        )

        fun maskSecret(secret: String): String {
            val trimmed = secret.trim()
            if (trimmed.length < 10) return "***"
            return "${trimmed.take(3)}***${trimmed.takeLast(3)}"
        }

        private fun maskConfigKey(rawKey: String): String {
            val trimmed = rawKey.trim()
            return if (trimmed.isEmpty()) "未填写" else maskSecret(trimmed)
        }

        fun collectKnownSecrets(config: AppConfig): List<String> = listOf(
            config.mainModel.apiKey,
            config.groundingModel.apiKey,
            config.dashscopeApiKey,
            config.whisperApiKey
        )
            .flatMap { raw -> listOf(raw, raw.trim()) }
            .filter { it.isNotBlank() }
            .distinct()

        fun sanitizeText(
            raw: String,
            knownSecrets: Collection<String> = emptyList()
        ): String {
            if (raw.isEmpty()) return raw
            var sanitized = raw
            val sortedSecrets = knownSecrets
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
                .sortedByDescending { it.length }

            for (secret in sortedSecrets) {
                if (sanitized.contains(secret)) {
                    sanitized = sanitized.replace(secret, maskSecret(secret))
                }
            }

            sanitized = BEARER_TOKEN_REGEX.replace(sanitized, "Bearer ***")
            sanitized = SK_KEY_REGEX.replace(sanitized, "sk-***")
            sanitized = KEY_VALUE_SECRET_REGEX.replace(sanitized) { match ->
                val prefix = match.groupValues[1]
                val rawVal = match.groupValues[2]
                val masked = if (rawVal.contains("***")) rawVal else "***"
                "$prefix$masked"
            }
            return sanitized
        }
    }
}
