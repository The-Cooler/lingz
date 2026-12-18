package com.gameagent.assistant.core.assets

import kotlinx.serialization.Serializable

enum class ModelAssetGroup(
    val id: String,
    val displayName: String,
    val description: String,
    val isBundledInApk: Boolean
) {
    SILERO_VAD(
        id = "silero_vad",
        displayName = "语音断句 · Silero VAD v5",
        description = "判断何时开口和说完，支持自动断句与说话打断（已内置开箱即用）",
        isBundledInApk = true
    ),
    SHERPA_ONNX(
        id = "sherpa_onnx",
        displayName = "离线语音识别（Sherpa-ONNX）",
        description = "断网也能用的本地语音转文字，不花流量和接口费",
        isBundledInApk = false
    )
}

enum class DownloadChannel(val displayName: String) {
    AUTO_PREFERRED("自动优选（国内主源优先）"),
    DOMESTIC_MODELSCOPE("国内直连 ModelScope"),
    OFFICIAL_GITHUB("官方源 GitHub")
}

data class MirrorSource(
    val channel: DownloadChannel,
    val url: String,
    val sha256: String
)

enum class SherpaArchitecture(
    val id: String,
    val displayName: String,
    val isStreaming: Boolean,
    val requiredFiles: List<String>
) {
    STREAMING_ZIPFORMER(
        id = "streaming-zipformer",
        displayName = "Streaming Zipformer（真流式：边说边出字）",
        isStreaming = true,
        requiredFiles = listOf(
            "encoder.int8.onnx",
            "decoder.int8.onnx",
            "joiner.int8.onnx",
            "tokens.txt"
        )
    ),
    PARAFORMER(
        id = "paraformer",
        displayName = "Paraformer（非流式整句：说完一起出字）",
        isStreaming = false,
        requiredFiles = listOf(
            "model.onnx",
            "tokens.txt"
        )
    );

    companion object {
        fun fromIdOrThrow(id: String): SherpaArchitecture =
            entries.firstOrNull {
                it.id.equals(id.trim(), ignoreCase = true) ||
                    it.name.equals(id.trim(), ignoreCase = true)
            } ?: throw ModelArchitectureMismatchException("不支持的 Sherpa-ONNX 架构类型: $id")
    }
}

data class ModelFileSpec(
    val targetFileName: String,
    val sources: List<MirrorSource>
) {
    fun sourcesFor(channel: DownloadChannel): List<MirrorSource> = when (channel) {
        DownloadChannel.AUTO_PREFERRED -> sources
        DownloadChannel.DOMESTIC_MODELSCOPE,
        DownloadChannel.OFFICIAL_GITHUB -> sources.filter { it.channel == channel }
    }
}

sealed interface ModelPresetPackage {
    data class MultiFile(val files: List<ModelFileSpec>) : ModelPresetPackage
    data class ArchiveBundle(
        val archiveFileName: String,
        val sources: List<MirrorSource>,
        val expectedExtractedFiles: List<String>,
        val preferInt8Only: Boolean = true
    ) : ModelPresetPackage {
        fun sourcesFor(channel: DownloadChannel): List<MirrorSource> = when (channel) {
            DownloadChannel.AUTO_PREFERRED -> sources
            DownloadChannel.DOMESTIC_MODELSCOPE,
            DownloadChannel.OFFICIAL_GITHUB -> sources.filter { it.channel == channel }
        }
    }
}

data class ModelPreset(
    val id: String,
    val group: ModelAssetGroup,
    val displayName: String,
    val badgeLabel: String,
    val description: String,
    val sizeLabel: String,
    val architectureId: String,
    val isStreaming: Boolean?,
    val packageSpec: ModelPresetPackage
) {
    val availableChannels: List<DownloadChannel>
        get() {
            val rawChannels = when (val spec = packageSpec) {
                is ModelPresetPackage.ArchiveBundle -> spec.sources.map { it.channel }.toSet()
                is ModelPresetPackage.MultiFile -> spec.files
                    .flatMap { file -> file.sources.map { it.channel } }
                    .toSet()
            }
            return buildList {
                add(DownloadChannel.AUTO_PREFERRED)
                if (DownloadChannel.DOMESTIC_MODELSCOPE in rawChannels) {
                    add(DownloadChannel.DOMESTIC_MODELSCOPE)
                }
                if (DownloadChannel.OFFICIAL_GITHUB in rawChannels) {
                    add(DownloadChannel.OFFICIAL_GITHUB)
                }
            }
        }
}

data class CustomFileInstallSpec(
    val targetFileName: String,
    val url: String,
    val expectedSha256: String? = null
)

@Serializable
data class InstalledModelManifest(
    val groupId: String,
    val presetId: String? = null,
    val architectureId: String,
    val isStreaming: Boolean? = null,
    val source: String,
    val requiredFiles: List<String>,
    val fileSha256: Map<String, String> = emptyMap()
)

object ModelCatalog {

    const val SILERO_VAD_ARCH_ID = "silero-vad-v5"
    const val SILERO_VAD_MODELSCOPE_SHA256 =
        "6b99cbfd39246b6706f98ec13c7c50c6b299181f2474fa05cbc8046acc274396"
    const val SILERO_VAD_GITHUB_SHA256 =
        "2623a2953f6ff3d2c1e61740c6cdb7168133479b267dfef114a4a3cc5bdd788f"

    const val SHERPA_ZH_14M_ARCHIVE_SHA256 =
        "2cbd71b640d9c37d3784f29367333a4577b0398b62e9deeed418170b081cba8b"

    val SILERO_VAD_V5 = ModelPreset(
        id = "silero_vad_v5",
        group = ModelAssetGroup.SILERO_VAD,
        displayName = "语音断句 · Silero VAD v5",
        badgeLabel = "必选 · 已内置",
        description = "判断何时开口和说完，支持自动断句与随时说话打断",
        sizeLabel = "约 2.2 MB",
        architectureId = SILERO_VAD_ARCH_ID,
        isStreaming = true,
        packageSpec = ModelPresetPackage.MultiFile(
            files = listOf(
                ModelFileSpec(
                    targetFileName = "silero_vad.onnx",
                    sources = listOf(
                        MirrorSource(
                            channel = DownloadChannel.DOMESTIC_MODELSCOPE,
                            url = "https://www.modelscope.cn/models/manyeyes/silero-vad-v5-onnx/resolve/master/silero_vad.onnx",
                            sha256 = SILERO_VAD_MODELSCOPE_SHA256
                        ),
                        MirrorSource(
                            channel = DownloadChannel.OFFICIAL_GITHUB,
                            url = "https://github.com/snakers4/silero-vad/raw/v5.1.2/src/silero_vad/data/silero_vad.onnx",
                            sha256 = SILERO_VAD_GITHUB_SHA256
                        )
                    )
                )
            )
        )
    )

    val SHERPA_ZH_14M_LIGHT = ModelPreset(
        id = "sherpa_zh_14m_light",
        group = ModelAssetGroup.SHERPA_ONNX,
        displayName = "离线语音 · 轻量流畅版",
        badgeLabel = "推荐",
        description = "日常中文语音指令识别，自动精简解压后仅占约 25 MB",
        sizeLabel = "下载约 70.6 MB（落盘约 25 MB）",
        architectureId = SherpaArchitecture.STREAMING_ZIPFORMER.id,
        isStreaming = true,
        packageSpec = ModelPresetPackage.ArchiveBundle(
            archiveFileName = "sherpa-onnx-streaming-zipformer-zh-14M-2023-02-23.tar.bz2",
            sources = listOf(
                MirrorSource(
                    channel = DownloadChannel.DOMESTIC_MODELSCOPE,
                    url = "https://www.modelscope.cn/models/zhaochaoqun/sherpa-onnx-asr-models/resolve/master/sherpa-onnx-streaming-zipformer-zh-14M-2023-02-23.tar.bz2",
                    sha256 = SHERPA_ZH_14M_ARCHIVE_SHA256
                ),
                MirrorSource(
                    channel = DownloadChannel.OFFICIAL_GITHUB,
                    url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-streaming-zipformer-zh-14M-2023-02-23.tar.bz2",
                    sha256 = SHERPA_ZH_14M_ARCHIVE_SHA256
                )
            ),
            expectedExtractedFiles = listOf(
                "encoder.int8.onnx",
                "decoder.int8.onnx",
                "joiner.int8.onnx",
                "tokens.txt"
            ),
            preferInt8Only = true
        )
    )

    val SHERPA_ZIPFORMER_LARGE = ModelPreset(
        id = "sherpa_zipformer_large",
        group = ModelAssetGroup.SHERPA_ONNX,
        displayName = "离线语音 · 高精增强版",
        badgeLabel = "进阶",
        description = "游戏术语与专有名词识别更准，边说边出字",
        sizeLabel = "约 160 MB",
        architectureId = SherpaArchitecture.STREAMING_ZIPFORMER.id,
        isStreaming = true,
        packageSpec = ModelPresetPackage.MultiFile(
            files = listOf(
                ModelFileSpec(
                    targetFileName = "encoder.int8.onnx",
                    sources = listOf(
                        MirrorSource(
                            channel = DownloadChannel.DOMESTIC_MODELSCOPE,
                            url = "https://www.modelscope.cn/models/manyeyes/k2transducer-zipformer-large-zh-onnx-online-yuekai-20250630/resolve/master/encoder.int8.onnx",
                            sha256 = "5ac51e27981bb4dab01bb9be4958453ba50c3b61c063ddda0eab23fd3671aa4f"
                        )
                    )
                ),
                ModelFileSpec(
                    targetFileName = "decoder.onnx",
                    sources = listOf(
                        MirrorSource(
                            channel = DownloadChannel.DOMESTIC_MODELSCOPE,
                            url = "https://www.modelscope.cn/models/manyeyes/k2transducer-zipformer-large-zh-onnx-online-yuekai-20250630/resolve/master/decoder.onnx",
                            sha256 = "06522ad63cec0fdf6809f4e1db9bb4f7d710c34582e3b35db62ac60eccafac7e"
                        )
                    )
                ),
                ModelFileSpec(
                    targetFileName = "joiner.int8.onnx",
                    sources = listOf(
                        MirrorSource(
                            channel = DownloadChannel.DOMESTIC_MODELSCOPE,
                            url = "https://www.modelscope.cn/models/manyeyes/k2transducer-zipformer-large-zh-onnx-online-yuekai-20250630/resolve/master/joiner.int8.onnx",
                            sha256 = "b34584dc6f561089e1d747fedebb3765f2caa72c927ef54d7ca55e5ae40a814b"
                        )
                    )
                ),
                ModelFileSpec(
                    targetFileName = "tokens.txt",
                    sources = listOf(
                        MirrorSource(
                            channel = DownloadChannel.DOMESTIC_MODELSCOPE,
                            url = "https://www.modelscope.cn/models/manyeyes/k2transducer-zipformer-large-zh-onnx-online-yuekai-20250630/resolve/master/tokens.txt",
                            sha256 = "6722bd1585f46f84456b29c3550a343a3cc375b971645773c02ed8e0b4e2405c"
                        )
                    )
                )
            )
        )
    )

    val ALL_PRESETS: List<ModelPreset> = listOf(
        SILERO_VAD_V5,
        SHERPA_ZH_14M_LIGHT,
        SHERPA_ZIPFORMER_LARGE
    )

    fun presetsFor(group: ModelAssetGroup): List<ModelPreset> =
        ALL_PRESETS.filter { it.group == group }

    fun presetById(id: String): ModelPreset? =
        ALL_PRESETS.firstOrNull { it.id == id }

    fun defaultArchitectureIdFor(group: ModelAssetGroup): String = when (group) {
        ModelAssetGroup.SILERO_VAD -> SILERO_VAD_ARCH_ID
        ModelAssetGroup.SHERPA_ONNX -> SherpaArchitecture.STREAMING_ZIPFORMER.id
    }

    fun requiredFilesForArchitecture(group: ModelAssetGroup, architectureId: String): List<String> = when (group) {
        ModelAssetGroup.SILERO_VAD -> {
            if (!architectureId.equals(SILERO_VAD_ARCH_ID, ignoreCase = true)) {
                throw ModelArchitectureMismatchException("Silero VAD 仅支持 $SILERO_VAD_ARCH_ID 架构，收到: $architectureId")
            }
            listOf("silero_vad.onnx")
        }
        ModelAssetGroup.SHERPA_ONNX -> SherpaArchitecture.fromIdOrThrow(architectureId).requiredFiles
    }

    fun validateArchitectureClaim(
        group: ModelAssetGroup,
        architectureId: String,
        claimedStreaming: Boolean?
    ): Boolean = when (group) {
        ModelAssetGroup.SILERO_VAD -> {
            requiredFilesForArchitecture(group, architectureId)
            true
        }
        ModelAssetGroup.SHERPA_ONNX -> {
            val arch = SherpaArchitecture.fromIdOrThrow(architectureId)
            if (claimedStreaming == true && !arch.isStreaming) {
                throw ModelArchitectureMismatchException(
                    "严禁将非流式模型架构 [${arch.displayName}] 标称为流式 ASR，请使用 streaming-zipformer 或取消流式标识。"
                )
            }
            arch.isStreaming
        }
    }

    internal enum class ZipformerRole {
        ENCODER,
        DECODER,
        JOINER,
        TOKENS
    }

    internal fun zipformerRoleOf(fileName: String): ZipformerRole? {
        val lower = fileName.substringAfterLast('/').substringAfterLast('\\').trim().lowercase()
        return when {
            lower == "tokens.txt" -> ZipformerRole.TOKENS
            lower.contains("encoder") && lower.endsWith(".onnx") -> ZipformerRole.ENCODER
            lower.contains("decoder") && lower.endsWith(".onnx") -> ZipformerRole.DECODER
            lower.contains("joiner") && lower.endsWith(".onnx") -> ZipformerRole.JOINER
            else -> null
        }
    }

    fun normalizeFileNameForArchitecture(
        group: ModelAssetGroup,
        architectureId: String,
        rawName: String,
        preferInt8Only: Boolean = false
    ): String? {
        val base = rawName.substringAfterLast('/').substringAfterLast('\\').trim()
        val lower = base.lowercase()
        if (lower.isEmpty()) return null

        return when (group) {
            ModelAssetGroup.SILERO_VAD -> {
                if (lower.endsWith(".onnx")) "silero_vad.onnx" else null
            }
            ModelAssetGroup.SHERPA_ONNX -> {
                when (SherpaArchitecture.fromIdOrThrow(architectureId)) {
                    SherpaArchitecture.STREAMING_ZIPFORMER -> {
                        val isInt8 = lower.contains("int8")
                        when {
                            lower == "tokens.txt" -> "tokens.txt"
                            lower.contains("encoder") && lower.endsWith(".onnx") -> {
                                when {
                                    isInt8 -> "encoder.int8.onnx"
                                    preferInt8Only -> null
                                    else -> "encoder.onnx"
                                }
                            }
                            lower.contains("decoder") && lower.endsWith(".onnx") -> {
                                when {
                                    isInt8 -> "decoder.int8.onnx"
                                    preferInt8Only -> null
                                    else -> "decoder.onnx"
                                }
                            }
                            lower.contains("joiner") && lower.endsWith(".onnx") -> {
                                when {
                                    isInt8 -> "joiner.int8.onnx"
                                    preferInt8Only -> null
                                    else -> "joiner.onnx"
                                }
                            }
                            else -> null
                        }
                    }
                    SherpaArchitecture.PARAFORMER -> when {
                        lower == "tokens.txt" -> "tokens.txt"
                        lower.endsWith(".onnx") &&
                            !lower.contains("encoder") &&
                            !lower.contains("decoder") &&
                            !lower.contains("joiner") -> "model.onnx"
                        else -> null
                    }
                }
            }
        }
    }
}
