package com.gameagent.assistant.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RichTooltip
import androidx.compose.material3.Text
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

/**
 * 精简通俗的配置说明文案条目。
 */
data class ConfigHelpHint(
    val key: String,
    val title: String,
    val summary: String
)

/**
 * 全应用所有模型与参数配置的帮助说明（精简、大白话、长按弹出）。
 */
object ConfigHelpHints {
    val MAIN_MODEL_SECTION = ConfigHelpHint(
        key = "main_model_section",
        title = "主模型（规划与对话）",
        summary = "负责理解指令、任务规划、脚本维护与总结；支持图像输入时可统一处理看屏。"
    )
    val MAIN_BASE_URL = ConfigHelpHint(
        key = "main_base_url",
        title = "主模型接口地址",
        summary = "填写兼容接口地址（通常以 /v1 结尾），支持云端或本地/局域网服务。"
    )
    val MAIN_API_KEY = ConfigHelpHint(
        key = "main_api_key",
        title = "主模型密钥 (API Key)",
        summary = "调用主模型的访问密钥，仅加密保存于本机；本地或局域网服务可留空。"
    )
    val MAIN_MODEL_NAME = ConfigHelpHint(
        key = "main_model_name",
        title = "主模型名称",
        summary = "填写具体模型名称，如 gpt-4o、qwen-vl-max 或本地部署模型名。"
    )
    val MAIN_SUPPORTS_VISION = ConfigHelpHint(
        key = "main_supports_vision",
        title = "主模型图像输入能力",
        summary = "支持看图的多模态模型请开启；纯文本模型请关闭并启用下方独立视觉模型。"
    )
    val VISION_MODEL_SECTION = ConfigHelpHint(
        key = "vision_model_section",
        title = "独立视觉模型（视觉协同）",
        summary = "开启后所有看屏与局部精定位均独占路由至此模型，主模型专注规划与维护。"
    )
    val VISION_BASE_URL = ConfigHelpHint(
        key = "vision_base_url",
        title = "独立视觉模型接口地址",
        summary = "填写视觉模型服务地址（通常以 /v1 结尾），支持云端或本地/局域网服务。"
    )
    val VISION_API_KEY = ConfigHelpHint(
        key = "vision_api_key",
        title = "独立视觉模型密钥",
        summary = "调用独立视觉模型的访问密钥，加密保存于本机；本地或局域网服务可留空。"
    )
    val VISION_MODEL_NAME = ConfigHelpHint(
        key = "vision_model_name",
        title = "独立视觉模型名称",
        summary = "填写视觉模型名称，如 Qwen2.5-VL-7B、UI-TARS-7B 或 GLM-4V-Flash。"
    )
    val VISION_SUPPORTS_VISION = ConfigHelpHint(
        key = "vision_supports_vision",
        title = "独立视觉模型图像输入能力",
        summary = "测试连接时将自动探测；仅确认支持图像输入后才可参与看屏与定位。"
    )
    val ASR_ENGINE_SECTION = ConfigHelpHint(
        key = "asr_engine_section",
        title = "语音识别引擎 (ASR)",
        summary = "将语音转为文字指令；云端接口识别率高，本地离线语音无需联网即可使用。"
    )
    val DASHSCOPE_WS_ENDPOINT = ConfigHelpHint(
        key = "dashscope_ws_endpoint",
        title = "阿里云语音实时地址",
        summary = "百炼 FunASR 实时语音接口地址，默认即可，用代理时可自行修改。"
    )
    val DASHSCOPE_API_KEY = ConfigHelpHint(
        key = "dashscope_api_key",
        title = "阿里云语音密钥",
        summary = "在阿里云百炼控制台申请的 API Key，用于实时语音转文字。"
    )
    val DASHSCOPE_MODEL = ConfigHelpHint(
        key = "dashscope_model",
        title = "阿里云语音模型",
        summary = "实时转写模型代号，默认 paraformer-realtime-v2 即可。"
    )
    val WHISPER_ENDPOINT = ConfigHelpHint(
        key = "whisper_endpoint",
        title = "Whisper 接口地址",
        summary = "兼容 OpenAI 的语音转文字网址，说完一句自动上传转成文字。"
    )
    val WHISPER_API_KEY = ConfigHelpHint(
        key = "whisper_api_key",
        title = "Whisper 接口密钥",
        summary = "调用 Whisper 兼容语音服务的通行证，加密存在本机。"
    )
    val WHISPER_MODEL = ConfigHelpHint(
        key = "whisper_model",
        title = "Whisper 模型名称",
        summary = "语音转文字模型代号，如 whisper-1 或 FunAudioLLM/SenseVoiceSmall。"
    )
    val AEC_SWITCH = ConfigHelpHint(
        key = "aec_switch",
        title = "回声消除 (AEC)",
        summary = "外放游戏声音时打开，防止录进游戏声误触发；戴耳机或静音时关掉收音更清。"
    )
    val VAD_THRESHOLD = ConfigHelpHint(
        key = "vad_threshold",
        title = "人声灵敏度阈值",
        summary = "决定多大声音算“开始说话”。环境吵易误触就调高，小声听不见就调低。"
    )
    val VAD_SILENCE_MS = ConfigHelpHint(
        key = "vad_silence_ms",
        title = "静音断句时长",
        summary = "说完停顿多久就发给 AI。语速慢易被截断就调长，想反应更快就调短。"
    )
    val KILL_SWITCH_MODE = ConfigHelpHint(
        key = "kill_switch_mode",
        title = "音量下键一键急停",
        summary = "最高优先级保命开关：AI 点错时按音量下键（长按或双击）立刻全停。"
    )
    val MODEL_DOWNLOAD_CHANNEL = ConfigHelpHint(
        key = "model_download_channel",
        title = "模型下载线路",
        summary = "默认自动优选（国内 ModelScope 主源优先，失败自动切 GitHub 备源）。"
    )
    val LOCAL_SILERO_VAD = ConfigHelpHint(
        key = "local_silero_vad",
        title = "Silero VAD（人声检测，必选）",
        summary = "判断你何时开口、何时说完，实现自动断句和随时插话打断 AI；已内置零联网可用。"
    )
    val LOCAL_SHERPA_ONNX = ConfigHelpHint(
        key = "local_sherpa_onnx",
        title = "Sherpa-ONNX（离线语音，可选）",
        summary = "手机端离线语音识别模型，无网络也可语音输入；仅用文字或云端语音时可不下载。"
    )
    val LOCAL_SHERPA_ARCH = ConfigHelpHint(
        key = "local_sherpa_arch",
        title = "离线语音架构类型",
        summary = "Zipformer 边说边出字（真流式）；Paraformer 说完整句一起出字，需与模型文件匹配。"
    )

    val VOICE_MODE = ConfigHelpHint(
        key = "voice_mode",
        title = "语音交互模式",
        summary = "默认纯文字不占麦克风；也可按住悬浮胶囊说话或持续监听自动断句。"
    )
    val BACKGROUND_SURVIVAL = ConfigHelpHint(
        key = "background_survival",
        title = "划掉后台卡片释放策略",
        summary = "默认关闭，划掉灵指卡片立即停服释内存；需长挂机时可开启。"
    )
    val TOUCH_PROFILE = ConfigHelpHint(
        key = "touch_profile",
        title = "全局拟人触控档位",
        summary = "标准档贴近真人手速；保守档随机抖动更大、节奏更稳健防风控。"
    )
    val DIAGNOSTIC_LOG = ConfigHelpHint(
        key = "diagnostic_log",
        title = "脱敏诊断日志",
        summary = "一键复制权限与运行摘要用于反馈问题，所有密钥均自动打码隐藏。"
    )
    val APP_MEMORY_SECTION = ConfigHelpHint(
        key = "app_memory_section",
        title = "应用操作记忆",
        summary = "灵指会自动记下各软件里走通的步骤与避坑经验，下次直接参考。"
    )
    val APP_MEMORY_TOGGLE = ConfigHelpHint(
        key = "app_memory_toggle",
        title = "单应用记忆开关",
        summary = "关闭后灵指不再记录该软件的新经验，也不会读取已存攻略与提示。"
    )
    val APP_MEMORY_OVERVIEW = ConfigHelpHint(
        key = "app_memory_overview",
        title = "界面布局常识",
        summary = "概括这个软件的常见画面布局与主要菜单位置，帮助快速认出界面。"
    )
    val APP_MEMORY_TIPS = ConfigHelpHint(
        key = "app_memory_tips",
        title = "避坑提示",
        summary = "操作该软件时容易踩坑的注意事项，灵指进入软件时会优先查看。"
    )
    val APP_MEMORY_PLAYBOOKS = ConfigHelpHint(
        key = "app_memory_playbooks",
        title = "已学操作攻略",
        summary = "按具体任务拆开记录的分步做法，只有用到对应任务时才按需翻看。"
    )
    val PLAYBOOK_PACKAGE_SHARING = ConfigHelpHint(
        key = "playbook_package_sharing",
        title = "导入 / 导出攻略包",
        summary = "把单个软件的操作经验打包分享，或导入他人攻略跳过摸索；导出前自动拦截隐私信息。"
    )
    val SENSITIVE_APP_BLACKLIST = ConfigHelpHint(
        key = "sensitive_app_blacklist",
        title = "敏感应用黑名单",
        summary = "名单内的银行、支付、密码管理等应用全程跳过记忆，绝不留存。"
    )
    val COMPACT_ACTION_PROTOCOL = ConfigHelpHint(
        key = "compact_action_protocol",
        title = "紧凑输出协议",
        summary = "精简单步动作输出字段以降低首字延迟与流量；若模型格式连续异常可随时关闭。"
    )
    val THEME_MODE = ConfigHelpHint(
        key = "theme_mode",
        title = "外观主题模式",
        summary = "可选跟随系统、浅色或深色模式，主界面与悬浮窗配色将实时保持一致。"
    )

    val ALL: List<ConfigHelpHint> = listOf(
        MAIN_MODEL_SECTION,
        MAIN_BASE_URL,
        MAIN_API_KEY,
        MAIN_MODEL_NAME,
        MAIN_SUPPORTS_VISION,
        VISION_MODEL_SECTION,
        VISION_BASE_URL,
        VISION_API_KEY,
        VISION_MODEL_NAME,
        VISION_SUPPORTS_VISION,
        ASR_ENGINE_SECTION,
        DASHSCOPE_WS_ENDPOINT,
        DASHSCOPE_API_KEY,
        DASHSCOPE_MODEL,
        WHISPER_ENDPOINT,
        WHISPER_API_KEY,
        WHISPER_MODEL,
        AEC_SWITCH,
        VAD_THRESHOLD,
        VAD_SILENCE_MS,
        KILL_SWITCH_MODE,
        MODEL_DOWNLOAD_CHANNEL,
        LOCAL_SILERO_VAD,
        LOCAL_SHERPA_ONNX,
        LOCAL_SHERPA_ARCH,
        VOICE_MODE,
        BACKGROUND_SURVIVAL,
        TOUCH_PROFILE,
        DIAGNOSTIC_LOG,
        APP_MEMORY_SECTION,
        APP_MEMORY_TOGGLE,
        APP_MEMORY_OVERVIEW,
        APP_MEMORY_TIPS,
        APP_MEMORY_PLAYBOOKS,
        PLAYBOOK_PACKAGE_SHARING,
        SENSITIVE_APP_BLACKLIST,
        COMPACT_ACTION_PROTOCOL,
        THEME_MODE
    )
}

/**
 * 配置旁边的圆形 "?" 帮助图标：长按（带触感震动）或轻点弹出精简通俗的说明气泡。
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
internal fun ConfigHelpIcon(
    hint: ConfigHelpHint,
    modifier: Modifier = Modifier
) {
    val tooltipState = rememberTooltipState(isPersistent = true)
    val scope = rememberCoroutineScope()
    val haptic = LocalHapticFeedback.current

    TooltipBox(
        positionProvider = TooltipDefaults.rememberRichTooltipPositionProvider(),
        tooltip = {
            RichTooltip(
                title = { Text(hint.title) }
            ) {
                Text(hint.summary)
            }
        },
        state = tooltipState,
        enableUserInput = false,
        modifier = modifier
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(28.dp)
                .clip(CircleShape)
                .combinedClickable(
                    onClickLabel = "查看说明：${hint.title}",
                    onLongClickLabel = "长按查看说明：${hint.title}",
                    onLongClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        scope.launch { tooltipState.show() }
                    },
                    onClick = {
                        scope.launch {
                            if (tooltipState.isVisible) {
                                tooltipState.dismiss()
                            } else {
                                tooltipState.show()
                            }
                        }
                    }
                )
                .semantics {
                    contentDescription = "帮助：${hint.title}，长按查看作用"
                }
        ) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(18.dp)
                    .border(
                        width = 1.2.dp,
                        color = MaterialTheme.colorScheme.outline,
                        shape = CircleShape
                    )
            ) {
                Text(
                    text = "?",
                    style = TextStyle(
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                )
            }
        }
    }
}

/**
 * 带右侧 "?" 帮助图标的配置标题行。
 */
@Composable
internal fun ConfigLabelWithHelp(
    text: String,
    hint: ConfigHelpHint,
    modifier: Modifier = Modifier,
    style: TextStyle = MaterialTheme.typography.labelMedium,
    color: androidx.compose.ui.graphics.Color = androidx.compose.ui.graphics.Color.Unspecified
) {
    Row(
        modifier = modifier.padding(vertical = 1.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Text(
            text = text,
            style = style,
            color = color,
            modifier = Modifier.weight(1f, fill = false)
        )
        ConfigHelpIcon(hint = hint)
    }
}
