package com.gameagent.assistant.core.memory

/**
 * 敏感应用黑名单（默认静默跳过记忆读写）：
 * 默认内置银行金融、支付宝/微信支付页/云闪付、系统安全设置与主流密码管理器包名或特征，
 * 持久化在 AppConfig / AppConfigStore 中，用户可在设置页自由增删。
 */
object SensitiveAppBlacklist {

    val BUILT_IN_DISPLAY_NAMES: Map<String, String> = linkedMapOf(
        "com.eg.android.AlipayGphone" to "支付宝",
        "com.unionpay" to "云闪付",
        "com.tencent.mm/.plugin.wallet" to "微信支付钱包页",
        "com.tencent.mm/.plugin.remittance" to "微信转账页",
        "com.tencent.mm/.plugin.luckymoney" to "微信红包页",
        "com.tencent.mm/.plugin.offline" to "微信付款码页",
        "com.icbc" to "中国工商银行",
        "com.chinamworld.main" to "中国建设银行",
        "com.android.bankabc" to "中国农业银行",
        "com.chinamworld.bocmbci" to "中国银行",
        "cmb.pb" to "招商银行",
        "com.bankcomm.Bankcomm" to "交通银行",
        "com.pingan.paces.ccms" to "平安口袋银行",
        "com.android.settings" to "系统设置与安全页",
        "com.miui.securitycenter" to "小米安全中心",
        "com.huawei.systemmanager" to "华为手机管家",
        "com.coloros.safecenter" to "OPPO 安全中心",
        "com.vivo.permissionmanager" to "vivo 权限与安全管理",
        "com.x8bit.bitwarden" to "Bitwarden 密码管理器",
        "com.agilebits.onepassword" to "1Password 密码管理器",
        "com.onepassword.android" to "1Password 密码管理器",
        "keepass2android.keepass2android" to "KeePass2Android 密码库",
        "org.keepassdx.free" to "KeePassDX 密码库",
        "com.lastpass.lpandroid" to "LastPass 密码管理器",
        "*bank*" to "包名含 bank 的金融类应用",
        "*wallet*" to "包名含 wallet 的钱包类应用",
        "*password*" to "包名含 password 的密码类应用",
        "*authenticator*" to "包名含 authenticator 的验证器应用",
        "*keepass*" to "包名含 keepass 的密码库应用"
    )

    val DEFAULT_RULES: List<String> = BUILT_IN_DISPLAY_NAMES.keys.toList()

    fun normalizeRules(rawRules: List<String>): List<String> {
        val seen = LinkedHashSet<String>()
        for (raw in rawRules) {
            val clean = raw.trim()
            if (clean.isNotEmpty()) {
                seen += clean
            }
        }
        return seen.toList()
    }

    fun isSensitive(
        packageName: String,
        activityName: String = "",
        rules: List<String> = DEFAULT_RULES
    ): Boolean {
        val pkg = packageName.trim()
        if (pkg.isEmpty()) return false
        val act = activityName.trim()

        for (rawRule in rules) {
            val rule = rawRule.trim()
            if (rule.isEmpty()) continue
            if (matchesRule(pkg, act, rule)) {
                return true
            }
        }
        return false
    }

    fun formatRuleForDisplay(rule: String): String {
        val trimmed = rule.trim()
        val label = BUILT_IN_DISPLAY_NAMES[trimmed]
        return if (label != null) "$label ($trimmed)" else trimmed
    }

    private fun matchesRule(pkg: String, act: String, rule: String): Boolean {
        val lowerPkg = pkg.lowercase()
        val lowerAct = act.lowercase()
        val lowerRule = rule.lowercase()

        // 格式 1: pkg/activityPrefix，例如 com.tencent.mm/.plugin.wallet
        val slashIdx = lowerRule.indexOf('/')
        if (slashIdx > 0) {
            val rulePkg = lowerRule.substring(0, slashIdx).trim()
            val ruleAct = lowerRule.substring(slashIdx + 1).trim()
            val pkgMatches = lowerPkg == rulePkg || lowerPkg.startsWith("$rulePkg.")
            if (!pkgMatches || ruleAct.isEmpty()) return false
            return lowerAct.contains(ruleAct)
        }

        // 格式 2: 通配符规则，例如 *bank* 或 com.bank.*
        if (lowerRule.contains('*')) {
            val regexPattern = buildString {
                append('^')
                for (ch in lowerRule) {
                    if (ch == '*') {
                        append(".*")
                    } else {
                        append(Regex.escape(ch.toString()))
                    }
                }
                append('$')
            }
            val regex = Regex(regexPattern)
            return regex.matches(lowerPkg) || (lowerAct.isNotEmpty() && regex.matches(lowerAct))
        }

        // 格式 3: 不含点号的纯关键词特征，匹配包名子串
        if (!lowerRule.contains('.')) {
            return lowerPkg.contains(lowerRule)
        }

        // 格式 4: 完整包名或包名前缀
        return lowerPkg == lowerRule || lowerPkg.startsWith("$lowerRule.")
    }
}
