import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.Duration

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

abstract class FetchSileroVadModelTask : DefaultTask() {

    @get:Input
    abstract val sourceMirrors: ListProperty<String>

    @get:Input
    @get:Optional
    abstract val overrideUrl: Property<String>

    @get:Input
    @get:Optional
    abstract val overrideSha256: Property<String>

    @get:Input
    @get:Optional
    abstract val localFilePath: Property<String>

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun fetch() {
        val targetFile = outputDir.file("models/silero_vad/silero_vad.onnx").get().asFile
        targetFile.parentFile.mkdirs()

        val mirrors = sourceMirrors.get().map { spec ->
            val parts = spec.split('|', limit = 2)
            require(parts.size == 2) { "无效的 Silero VAD 镜像配置: $spec" }
            val mirrorUrl = parts[0].trim()
            val mirrorSha = parts[1].trim().lowercase()
            require(mirrorSha.matches(Regex("^[0-9a-f]{64}$"))) {
                "无效的预设 sileroVadSha256 格式（必须为 64 位十六进制 SHA-256）：$mirrorSha"
            }
            mirrorUrl to mirrorSha
        }
        require(mirrors.isNotEmpty()) { "Silero VAD 镜像列表不能为空" }

        val explicitSha = overrideSha256.orNull?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        if (explicitSha != null) {
            require(explicitSha.matches(Regex("^[0-9a-f]{64}$"))) {
                "无效的 sileroVadSha256 格式（必须为 64 位十六进制 SHA-256）：$explicitSha"
            }
        }
        val acceptedShaSet = if (explicitSha != null) setOf(explicitSha) else mirrors.map { it.second }.toSet()

        if (targetFile.exists() && targetFile.length() > 0L) {
            val cachedHash = sha256Hex(targetFile)
            if (cachedHash in acceptedShaSet) {
                logger.lifecycle("Silero VAD 缓存命中且 SHA-256 校验通过 (sha256=$cachedHash)，跳过网络下载: ${targetFile.absolutePath}")
                return
            }
            logger.warn("Silero VAD 缓存 SHA-256 不匹配 (actual=$cachedHash, accepted=$acceptedShaSet)，重新获取...")
            targetFile.delete()
        }

        val tmpFile = File(targetFile.parentFile, "silero_vad.onnx.tmp")
        if (tmpFile.exists()) tmpFile.delete()

        val localOverride = localFilePath.orNull?.trim().orEmpty()
        if (localOverride.isNotEmpty()) {
            val source = File(localOverride)
            if (!source.isFile || source.length() <= 0L) {
                throw GradleException("指定的本地 Silero VAD 文件不存在或为空 (-PsileroVadLocalFile): ${source.absolutePath}")
            }
            Files.copy(source.toPath(), tmpFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
            val actualHash = sha256Hex(tmpFile)
            if (actualHash !in acceptedShaSet) {
                tmpFile.delete()
                throw GradleException(
                    "本地预置 Silero VAD 文件 SHA-256 校验失败: accepted=$acceptedShaSet, actual=$actualHash (${source.absolutePath})"
                )
            }
            Files.move(tmpFile.toPath(), targetFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
            logger.lifecycle("已从本地预置文件离线导入并校验 Silero VAD: ${source.absolutePath} -> ${targetFile.absolutePath}")
            return
        }

        val explicitUrl = overrideUrl.orNull?.trim()?.takeIf { it.isNotEmpty() }
        val candidates: List<Pair<String, Set<String>>> = if (explicitUrl != null) {
            if (!explicitUrl.startsWith("http://", ignoreCase = true) &&
                !explicitUrl.startsWith("https://", ignoreCase = true)
            ) {
                throw GradleException("Silero VAD 下载地址无效 (-PsileroVadUrl): $explicitUrl")
            }
            listOf(explicitUrl to acceptedShaSet)
        } else {
            mirrors.map { (mirrorUrl, mirrorSha) ->
                mirrorUrl to (if (explicitSha != null) setOf(explicitSha) else setOf(mirrorSha))
            }
        }

        val client = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.ALWAYS)
            .connectTimeout(Duration.ofSeconds(30))
            .build()

        val failureMessages = mutableListOf<String>()
        for ((index, candidate) in candidates.withIndex()) {
            val (url, expectedHashes) = candidate
            if (tmpFile.exists()) tmpFile.delete()
            logger.lifecycle("正在尝试拉取 Silero VAD v5 (${index + 1}/${candidates.size}): $url")
            val request = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(120))
                .header("User-Agent", "LingZhi-Gradle-Build/2.0")
                .GET()
                .build()

            val response = try {
                client.send(request, HttpResponse.BodyHandlers.ofFile(tmpFile.toPath()))
            } catch (e: Exception) {
                tmpFile.delete()
                val msg = "源 ${index + 1} ($url) 网络异常: ${e.message}"
                logger.warn(msg)
                failureMessages += msg
                continue
            }

            if (response.statusCode() !in 200..299) {
                tmpFile.delete()
                val msg = "源 ${index + 1} ($url) 返回 HTTP ${response.statusCode()}"
                logger.warn(msg)
                failureMessages += msg
                continue
            }

            val actualHash = sha256Hex(tmpFile)
            if (actualHash !in expectedHashes) {
                tmpFile.delete()
                val msg = "源 ${index + 1} ($url) SHA-256 校验失败: expected=$expectedHashes, actual=$actualHash"
                logger.warn(msg)
                failureMessages += msg
                continue
            }

            Files.move(tmpFile.toPath(), targetFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
            logger.lifecycle("Silero VAD 下载并校验通过 (${targetFile.length()} bytes, sha256=$actualHash, source=$url)")
            return
        }

        throw GradleException(
            "所有 Silero VAD 下载源均失败:\n${failureMessages.joinToString("\n")}\n可通过 -PsileroVadUrl=... 或 -PsileroVadLocalFile=... 离线提供。"
        )
    }

    private fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buf = ByteArray(32 * 1024)
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}

val defaultSileroVadMirrors = listOf(
    "https://www.modelscope.cn/models/manyeyes/silero-vad-v5-onnx/resolve/master/silero_vad.onnx|6b99cbfd39246b6706f98ec13c7c50c6b299181f2474fa05cbc8046acc274396",
    "https://github.com/snakers4/silero-vad/raw/v5.1.2/src/silero_vad/data/silero_vad.onnx|2623a2953f6ff3d2c1e61740c6cdb7168133479b267dfef114a4a3cc5bdd788f"
)

val sileroVadGeneratedAssetsDir = layout.buildDirectory.dir("generated/assets/sileroVad")

val fetchSileroVadModel = tasks.register<FetchSileroVadModelTask>("fetchSileroVadModel") {
    group = "model assets"
    description = "Fetches and SHA-256 verifies Silero VAD v5 ONNX model from ModelScope primary or GitHub fallback into generated APK assets."
    sourceMirrors.set(defaultSileroVadMirrors)
    overrideUrl.set(providers.gradleProperty("sileroVadUrl"))
    overrideSha256.set(providers.gradleProperty("sileroVadSha256"))
    localFilePath.set(providers.gradleProperty("sileroVadLocalFile"))
    outputDir.set(sileroVadGeneratedAssetsDir)
}

android {
    namespace = "com.gameagent.assistant"
    compileSdk = 35

    sourceSets {
        getByName("main") {
            assets.directories.add(sileroVadGeneratedAssetsDir.get().asFile.absolutePath)
        }
    }

    defaultConfig {
        applicationId = "com.lingzhi.agent"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    lint {
        abortOnError = true
        warningsAsErrors = false
    }

    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a", "x86_64")
            isUniversalApk = providers.gradleProperty("universalApk")
                .map { it.toBoolean() }
                .getOrElse(false)
        }
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
            pickFirsts += listOf("lib/*/libonnxruntime.so")
        }
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.security.crypto)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)
    implementation(libs.onnxruntime.android)
    implementation(libs.opencv.android)
    implementation(libs.apache.commons.compress)

    debugImplementation(libs.androidx.compose.ui.tooling)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
}

tasks.matching {
    it.name == "preBuild" ||
        it.name.matches(Regex("^(generate|merge).*Assets$")) ||
        it.name.contains("Lint", ignoreCase = true)
}.configureEach {
    dependsOn(fetchSileroVadModel)
}
