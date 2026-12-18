package com.gameagent.assistant.core.memory

import kotlin.math.ln

/**
 * 统一隐私脱敏与安检引擎（供应用记忆写入与攻略包导出共享）。
 */
object PrivacySanitizer {

    enum class PrivacyCategory(val displayName: String, val isCredential: Boolean) {
        PHONE_NUMBER("手机号", isCredential = false),
        ID_CARD("身份证号", isCredential = false),
        EMAIL("电子邮箱", isCredential = false),
        BANK_CARD("银行卡号", isCredential = true),
        AMOUNT_OR_BALANCE("交易金额或余额", isCredential = false),
        API_KEY("接口密钥或访问令牌", isCredential = true),
        PASSWORD("密码或口令", isCredential = true),
        VERIFICATION_CODE("验证码", isCredential = true),
        CHAT_CONTENT("聊天正文", isCredential = false),
        SHIPPING_ADDRESS("收货地址", isCredential = false),
        REAL_NAME("联系人真实姓名", isCredential = false);

        val placeholder: String
            get() = "[已脱敏:$displayName]"
    }

    data class PrivacyFinding(
        val fileName: String,
        val lineNumber: Int,
        val category: PrivacyCategory,
        val matchedSnippet: String,
        val reason: String
    )

    data class MemorySanitizeResult(
        val sanitizedText: String,
        val rejected: Boolean,
        val findings: List<PrivacyFinding>,
        val rejectReason: String? = null
    )

    private data class SpanFinding(
        val start: Int,
        val endExclusive: Int,
        val category: PrivacyCategory,
        val snippet: String,
        val reason: String
    )

    // 1. 中国大陆及国际手机号（支持 138-1234-5678、138 1234 5678 等常见分段格式）
    private val CN_PHONE_REGEX = Regex("""(?<!\d)(?:\+?86[- ]?)?1[3-9]\d[- ]?\d{4}[- ]?\d{4}(?!\d)""")
    private val INTL_PHONE_REGEX = Regex("""(?<!\d)\+[1-9]\d{0,2}(?:[- ]?\d{2,4}){2,4}(?!\d)""")

    // 2. 18 位身份证号（严格校验出生世纪/月份/日期范围）
    private val ID_CARD_REGEX = Regex(
        """(?<![0-9A-Za-z])[1-9]\d{5}(?:18|19|20)\d{2}(?:0[1-9]|1[0-2])(?:0[1-9]|[12]\d|3[01])\d{3}[0-9Xx](?![0-9A-Za-z])"""
    )

    // 3. 电子邮箱
    private val EMAIL_REGEX = Regex("""[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}""")

    // 4. 16~19 位银行卡号候选（支持空格或连字符分组）
    private val BANK_CARD_CANDIDATE_REGEX = Regex("""(?<!\d)(?:\d[ -]?){15,18}\d(?!\d)""")
    private val BANK_CARD_CONTEXT_REGEX = Regex(
        """(卡号|银行卡|储蓄卡|借记卡|信用卡|银行账号|卡尾号|card|pan|bank\s*card|account)""",
        RegexOption.IGNORE_CASE
    )

    // 5. 交易余额 / 订单金额（完整匹配千分位与4位以上无逗号金额）
    private val AMOUNT_CONTEXT_REGEX = Regex(
        """(?:可用余额|账户余额|余额|总资产|订单金额|交易金额|支付金额|实付|应付|金额|转账金额|存款|balance|amount)\s*[:：=]?\s*[¥￥$]?\s*(?:(?:\d{1,3}(?:,\d{3})+)|\d+)(?:\.\d{1,2})?(?:\s*元)?|(?<![0-9A-Za-z])[¥￥$]\s*(?:(?:\d{1,3}(?:,\d{3})+)|\d+)(?:\.\d{1,2})?|(?:(?:\d{1,3}(?:,\d{3})+)|\d+)\.\d{2}\s*元""",
        RegexOption.IGNORE_CASE
    )

    // 6. API Key / Bearer / 高熵长 Token
    private val API_KEY_PREFIX_REGEX = Regex(
        """(?:sk-(?:proj-|ant-|live-|test-)?[A-Za-z0-9_-]{16,}|AIza[0-9A-Za-z_-]{20,}|ghp_[A-Za-z0-9]{20,}|AKIA[0-9A-Z]{16}|xox[baprs]-[A-Za-z0-9-]{12,}|Bearer\s+[A-Za-z0-9._~+/-]{12,})"""
    )
    private val TOKEN_CANDIDATE_REGEX = Regex("""(?<![A-Za-z0-9._~+/-])[A-Za-z0-9_~+/-]{28,}(?![A-Za-z0-9._~+/-])""")

    // 7. 密码字段（支持 密码: xxx、密码是 xxx、密码为 xxx、密码 xxx 及 JSON 键）
    private val PASSWORD_REGEX = Regex(
        """(?:支付密码|登录密码|交易密码|解锁密码|密码|口令|password|passwd|pwd)["']?\s*(?:[:：=\s]+|[:：=\s]*[是为]\s*)["']?[^\s"'，。；,;]{3,}["']?""",
        RegexOption.IGNORE_CASE
    )

    // 8. 4~8 位短信 / 邮箱验证码
    private val OTP_REGEX = Regex(
        """(?:短信验证码|邮箱验证码|动态验证码|动态密码|验证码|校验码|动态码|verification\s*code|auth\s*code|otp)\s*[:：=\s是为]*([A-Za-z0-9]{4,8})(?![A-Za-z0-9])""",
        RegexOption.IGNORE_CASE
    )

    // 9. 收货地址 / 聊天正文 / 联系人真实姓名
    private val SHIPPING_ADDRESS_REGEX = Regex(
        """(?:收货地址|寄送地址|收件地址|配送地址|详细地址|shipping\s*address)\s*[:：]?\s*(?:(?!收件人|联系人|真实姓名|手机|电话)[^\n，。；,;]){4,}|(?:北京市|上海市|天津市|重庆市|[\u4e00-\u9fa5]{2,5}省)?[\u4e00-\u9fa5]{2,6}(?:市|区|县)[\u4e00-\u9fa50-9]{2,12}(?:路|街|道|巷|弄|村)[\u4e00-\u9fa50-9\-]*(?:号|栋|幢|单元|室)[^\s，。；,;]*""",
        RegexOption.IGNORE_CASE
    )
    private val CHAT_CONTENT_REGEX = Regex(
        """(?:聊天记录|聊天正文|对话原文|私信内容|微信消息|发送给[\u4e00-\u9fa5A-Za-z0-9_]{1,12}的消息)\s*[:：]\s*[^\n]{2,}""",
        RegexOption.IGNORE_CASE
    )
    private val REAL_NAME_REGEX = Regex(
        """(?:真实姓名|收件人|联系人|开户名|持卡人|户名)\s*[:：]\s*[\u4e00-\u9fa5A-Za-z·]{2,20}""",
        RegexOption.IGNORE_CASE
    )

    /**
     * 逐行扫描文件或文本中的敏感隐私命中项（供攻略包导出安检复用）。
     */
    fun scanFindings(fileName: String, content: String): List<PrivacyFinding> {
        if (content.isEmpty()) return emptyList()
        val findings = mutableListOf<PrivacyFinding>()
        val lines = content.split('\n')
        lines.forEachIndexed { idx, rawLine ->
            val lineNumber = idx + 1
            val line = rawLine.trimEnd('\r')
            if (line.isBlank()) return@forEachIndexed
            val spans = detectLineSpans(line)
            spans.forEach { span ->
                findings += PrivacyFinding(
                    fileName = fileName,
                    lineNumber = lineNumber,
                    category = span.category,
                    matchedSnippet = span.snippet,
                    reason = span.reason
                )
            }
        }
        return findings
    }

    /**
     * 记忆写入前的脱敏与凭据拒收关卡（写入前校验）。
     */
    fun sanitizeForMemory(text: String, fileName: String = "memory_entry"): MemorySanitizeResult {
        if (text.isBlank()) {
            return MemorySanitizeResult(
                sanitizedText = "",
                rejected = false,
                findings = emptyList()
            )
        }
        val allFindings = mutableListOf<PrivacyFinding>()
        val outputLines = mutableListOf<String>()
        val lines = text.split('\n')
        lines.forEachIndexed { idx, rawLine ->
            val lineNumber = idx + 1
            val line = rawLine.trimEnd('\r')
            val spans = detectLineSpans(line)
            spans.forEach { span ->
                allFindings += PrivacyFinding(
                    fileName = fileName,
                    lineNumber = lineNumber,
                    category = span.category,
                    matchedSnippet = span.snippet,
                    reason = span.reason
                )
            }
            outputLines += applyReplacements(line, spans)
        }
        val redactedText = outputLines.joinToString("\n").trim()
        val credentialHits = allFindings.filter { it.category.isCredential }
        val rejected = credentialHits.isNotEmpty()
        val rejectReason = if (rejected) {
            val cats = credentialHits.map { it.category.displayName }.distinct().joinToString("、")
            "检测到高敏凭据（$cats），已拒绝写入本地记忆"
        } else {
            null
        }
        return MemorySanitizeResult(
            sanitizedText = redactedText,
            rejected = rejected,
            findings = allFindings,
            rejectReason = rejectReason
        )
    }

    fun isValidLuhn(digitsOnly: String): Boolean {
        if (digitsOnly.length !in 16..19 || !digitsOnly.all { it.isDigit() }) {
            return false
        }
        var sum = 0
        var doubleDigit = false
        for (i in digitsOnly.length - 1 downTo 0) {
            var digit = digitsOnly[i] - '0'
            if (doubleDigit) {
                digit *= 2
                if (digit > 9) digit -= 9
            }
            sum += digit
            doubleDigit = !doubleDigit
        }
        return sum % 10 == 0
    }

    private fun detectLineSpans(line: String): List<SpanFinding> {
        val rawSpans = mutableListOf<SpanFinding>()

        // 高优先级凭据与密钥
        API_KEY_PREFIX_REGEX.findAll(line).forEach { m ->
            rawSpans += SpanFinding(
                start = m.range.first,
                endExclusive = m.range.last + 1,
                category = PrivacyCategory.API_KEY,
                snippet = m.value,
                reason = "命中 API Key 或 Bearer Token 格式"
            )
        }
        TOKEN_CANDIDATE_REGEX.findAll(line).forEach { m ->
            val token = m.value
            if (looksLikeHighEntropySecretToken(token)) {
                rawSpans += SpanFinding(
                    start = m.range.first,
                    endExclusive = m.range.last + 1,
                    category = PrivacyCategory.API_KEY,
                    snippet = token,
                    reason = "命中高熵长访问令牌特征"
                )
            }
        }
        PASSWORD_REGEX.findAll(line).forEach { m ->
            rawSpans += SpanFinding(
                start = m.range.first,
                endExclusive = m.range.last + 1,
                category = PrivacyCategory.PASSWORD,
                snippet = m.value,
                reason = "命中密码或口令字段"
            )
        }
        OTP_REGEX.findAll(line).forEach { m ->
            rawSpans += SpanFinding(
                start = m.range.first,
                endExclusive = m.range.last + 1,
                category = PrivacyCategory.VERIFICATION_CODE,
                snippet = m.value,
                reason = "命中短信或邮箱验证码"
            )
        }

        // 18 位身份证号（先于手机号和数字检测，避免片段被拆分误报）
        ID_CARD_REGEX.findAll(line).forEach { m ->
            rawSpans += SpanFinding(
                start = m.range.first,
                endExclusive = m.range.last + 1,
                category = PrivacyCategory.ID_CARD,
                snippet = m.value,
                reason = "命中 18 位身份证号格式"
            )
        }

        // 16~19 位银行卡号（Luhn 校验或卡号上下文）
        val lineHasCardContext = BANK_CARD_CONTEXT_REGEX.containsMatchIn(line)
        BANK_CARD_CANDIDATE_REGEX.findAll(line).forEach { m ->
            val digits = m.value.filter { it.isDigit() }
            if (digits.length in 16..19 && (isValidLuhn(digits) || lineHasCardContext)) {
                rawSpans += SpanFinding(
                    start = m.range.first,
                    endExclusive = m.range.last + 1,
                    category = PrivacyCategory.BANK_CARD,
                    snippet = m.value,
                    reason = if (isValidLuhn(digits)) {
                        "命中银行卡号（通过 Luhn 校验）"
                    } else {
                        "命中银行卡号上下文特征"
                    }
                )
            }
        }

        // 邮箱
        EMAIL_REGEX.findAll(line).forEach { m ->
            rawSpans += SpanFinding(
                start = m.range.first,
                endExclusive = m.range.last + 1,
                category = PrivacyCategory.EMAIL,
                snippet = m.value,
                reason = "命中电子邮箱地址"
            )
        }

        // 手机号（中国大陆 + 国际）
        CN_PHONE_REGEX.findAll(line).forEach { m ->
            rawSpans += SpanFinding(
                start = m.range.first,
                endExclusive = m.range.last + 1,
                category = PrivacyCategory.PHONE_NUMBER,
                snippet = m.value,
                reason = "命中中国大陆手机号"
            )
        }
        INTL_PHONE_REGEX.findAll(line).forEach { m ->
            val digits = m.value.filter { it.isDigit() }
            if (digits.length in 7..15) {
                rawSpans += SpanFinding(
                    start = m.range.first,
                    endExclusive = m.range.last + 1,
                    category = PrivacyCategory.PHONE_NUMBER,
                    snippet = m.value,
                    reason = "命中国际手机号"
                )
            }
        }

        // 金额 / 余额
        AMOUNT_CONTEXT_REGEX.findAll(line).forEach { m ->
            rawSpans += SpanFinding(
                start = m.range.first,
                endExclusive = m.range.last + 1,
                category = PrivacyCategory.AMOUNT_OR_BALANCE,
                snippet = m.value,
                reason = "命中交易金额或账户余额"
            )
        }

        // 聊天正文 / 收货地址 / 联系人真实姓名
        CHAT_CONTENT_REGEX.findAll(line).forEach { m ->
            rawSpans += SpanFinding(
                start = m.range.first,
                endExclusive = m.range.last + 1,
                category = PrivacyCategory.CHAT_CONTENT,
                snippet = m.value,
                reason = "命中聊天记录正文"
            )
        }
        SHIPPING_ADDRESS_REGEX.findAll(line).forEach { m ->
            rawSpans += SpanFinding(
                start = m.range.first,
                endExclusive = m.range.last + 1,
                category = PrivacyCategory.SHIPPING_ADDRESS,
                snippet = m.value,
                reason = "命中收货或详细地址"
            )
        }
        REAL_NAME_REGEX.findAll(line).forEach { m ->
            rawSpans += SpanFinding(
                start = m.range.first,
                endExclusive = m.range.last + 1,
                category = PrivacyCategory.REAL_NAME,
                snippet = m.value,
                reason = "命中联系人真实姓名"
            )
        }

        return mergeNonOverlappingSpans(rawSpans)
    }

    private fun mergeNonOverlappingSpans(spans: List<SpanFinding>): List<SpanFinding> {
        if (spans.isEmpty()) return emptyList()
        val sorted = spans.sortedWith(
            compareBy<SpanFinding> { it.start }
                .thenByDescending { if (it.category.isCredential) 1 else 0 }
                .thenByDescending { it.endExclusive - it.start }
        )
        val merged = mutableListOf<SpanFinding>()
        for (candidate in sorted) {
            val prev = merged.lastOrNull()
            if (prev == null || candidate.start >= prev.endExclusive) {
                merged += candidate
            }
        }
        return merged
    }

    private fun applyReplacements(line: String, spans: List<SpanFinding>): String {
        if (spans.isEmpty()) return line
        val sb = StringBuilder(line.length)
        var cursor = 0
        for (span in spans) {
            if (span.start < cursor) continue
            sb.append(line, cursor, span.start)
            sb.append(span.category.placeholder)
            cursor = span.endExclusive
        }
        if (cursor < line.length) {
            sb.append(line, cursor, line.length)
        }
        return sb.toString()
    }

    private fun looksLikeHighEntropySecretToken(token: String): Boolean {
        if (token.length < 28) return false
        // 排除普通全小写/下划线操作代号，如 daily_claim_reward_workflow_step
        if (token.all { it.isLowerCase() || it == '_' || it == '-' }) return false
        val hasLower = token.any { it.isLowerCase() }
        val hasUpper = token.any { it.isUpperCase() }
        val hasDigit = token.any { it.isDigit() }
        val classCount = listOf(hasLower, hasUpper, hasDigit).count { it }
        if (classCount < 2) return false
        if (!(hasDigit && (hasUpper || hasLower))) return false
        return shannonEntropy(token) >= 3.5
    }

    private fun shannonEntropy(text: String): Double {
        if (text.isEmpty()) return 0.0
        val counts = HashMap<Char, Int>()
        for (ch in text) {
            counts[ch] = (counts[ch] ?: 0) + 1
        }
        val len = text.length.toDouble()
        var entropy = 0.0
        for (count in counts.values) {
            val p = count / len
            entropy -= p * (ln(p) / ln(2.0))
        }
        return entropy
    }
}
