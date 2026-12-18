package com.gameagent.assistant.core.assets

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ModelAssetDownloaderTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer

    private val magicValidOnnxHeader = "VALID_ONNX_PAYLOAD:".toByteArray()

    private val testOnnxValidator = OnnxModelValidator { file ->
        val bytes = file.readBytes()
        if (bytes.size < magicValidOnnxHeader.size ||
            !bytes.copyOfRange(0, magicValidOnnxHeader.size).contentEquals(magicValidOnnxHeader)
        ) {
            throw ModelValidationException("无效的 ONNX 模型二进制: ${file.name}")
        }
    }

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `model store groups exclude OCR and only Silero VAD is bundled`() {
        val groupIds = ModelAssetGroup.entries.map { it.id }
        assertEquals(listOf("silero_vad", "sherpa_onnx"), groupIds)
        assertTrue(ModelAssetGroup.entries.none { it.name.contains("OCR", ignoreCase = true) })
        assertTrue(ModelCatalog.ALL_PRESETS.none { it.id.contains("ocr", ignoreCase = true) })

        assertTrue(ModelAssetGroup.SILERO_VAD.isBundledInApk)
        assertFalse(ModelAssetGroup.SHERPA_ONNX.isBundledInApk)
    }

    @Test
    fun `catalog presets bind ModelScope primary and independent per-source sha256`() {
        val vadSpec = ModelCatalog.SILERO_VAD_V5.packageSpec as ModelPresetPackage.MultiFile
        val vadSources = vadSpec.files.single().sources
        assertEquals(DownloadChannel.DOMESTIC_MODELSCOPE, vadSources[0].channel)
        assertTrue(vadSources[0].url.contains("modelscope.cn"))
        assertEquals(ModelCatalog.SILERO_VAD_MODELSCOPE_SHA256, vadSources[0].sha256)
        assertEquals(DownloadChannel.OFFICIAL_GITHUB, vadSources[1].channel)
        assertTrue(vadSources[1].url.contains("github.com/snakers4/silero-vad"))
        assertEquals(ModelCatalog.SILERO_VAD_GITHUB_SHA256, vadSources[1].sha256)
        assertNotEquals(vadSources[0].sha256, vadSources[1].sha256)

        val lightSpec = ModelCatalog.SHERPA_ZH_14M_LIGHT.packageSpec as ModelPresetPackage.ArchiveBundle
        assertEquals(DownloadChannel.DOMESTIC_MODELSCOPE, lightSpec.sources[0].channel)
        assertTrue(lightSpec.sources[0].url.contains("modelscope.cn"))
        assertTrue(lightSpec.sources[0].url.endsWith(".tar.bz2"))
        assertEquals(ModelCatalog.SHERPA_ZH_14M_ARCHIVE_SHA256, lightSpec.sources[0].sha256)
        assertEquals(DownloadChannel.OFFICIAL_GITHUB, lightSpec.sources[1].channel)
        assertTrue(lightSpec.sources[1].url.contains("github.com/k2-fsa/sherpa-onnx"))

        val largeSpec = ModelCatalog.SHERPA_ZIPFORMER_LARGE.packageSpec as ModelPresetPackage.MultiFile
        assertEquals(
            listOf("encoder.int8.onnx", "decoder.onnx", "joiner.int8.onnx", "tokens.txt"),
            largeSpec.files.map { it.targetFileName }
        )
        assertTrue(largeSpec.files.all { file ->
            file.sources.single().channel == DownloadChannel.DOMESTIC_MODELSCOPE &&
                file.sources.single().url.contains("modelscope.cn") &&
                file.sources.single().sha256.matches(Regex("^[0-9a-f]{64}$"))
        })
    }

    @Test
    fun `multi-mirror failover switches from failed ModelScope to GitHub with independent sha256`() = runTest {
        val fallbackBytes = validOnnxBytes("github-silero-v5-1-2")
        val fallbackSha = sha256(fallbackBytes)
        val primarySha = sha256(validOnnxBytes("modelscope-silero-v5-different"))
        assertNotEquals(primarySha, fallbackSha)

        val requestedPaths = mutableListOf<String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                requestedPaths += path
                return when (path) {
                    "/modelscope/silero_vad.onnx" -> MockResponse().setResponseCode(500)
                    "/github/silero_vad.onnx" -> MockResponse().setResponseCode(200).setBody(Buffer().write(fallbackBytes))
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val testPreset = ModelPreset(
            id = "test_silero_failover",
            group = ModelAssetGroup.SILERO_VAD,
            displayName = "Silero Failover Test",
            badgeLabel = "测试",
            description = "测试切源",
            sizeLabel = "2 MB",
            architectureId = ModelCatalog.SILERO_VAD_ARCH_ID,
            isStreaming = true,
            packageSpec = ModelPresetPackage.MultiFile(
                files = listOf(
                    ModelFileSpec(
                        targetFileName = "silero_vad.onnx",
                        sources = listOf(
                            MirrorSource(
                                channel = DownloadChannel.DOMESTIC_MODELSCOPE,
                                url = server.url("/modelscope/silero_vad.onnx").toString(),
                                sha256 = primarySha
                            ),
                            MirrorSource(
                                channel = DownloadChannel.OFFICIAL_GITHUB,
                                url = server.url("/github/silero_vad.onnx").toString(),
                                sha256 = fallbackSha
                            )
                        )
                    )
                )
            )
        )

        val downloader = createDownloader()
        val progressEvents = mutableListOf<DownloadProgress>()
        val manifest = downloader.installFromPreset(
            preset = testPreset,
            channel = DownloadChannel.AUTO_PREFERRED,
            onProgress = { progressEvents += it }
        )

        assertEquals(listOf("/modelscope/silero_vad.onnx", "/github/silero_vad.onnx"), requestedPaths)
        assertEquals(fallbackSha, manifest.fileSha256["silero_vad.onnx"])
        assertTrue(progressEvents.any { it.sourceLabel == DownloadChannel.OFFICIAL_GITHUB.displayName && it.percent == 100 })
        assertArrayEquals(
            fallbackBytes,
            File(downloader.groupDir(ModelAssetGroup.SILERO_VAD), "silero_vad.onnx").readBytes()
        )
    }

    @Test
    fun `tampered preset download always enforces sha256 and cleans staging`() = runTest {
        val realBytes = validOnnxBytes("real-silero")
        val tamperedBytes = validOnnxBytes("tampered-silero")
        serveFiles(mapOf("/modelscope/silero_vad.onnx" to tamperedBytes))

        val preset = ModelPreset(
            id = "test_silero_strict_sha",
            group = ModelAssetGroup.SILERO_VAD,
            displayName = "Strict SHA Test",
            badgeLabel = "测试",
            description = "测试严格校验",
            sizeLabel = "2 MB",
            architectureId = ModelCatalog.SILERO_VAD_ARCH_ID,
            isStreaming = true,
            packageSpec = ModelPresetPackage.MultiFile(
                files = listOf(
                    ModelFileSpec(
                        targetFileName = "silero_vad.onnx",
                        sources = listOf(
                            MirrorSource(
                                channel = DownloadChannel.DOMESTIC_MODELSCOPE,
                                url = server.url("/modelscope/silero_vad.onnx").toString(),
                                sha256 = sha256(realBytes)
                            )
                        )
                    )
                )
            )
        )

        val downloader = createDownloader()
        val err = runCatching {
            downloader.installFromPreset(preset, DownloadChannel.AUTO_PREFERRED)
        }.exceptionOrNull()

        assertTrue("Expected ModelChecksumMismatchException, got $err", err is ModelChecksumMismatchException)
        assertFalse(downloader.isReady(ModelAssetGroup.SILERO_VAD))
        val leftoverStaging = tempFolder.root.walkTopDown().filter { it.name.startsWith(".staging_") }.toList()
        assertTrue(leftoverStaging.isEmpty())
    }

    @Test
    fun `tar bz2 bundle extracts only int8 four files deletes archive and validates onnx`() = runTest {
        val encInt8 = validOnnxBytes("zh-14m-enc-int8")
        val decInt8 = validOnnxBytes("zh-14m-dec-int8")
        val joinInt8 = validOnnxBytes("zh-14m-join-int8")
        val tokens = "<blk> 0\n灵 1\n指 2\n".toByteArray()
        val rootFolder = "sherpa-onnx-streaming-zipformer-zh-14M-2023-02-23"

        val tarBz2Bytes = buildTarBz2Bytes(
            mapOf(
                "$rootFolder/encoder-epoch-99-avg-1.int8.onnx" to encInt8,
                "$rootFolder/decoder-epoch-99-avg-1.int8.onnx" to decInt8,
                "$rootFolder/joiner-epoch-99-avg-1.int8.onnx" to joinInt8,
                "$rootFolder/tokens.txt" to tokens,
                // Redundant fp32 weights inside upstream archive that must be skipped
                "$rootFolder/encoder-epoch-99-avg-1.onnx" to validOnnxBytes("fp32-enc-ignore"),
                "$rootFolder/decoder-epoch-99-avg-1.onnx" to validOnnxBytes("fp32-dec-ignore"),
                "$rootFolder/joiner-epoch-99-avg-1.onnx" to validOnnxBytes("fp32-join-ignore"),
                "$rootFolder/README.md" to "readme".toByteArray()
            )
        )
        val archiveSha = sha256(tarBz2Bytes)
        serveFiles(mapOf("/zh-14m.tar.bz2" to tarBz2Bytes))

        val archivePreset = ModelPreset(
            id = ModelCatalog.SHERPA_ZH_14M_LIGHT.id,
            group = ModelAssetGroup.SHERPA_ONNX,
            displayName = ModelCatalog.SHERPA_ZH_14M_LIGHT.displayName,
            badgeLabel = "推荐",
            description = "测试 tar.bz2",
            sizeLabel = "70 MB",
            architectureId = SherpaArchitecture.STREAMING_ZIPFORMER.id,
            isStreaming = true,
            packageSpec = ModelPresetPackage.ArchiveBundle(
                archiveFileName = "sherpa-onnx-streaming-zipformer-zh-14M-2023-02-23.tar.bz2",
                sources = listOf(
                    MirrorSource(
                        channel = DownloadChannel.DOMESTIC_MODELSCOPE,
                        url = server.url("/zh-14m.tar.bz2").toString(),
                        sha256 = archiveSha
                    )
                ),
                expectedExtractedFiles = listOf("encoder.int8.onnx", "decoder.int8.onnx", "joiner.int8.onnx", "tokens.txt"),
                preferInt8Only = true
            )
        )

        val downloader = createDownloader()
        val manifest = downloader.installFromPreset(archivePreset, DownloadChannel.AUTO_PREFERRED)
        assertEquals(
            listOf("encoder.int8.onnx", "decoder.int8.onnx", "joiner.int8.onnx", "tokens.txt"),
            manifest.requiredFiles
        )
        assertTrue(downloader.isReady(ModelAssetGroup.SHERPA_ONNX))
        downloader.trialLoadGroupOrThrow(ModelAssetGroup.SHERPA_ONNX)

        val sherpaDir = downloader.groupDir(ModelAssetGroup.SHERPA_ONNX)
        assertArrayEquals(encInt8, File(sherpaDir, "encoder.int8.onnx").readBytes())
        assertArrayEquals(decInt8, File(sherpaDir, "decoder.int8.onnx").readBytes())
        assertArrayEquals(joinInt8, File(sherpaDir, "joiner.int8.onnx").readBytes())
        assertArrayEquals(tokens, File(sherpaDir, "tokens.txt").readBytes())

        // Original .tar.bz2 and redundant fp32 files must NOT remain on disk
        val dirFiles = sherpaDir.listFiles().orEmpty().map { it.name }
        assertFalse(dirFiles.any { it.endsWith(".tar.bz2") || it.endsWith(".tmp") })
        assertFalse("encoder.onnx" in dirFiles)
        assertTrue(tempFolder.root.walkTopDown().none { it.name.startsWith(".staging_") })
    }

    @Test
    fun `tar bz2 SAF import rejects Tar-Slip path traversal and supports non-int8 zipformer`() = runTest {
        val downloader = createDownloader()

        val evilTarBz2 = buildTarBz2Bytes(
            mapOf(
                "../evil.onnx" to validOnnxBytes("evil"),
                "tokens.txt" to "a 0\n".toByteArray()
            )
        )
        val traversalErr = runCatching {
            downloader.importLocalTarBz2Stream(
                group = ModelAssetGroup.SHERPA_ONNX,
                architectureId = SherpaArchitecture.STREAMING_ZIPFORMER.id,
                tarBz2Stream = ByteArrayInputStream(evilTarBz2),
                claimedStreaming = true
            )
        }.exceptionOrNull()

        assertTrue("Expected ModelValidationException for Tar-Slip, got $traversalErr", traversalErr is ModelValidationException)
        assertFalse(downloader.isReady(ModelAssetGroup.SHERPA_ONNX))
        assertTrue(tempFolder.root.walkTopDown().none { it.name.startsWith(".staging_") })

        // Non-int8 .tar.bz2 archive via SAF import
        val fp32TarBz2 = buildTarBz2Bytes(
            mapOf(
                "custom-model/encoder.onnx" to validOnnxBytes("fp32-enc"),
                "custom-model/decoder.onnx" to validOnnxBytes("fp32-dec"),
                "custom-model/joiner.onnx" to validOnnxBytes("fp32-join"),
                "custom-model/tokens.txt" to "测 1\n试 2\n".toByteArray()
            )
        )
        val manifest = downloader.importLocalArchiveStream(
            group = ModelAssetGroup.SHERPA_ONNX,
            architectureId = SherpaArchitecture.STREAMING_ZIPFORMER.id,
            archiveStream = ByteArrayInputStream(fp32TarBz2),
            claimedStreaming = true
        )
        assertEquals(
            setOf("encoder.onnx", "decoder.onnx", "joiner.onnx", "tokens.txt"),
            manifest.requiredFiles.toSet()
        )
        assertEquals("local_saf_tar_bz2", manifest.source)
        assertTrue(downloader.isReady(ModelAssetGroup.SHERPA_ONNX))
        downloader.trialLoadGroupOrThrow(ModelAssetGroup.SHERPA_ONNX)

        // Custom URL .tar.bz2 download must record source == "custom_url", not "local_saf_tar_bz2"
        serveFiles(mapOf("/custom/sherpa-bundle.tar.bz2" to fp32TarBz2))
        val customUrlManifest = downloader.downloadSherpaFromUserUrl(
            userUrl = server.url("/custom/sherpa-bundle.tar.bz2").toString(),
            architecture = SherpaArchitecture.STREAMING_ZIPFORMER,
            claimedStreaming = true
        )
        assertEquals("custom_url", customUrlManifest.source)
    }

    @Test
    fun `cancelling in-flight download aborts OkHttp call and cleans staging immediately`() = runBlocking {
        val requestStarted = CompletableDeferred<Unit>()
        val largePayload = validOnnxBytes("x".repeat(256 * 1024))
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requestStarted.complete(Unit)
                return MockResponse()
                    .setResponseCode(200)
                    .setBody(Buffer().write(largePayload))
                    .throttleBody(1024, 100, TimeUnit.MILLISECONDS)
            }
        }

        val downloader = createDownloader()
        val thrown = CompletableDeferred<Throwable?>()
        val job = launch(Dispatchers.IO) {
            try {
                downloader.installCustomFromUrls(
                    group = ModelAssetGroup.SHERPA_ONNX,
                    architectureId = SherpaArchitecture.PARAFORMER.id,
                    claimedStreaming = false,
                    files = listOf(
                        CustomFileInstallSpec("model.onnx", server.url("/model.onnx").toString()),
                        CustomFileInstallSpec("tokens.txt", server.url("/tokens.txt").toString())
                    )
                )
                thrown.complete(null)
            } catch (t: Throwable) {
                thrown.complete(t)
            }
        }

        withTimeout(2_000L) { requestStarted.await() }
        job.cancel()
        val err = withTimeout(2_000L) { thrown.await() }
        job.join()

        assertTrue("Expected CancellationException, got $err", err is CancellationException)
        assertFalse(downloader.isReady(ModelAssetGroup.SHERPA_ONNX))
        assertTrue(tempFolder.root.walkTopDown().none { it.name.startsWith(".staging_") })
    }

    @Test
    fun `silero vad zero network extraction overwrite replacement and restore`() = runTest {
        val bundledBytes = validOnnxBytes("silero-vad-bundled-v5")
        val overrideBytes = validOnnxBytes("silero-vad-override-v5")
        val overrideSha = sha256(overrideBytes)

        serveFiles(mapOf("/silero_vad.onnx" to overrideBytes))

        val downloader = createDownloader(
            bundledAssets = mapOf("models/silero_vad/silero_vad.onnx" to bundledBytes)
        )

        assertFalse(downloader.isReady(ModelAssetGroup.SILERO_VAD))

        downloader.ensureBundledExtracted(ModelAssetGroup.SILERO_VAD)
        assertTrue(downloader.isReady(ModelAssetGroup.SILERO_VAD))
        val vadFile = File(downloader.requireReady(ModelAssetGroup.SILERO_VAD), "silero_vad.onnx")
        assertArrayEquals(bundledBytes, vadFile.readBytes())
        assertEquals("apk_bundled", downloader.readInstalledManifest(ModelAssetGroup.SILERO_VAD)?.source)

        val manifest = downloader.installCustomFromUrls(
            group = ModelAssetGroup.SILERO_VAD,
            architectureId = ModelCatalog.SILERO_VAD_ARCH_ID,
            claimedStreaming = true,
            files = listOf(
                CustomFileInstallSpec(
                    targetFileName = "silero_vad.onnx",
                    url = server.url("/silero_vad.onnx").toString(),
                    expectedSha256 = overrideSha
                )
            )
        )
        assertEquals(overrideSha, manifest.fileSha256["silero_vad.onnx"])
        assertArrayEquals(overrideBytes, vadFile.readBytes())

        downloader.restoreBundledAsset(ModelAssetGroup.SILERO_VAD)
        assertArrayEquals(bundledBytes, vadFile.readBytes())
        assertEquals("apk_bundled", downloader.readInstalledManifest(ModelAssetGroup.SILERO_VAD)?.source)
    }

    @Test
    fun `missing required files fails loud with ModelAssetMissingException`() = runTest {
        val downloader = createDownloader()

        assertThrows(ModelAssetMissingException::class.java) {
            downloader.requireReady(ModelAssetGroup.SHERPA_ONNX)
        }

        val err = runCatching {
            downloader.installCustomFromUrls(
                group = ModelAssetGroup.SHERPA_ONNX,
                architectureId = SherpaArchitecture.STREAMING_ZIPFORMER.id,
                claimedStreaming = true,
                files = listOf(
                    CustomFileInstallSpec("encoder.int8.onnx", server.url("/enc.onnx").toString()),
                    CustomFileInstallSpec("decoder.int8.onnx", server.url("/dec.onnx").toString())
                )
            )
        }.exceptionOrNull()

        assertTrue(err is ModelAssetMissingException)
        val missing = (err as ModelAssetMissingException).missingFiles
        assertTrue("joiner.int8.onnx" in missing)
        assertTrue("tokens.txt" in missing)
    }

    @Test
    fun `sha256 mismatch fails loud and cleans up corrupted staging files`() = runTest {
        val enc = validOnnxBytes("enc")
        val dec = validOnnxBytes("dec")
        val join = validOnnxBytes("join")
        val tokens = "a 0\nb 1\n".toByteArray()
        serveFiles(
            mapOf(
                "/enc.onnx" to enc,
                "/dec.onnx" to dec,
                "/join.onnx" to join,
                "/tokens.txt" to tokens
            )
        )

        val downloader = createDownloader()
        val wrongSha = "0".repeat(64)

        val err = runCatching {
            downloader.installCustomFromUrls(
                group = ModelAssetGroup.SHERPA_ONNX,
                architectureId = SherpaArchitecture.STREAMING_ZIPFORMER.id,
                claimedStreaming = true,
                files = listOf(
                    CustomFileInstallSpec("encoder.int8.onnx", server.url("/enc.onnx").toString(), sha256(enc)),
                    CustomFileInstallSpec("decoder.int8.onnx", server.url("/dec.onnx").toString(), wrongSha),
                    CustomFileInstallSpec("joiner.int8.onnx", server.url("/join.onnx").toString(), sha256(join)),
                    CustomFileInstallSpec("tokens.txt", server.url("/tokens.txt").toString(), sha256(tokens))
                )
            )
        }.exceptionOrNull()

        assertTrue(err is ModelChecksumMismatchException)
        assertFalse(downloader.isReady(ModelAssetGroup.SHERPA_ONNX))
        assertTrue(downloader.groupDir(ModelAssetGroup.SHERPA_ONNX).listFiles().isNullOrEmpty())
        val leftoverStaging = tempFolder.root.walkTopDown().filter { it.name.startsWith(".staging_") }.toList()
        assertTrue(leftoverStaging.isEmpty())
    }

    @Test
    fun `paraformer mislabeled as streaming or mismatched files fails loud`() = runTest {
        val downloader = createDownloader()

        val labelErr = runCatching {
            downloader.installCustomFromUrls(
                group = ModelAssetGroup.SHERPA_ONNX,
                architectureId = SherpaArchitecture.PARAFORMER.id,
                claimedStreaming = true,
                files = listOf(
                    CustomFileInstallSpec("model.onnx", server.url("/model.onnx").toString()),
                    CustomFileInstallSpec("tokens.txt", server.url("/tokens.txt").toString())
                )
            )
        }.exceptionOrNull()
        assertTrue(labelErr is ModelArchitectureMismatchException)

        val paraformerZip = buildZipBytes(
            mapOf(
                "model.onnx" to validOnnxBytes("paraformer-model"),
                "tokens.txt" to "你 1\n好 2\n".toByteArray()
            )
        )
        val zipMismatchErr = runCatching {
            downloader.importLocalZipStream(
                group = ModelAssetGroup.SHERPA_ONNX,
                architectureId = SherpaArchitecture.STREAMING_ZIPFORMER.id,
                zipStream = ByteArrayInputStream(paraformerZip),
                claimedStreaming = true
            )
        }.exceptionOrNull()
        assertTrue(zipMismatchErr is ModelArchitectureMismatchException)
        assertFalse(downloader.isReady(ModelAssetGroup.SHERPA_ONNX))

        val installed = downloader.importLocalZipStream(
            group = ModelAssetGroup.SHERPA_ONNX,
            architectureId = SherpaArchitecture.PARAFORMER.id,
            zipStream = ByteArrayInputStream(paraformerZip),
            claimedStreaming = false
        )
        assertEquals(SherpaArchitecture.PARAFORMER.id, installed.architectureId)
        assertEquals(false, installed.isStreaming)
        assertTrue(downloader.isReady(ModelAssetGroup.SHERPA_ONNX))
        assertEquals(listOf("model.onnx", "tokens.txt"), downloader.requiredFilesFor(ModelAssetGroup.SHERPA_ONNX))
    }

    @Test
    fun `invalid onnx fails trial load and preserves existing valid model without corruption`() = runTest {
        val bundledBytes = validOnnxBytes("good-bundled-silero-vad")
        val corruptBytes = "NOT_AN_ONNX_FILE_CORRUPTED_DATA".toByteArray()
        serveFiles(mapOf("/bad.onnx" to corruptBytes))

        val downloader = createDownloader(
            bundledAssets = mapOf("models/silero_vad/silero_vad.onnx" to bundledBytes)
        )
        downloader.ensureBundledExtracted(ModelAssetGroup.SILERO_VAD)
        assertTrue(downloader.isReady(ModelAssetGroup.SILERO_VAD))

        val urlErr = runCatching {
            downloader.installCustomFromUrls(
                group = ModelAssetGroup.SILERO_VAD,
                architectureId = ModelCatalog.SILERO_VAD_ARCH_ID,
                claimedStreaming = true,
                files = listOf(
                    CustomFileInstallSpec(
                        targetFileName = "silero_vad.onnx",
                        url = server.url("/bad.onnx").toString(),
                        expectedSha256 = sha256(corruptBytes)
                    )
                )
            )
        }.exceptionOrNull()
        assertTrue(urlErr is ModelValidationException)

        val vadFile = File(downloader.groupDir(ModelAssetGroup.SILERO_VAD), "silero_vad.onnx")
        assertArrayEquals(bundledBytes, vadFile.readBytes())

        val importErr = runCatching {
            downloader.importLocalSingleFileStream(
                group = ModelAssetGroup.SILERO_VAD,
                architectureId = ModelCatalog.SILERO_VAD_ARCH_ID,
                rawOrTargetFileName = "silero_vad.onnx",
                inputStream = ByteArrayInputStream(corruptBytes),
                claimedStreaming = true
            )
        }.exceptionOrNull()
        assertTrue(importErr is ModelValidationException)
        assertArrayEquals(bundledBytes, vadFile.readBytes())
        assertTrue(
            downloader.groupDir(ModelAssetGroup.SILERO_VAD).listFiles().orEmpty().none { it.name.endsWith(".tmp") }
        )
    }

    @Test
    fun `importLocalZipStream with mismatched expectedSha256ByFile fails loud and cleans staging`() = runTest {
        val downloader = createDownloader()
        val zipBytes = buildZipBytes(
            mapOf(
                "encoder.int8.onnx" to validOnnxBytes("zf-enc"),
                "decoder.onnx" to validOnnxBytes("zf-dec"),
                "joiner.int8.onnx" to validOnnxBytes("zf-join"),
                "tokens.txt" to "测\n试\n".toByteArray()
            )
        )
        val wrongSha = "f".repeat(64)

        val err = runCatching {
            downloader.importLocalZipStream(
                group = ModelAssetGroup.SHERPA_ONNX,
                architectureId = SherpaArchitecture.STREAMING_ZIPFORMER.id,
                zipStream = ByteArrayInputStream(zipBytes),
                expectedSha256ByFile = mapOf("decoder.onnx" to wrongSha)
            )
        }.exceptionOrNull()

        assertTrue(err is ModelChecksumMismatchException)
        assertEquals("decoder.onnx", (err as ModelChecksumMismatchException).fileName)
        assertFalse(downloader.isReady(ModelAssetGroup.SHERPA_ONNX))
        assertTrue(downloader.groupDir(ModelAssetGroup.SHERPA_ONNX).listFiles().isNullOrEmpty())
        val leftoverStaging = tempFolder.root.walkTopDown().filter { it.name.startsWith(".staging_") }.toList()
        assertTrue(leftoverStaging.isEmpty())
    }

    @Test
    fun `single file cross-architecture switch deletes all old files including same-named ones`() = runTest {
        val downloader = createDownloader()

        val zipformerZip = buildZipBytes(
            mapOf(
                "encoder.int8.onnx" to validOnnxBytes("zf-enc"),
                "decoder.int8.onnx" to validOnnxBytes("zf-dec"),
                "joiner.int8.onnx" to validOnnxBytes("zf-join"),
                "tokens.txt" to "旧 0\n词 1\n".toByteArray()
            )
        )
        downloader.importLocalZipStream(
            group = ModelAssetGroup.SHERPA_ONNX,
            architectureId = SherpaArchitecture.STREAMING_ZIPFORMER.id,
            zipStream = ByteArrayInputStream(zipformerZip),
            claimedStreaming = true
        )
        assertTrue(downloader.isReady(ModelAssetGroup.SHERPA_ONNX))

        downloader.importLocalSingleFileStream(
            group = ModelAssetGroup.SHERPA_ONNX,
            architectureId = SherpaArchitecture.PARAFORMER.id,
            rawOrTargetFileName = "model.onnx",
            inputStream = ByteArrayInputStream(validOnnxBytes("pf-model")),
            claimedStreaming = false
        )
        val sherpaDir = downloader.groupDir(ModelAssetGroup.SHERPA_ONNX)
        assertFalse(File(sherpaDir, "encoder.int8.onnx").exists())
        assertFalse(File(sherpaDir, "decoder.int8.onnx").exists())
        assertFalse(File(sherpaDir, "joiner.int8.onnx").exists())
        assertFalse(File(sherpaDir, "tokens.txt").exists())
        assertFalse(downloader.isReady(ModelAssetGroup.SHERPA_ONNX))
        assertEquals(listOf("tokens.txt"), downloader.missingFiles(ModelAssetGroup.SHERPA_ONNX))

        downloader.importLocalSingleFileStream(
            group = ModelAssetGroup.SHERPA_ONNX,
            architectureId = SherpaArchitecture.PARAFORMER.id,
            rawOrTargetFileName = "tokens.txt",
            inputStream = ByteArrayInputStream("新 0\n词 1\n".toByteArray()),
            claimedStreaming = false
        )
        assertTrue(downloader.isReady(ModelAssetGroup.SHERPA_ONNX))
    }

    @Test
    fun `missing or corrupted bundled silero vad fails loud without silent swallowing`() {
        val missingAssetDownloader = createDownloader(bundledAssets = emptyMap())
        assertFalse(missingAssetDownloader.isReady(ModelAssetGroup.SILERO_VAD))
        assertThrows(IllegalStateException::class.java) {
            missingAssetDownloader.ensureBundledExtracted(ModelAssetGroup.SILERO_VAD)
        }
        assertThrows(IllegalStateException::class.java) {
            missingAssetDownloader.requireReady(ModelAssetGroup.SILERO_VAD)
        }

        val corruptAssetDownloader = createDownloader(
            bundledAssets = mapOf("models/silero_vad/silero_vad.onnx" to "BROKEN_ONNX_BYTES".toByteArray())
        )
        assertFalse(corruptAssetDownloader.isReady(ModelAssetGroup.SILERO_VAD))
        assertThrows(ModelValidationException::class.java) {
            corruptAssetDownloader.ensureBundledExtracted(ModelAssetGroup.SILERO_VAD)
        }
        assertThrows(ModelValidationException::class.java) {
            corruptAssetDownloader.requireReady(ModelAssetGroup.SILERO_VAD)
        }
        assertFalse(corruptAssetDownloader.isReady(ModelAssetGroup.SILERO_VAD))
    }

    @Test
    fun `corrupted or empty manifest json fails loud with ModelValidationException`() = runTest {
        val downloader = createDownloader()
        val sherpaDir = downloader.groupDir(ModelAssetGroup.SHERPA_ONNX)
        assertTrue(sherpaDir.mkdirs())

        val manifest = downloader.manifestFile(ModelAssetGroup.SHERPA_ONNX)
        manifest.writeText("{not-valid-json")

        assertThrows(ModelValidationException::class.java) {
            downloader.readInstalledManifest(ModelAssetGroup.SHERPA_ONNX)
        }
        assertThrows(ModelValidationException::class.java) {
            downloader.requireReady(ModelAssetGroup.SHERPA_ONNX)
        }
        val trialErr = runCatching {
            downloader.trialLoadGroupOrThrow(ModelAssetGroup.SHERPA_ONNX)
        }.exceptionOrNull()
        assertTrue(trialErr is ModelValidationException)

        manifest.writeText("")
        assertThrows(ModelValidationException::class.java) {
            downloader.readInstalledManifest(ModelAssetGroup.SHERPA_ONNX)
        }
    }

    private fun createDownloader(
        bundledAssets: Map<String, ByteArray> = emptyMap()
    ): ModelAssetDownloader = ModelAssetDownloader(
        modelsRoot = tempFolder.newFolder(),
        bundledAssetOpener = { path ->
            val data = bundledAssets[path]
                ?: throw java.io.FileNotFoundException("Bundled asset not found: $path")
            ByteArrayInputStream(data)
        },
        contentUriOpener = null,
        onnxValidator = testOnnxValidator
    )

    private fun validOnnxBytes(tag: String): ByteArray =
        magicValidOnnxHeader + tag.toByteArray()

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun buildZipBytes(entries: Map<String, ByteArray>): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            entries.forEach { (name, data) ->
                zos.putNextEntry(ZipEntry(name))
                zos.write(data)
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    private fun buildTarBz2Bytes(entries: Map<String, ByteArray>): ByteArray {
        val baos = ByteArrayOutputStream()
        BZip2CompressorOutputStream(baos).use { bzOut ->
            TarArchiveOutputStream(bzOut).use { tarOut ->
                tarOut.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
                entries.forEach { (name, data) ->
                    val entry = TarArchiveEntry(name)
                    entry.size = data.size.toLong()
                    tarOut.putArchiveEntry(entry)
                    tarOut.write(data)
                    tarOut.closeArchiveEntry()
                }
            }
        }
        return baos.toByteArray()
    }

    private fun serveFiles(files: Map<String, ByteArray>) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val payload = files[request.path]
                    ?: return MockResponse().setResponseCode(404)
                return MockResponse()
                    .setResponseCode(200)
                    .setBody(Buffer().write(payload))
            }
        }
    }
}
