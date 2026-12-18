package com.gameagent.assistant.core.memory

import android.content.SharedPreferences
import com.gameagent.assistant.core.config.AppConfig
import com.gameagent.assistant.core.config.AppConfigStore
import com.gameagent.assistant.core.memory.PrivacySanitizer.PrivacyCategory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PrivacySanitizerAndBlacklistTest {

    @Test
    fun scanFindings_detectsAllPrivacyCategoriesWithExactFileNameAndLineNumbers() {
        val sampleContent = """
            第1行：正常操作点击右上角邮箱图标
            第2行：联系手机 13812345678 或国际号码 +1-415-555-0199
            第3行：身份证号 11010119900307123X
            第4行：绑定邮箱 user.test+vip@example.com
            第5行：银行卡号 6222021234567890128 实付金额 ¥199.50 元
            第6行：密钥 ${"sk-"}AbCdEfGhIjKlMnOpQrStUvWxYz123456 和 ${"AIza"}SyDummyKeyValue1234567890123
            第7行：Authorization: Bearer ${"eyJ"}hbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.payload.sig
            第8行：登录密码: MyPass@2026 短信验证码 492817
            第9行：收货地址：北京市朝阳区建国路88号1栋302室 收件人：张三
            第10行：聊天记录：今天晚上八点一起开黑
        """.trimIndent()

        val findings = PrivacySanitizer.scanFindings("playbooks/test_doc.md", sampleContent)
        assertTrue(findings.all { it.fileName == "playbooks/test_doc.md" })

        val categoriesFound = findings.map { it.category }.toSet()
        assertTrue(PrivacyCategory.PHONE_NUMBER in categoriesFound)
        assertTrue(PrivacyCategory.ID_CARD in categoriesFound)
        assertTrue(PrivacyCategory.EMAIL in categoriesFound)
        assertTrue(PrivacyCategory.BANK_CARD in categoriesFound)
        assertTrue(PrivacyCategory.AMOUNT_OR_BALANCE in categoriesFound)
        assertTrue(PrivacyCategory.API_KEY in categoriesFound)
        assertTrue(PrivacyCategory.PASSWORD in categoriesFound)
        assertTrue(PrivacyCategory.VERIFICATION_CODE in categoriesFound)
        assertTrue(PrivacyCategory.SHIPPING_ADDRESS in categoriesFound)
        assertTrue(PrivacyCategory.REAL_NAME in categoriesFound)
        assertTrue(PrivacyCategory.CHAT_CONTENT in categoriesFound)

        assertEquals(listOf(2, 2), findings.filter { it.category == PrivacyCategory.PHONE_NUMBER }.map { it.lineNumber })
        assertEquals(listOf(3), findings.filter { it.category == PrivacyCategory.ID_CARD }.map { it.lineNumber })
        assertEquals(listOf(4), findings.filter { it.category == PrivacyCategory.EMAIL }.map { it.lineNumber })
        assertEquals(listOf(5), findings.filter { it.category == PrivacyCategory.BANK_CARD }.map { it.lineNumber })
        assertEquals(listOf(8), findings.filter { it.category == PrivacyCategory.PASSWORD }.map { it.lineNumber })
        assertEquals(listOf(8), findings.filter { it.category == PrivacyCategory.VERIFICATION_CODE }.map { it.lineNumber })
        assertEquals(listOf(10), findings.filter { it.category == PrivacyCategory.CHAT_CONTENT }.map { it.lineNumber })
    }

    @Test
    fun luhnCheck_validatesRealCardNumbersAndRejectsInvalidWithoutContext() {
        assertTrue(PrivacySanitizer.isValidLuhn("6222021234567890128"))
        assertFalse(PrivacySanitizer.isValidLuhn("6222021234567890123"))

        // 16位纯数字无卡号上下文且不满足 Luhn，不应误报银行卡
        val nonCardFindings = PrivacySanitizer.scanFindings("tips.md", "版本号时间戳 2026122212345679")
        assertTrue(nonCardFindings.none { it.category == PrivacyCategory.BANK_CARD })

        // 有卡号上下文特征时即使非 Luhn 也拦截
        val contextCardFindings = PrivacySanitizer.scanFindings("tips.md", "银行卡号 6222021234567890123")
        assertTrue(contextCardFindings.any { it.category == PrivacyCategory.BANK_CARD })
    }

    @Test
    fun sanitizeForMemory_redactsGeneralPiiAndRejectsCredentialEntries() {
        val phoneResult = PrivacySanitizer.sanitizeForMemory("在弹窗点击确认后核对手机号 13900001111")
        assertFalse(phoneResult.rejected)
        assertFalse(phoneResult.sanitizedText.contains("13900001111"))
        assertTrue(phoneResult.sanitizedText.contains("[已脱敏:手机号]"))

        val syntheticApiKey = "${"sk-"}1234567890abcdefGHIJKLMN"
        val apiKeyResult = PrivacySanitizer.sanitizeForMemory("填入密钥 $syntheticApiKey")
        assertTrue(apiKeyResult.rejected)
        assertFalse(apiKeyResult.sanitizedText.contains(syntheticApiKey))

        val passwordResult = PrivacySanitizer.sanitizeForMemory("支付密码: abcd1234")
        assertTrue(passwordResult.rejected)
        assertFalse(passwordResult.sanitizedText.contains("abcd1234"))

        val otpResult = PrivacySanitizer.sanitizeForMemory("输入短信验证码 738291 后点击提交")
        assertTrue(otpResult.rejected)
        assertFalse(otpResult.sanitizedText.contains("738291"))

        val cleanGameStep = PrivacySanitizer.sanitizeForMemory("1. 点击主界面右上角信封图标；2. 点击一键领取每日邮件。")
        assertFalse(cleanGameStep.rejected)
        assertTrue(cleanGameStep.findings.isEmpty())
    }

    @Test
    fun privacySanitizer_catchesSegmentedPhonesUncommaAmountsAndColloquialPasswords() {
        // 1. 分段手机号：138-1234-5678、138 1234 5678、+86 138-1234-5678
        val phone1 = PrivacySanitizer.sanitizeForMemory("拨打 138-1234-5678 或 138 1234 5678 或 +86 138-1234-5678")
        assertEquals(3, phone1.findings.count { it.category == PrivacyCategory.PHONE_NUMBER })
        assertFalse(phone1.sanitizedText.contains("138-1234-5678"))
        assertFalse(phone1.sanitizedText.contains("138 1234 5678"))

        // 2. 无逗号 4 位以上余额/金额完整匹配，不截断前 3 位
        val amountRes = PrivacySanitizer.sanitizeForMemory("当前账户余额 12345.67 元，订单金额 98765")
        val amountFindings = amountRes.findings.filter { it.category == PrivacyCategory.AMOUNT_OR_BALANCE }
        assertEquals(2, amountFindings.size)
        assertTrue(amountFindings[0].matchedSnippet.contains("12345.67"))
        assertTrue(amountFindings[1].matchedSnippet.contains("98765"))
        assertFalse(amountRes.sanitizedText.contains("12345.67"))
        assertFalse(amountRes.sanitizedText.contains("45.67"))
        assertFalse(amountRes.sanitizedText.contains("98765"))

        // 3. 口语化密码表达：密码是/密码为/密码 + 空格，同时不误伤普通 UI 文案
        listOf("密码是 123456", "密码为 abc123", "密码 123456").forEach { sample ->
            val pwdRes = PrivacySanitizer.sanitizeForMemory(sample)
            assertTrue("Should reject colloquial password: $sample", pwdRes.rejected)
            assertTrue(pwdRes.findings.any { it.category == PrivacyCategory.PASSWORD })
        }
        val uiProse = PrivacySanitizer.sanitizeForMemory("点击修改密码按钮打开设置页面")
        assertFalse(uiProse.rejected)
        assertTrue(uiProse.findings.isEmpty())
    }

    @Test
    fun sensitiveAppBlacklist_blocksDefaultFinancePaymentPasswordAndCustomRules() {
        assertTrue(SensitiveAppBlacklist.isSensitive("com.eg.android.AlipayGphone"))
        assertTrue(SensitiveAppBlacklist.isSensitive("com.icbc"))
        assertTrue(SensitiveAppBlacklist.isSensitive("com.unionpay"))
        assertTrue(SensitiveAppBlacklist.isSensitive("com.android.settings"))
        assertTrue(SensitiveAppBlacklist.isSensitive("com.x8bit.bitwarden"))
        assertTrue(SensitiveAppBlacklist.isSensitive("com.custom.mybank.app"))
        assertTrue(
            SensitiveAppBlacklist.isSensitive(
                packageName = "com.tencent.mm",
                activityName = "com.tencent.mm.plugin.wallet.balance.ui.WalletBalanceManagerUI"
            )
        )

        // 普通微信聊天或常规手游不应被默认敏感黑名单误杀
        assertFalse(
            SensitiveAppBlacklist.isSensitive(
                packageName = "com.tencent.mm",
                activityName = "com.tencent.mm.ui.LauncherUI"
            )
        )
        assertFalse(SensitiveAppBlacklist.isSensitive("com.miHoYo.GenshinImpact"))

        // 支持用户移除默认规则或新增自定义规则
        val customRules = SensitiveAppBlacklist.DEFAULT_RULES - "com.android.settings" + "com.example.secret"
        assertFalse(SensitiveAppBlacklist.isSensitive("com.android.settings", rules = customRules))
        assertTrue(SensitiveAppBlacklist.isSensitive("com.example.secret", rules = customRules))
    }

    @Test
    fun appConfigStore_persistsCustomAndEmptySensitiveAppBlacklist() {
        val prefs = InMemoryPrefs()
        val store = AppConfigStore(prefs)

        // 默认配置包含内置敏感黑名单
        assertEquals(SensitiveAppBlacklist.DEFAULT_RULES, store.load().sensitiveAppBlacklist)

        // 增删持久化
        val custom = listOf("com.example.custombank", "com.eg.android.AlipayGphone")
        store.saveSensitiveAppBlacklist(custom)
        assertEquals(custom, store.load().sensitiveAppBlacklist)

        // 显式清空不应被默认值静默覆盖
        store.saveSensitiveAppBlacklist(emptyList())
        assertTrue(store.load().sensitiveAppBlacklist.isEmpty())

        // 完整 save/load 往返一致
        val fullCfg = AppConfig(sensitiveAppBlacklist = custom)
        store.save(fullCfg)
        assertEquals(custom, store.load().sensitiveAppBlacklist)
    }

    private class InMemoryPrefs : SharedPreferences {
        private val map = linkedMapOf<String, Any?>()
        override fun getAll(): MutableMap<String, *> = map.toMutableMap()
        override fun getString(key: String, defValue: String?): String? = map[key] as? String ?: defValue
        override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String, defValue: Int): Int = map[key] as? Int ?: defValue
        override fun getLong(key: String, defValue: Long): Long = map[key] as? Long ?: defValue
        override fun getFloat(key: String, defValue: Float): Float = map[key] as? Float ?: defValue
        override fun getBoolean(key: String, defValue: Boolean): Boolean = map[key] as? Boolean ?: defValue
        override fun contains(key: String): Boolean = map.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = linkedMapOf<String, Any?>()
            private var clearAll = false
            override fun putString(key: String, value: String?) = apply { pending[key] = value }
            override fun putStringSet(key: String, values: MutableSet<String>?) = apply { pending[key] = values }
            override fun putInt(key: String, value: Int) = apply { pending[key] = value }
            override fun putLong(key: String, value: Long) = apply { pending[key] = value }
            override fun putFloat(key: String, value: Float) = apply { pending[key] = value }
            override fun putBoolean(key: String, value: Boolean) = apply { pending[key] = value }
            override fun remove(key: String) = apply { pending[key] = null }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                if (clearAll) map.clear()
                for ((k, v) in pending) {
                    if (v == null) map.remove(k) else map[k] = v
                }
            }
        }
    }
}
