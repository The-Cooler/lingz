package com.gameagent.assistant.service.audio

import com.gameagent.assistant.core.assets.CustomFileInstallSpec
import com.gameagent.assistant.core.assets.ModelArchitectureMismatchException
import com.gameagent.assistant.core.assets.ModelAssetDownloader
import com.gameagent.assistant.core.assets.ModelAssetGroup
import com.gameagent.assistant.core.assets.ModelAssetMissingException
import com.gameagent.assistant.core.assets.OnnxModelValidator
import com.gameagent.assistant.core.assets.SherpaArchitecture
import com.gameagent.assistant.core.config.AppConfig
import com.gameagent.assistant.core.config.AppConfigValidator
import com.gameagent.assistant.core.config.AsrProvider
import com.gameagent.assistant.core.config.ModelEndpointConfig
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class VadSegmenterAndSherpaTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun vadUtteranceSegmenter_honorsCustomThresholdHangoverPreRollAndBargeIn() {
        val validated = AppConfigValidator.validate(
            AppConfig(
                mainModel = ModelEndpointConfig("https://api.openai.com/v1", "sk-test", "gpt-4o"),
                asrProvider = AsrProvider.SHERPA_ONNX,
                vadSpeechThreshold = 0.70f,
                vadSilenceDurationMs = 160 // 160 / 32 = 5 hangover frames
            )
        )
        assertEquals(5, validated.vadSilenceHangoverFrames())

        val segmenter = VadUtteranceSegmenter(
            speechThreshold = validated.vadSpeechThreshold,
            silenceHangoverFrames = validated.vadSilenceHangoverFrames(),
            preRollFrames = 2
        )

        val pre1 = ShortArray(512) { 11 }
        val pre2 = ShortArray(512) { 22 }
        val pre3 = ShortArray(512) { 33 }
        // Below custom 0.70 threshold (even if > 0.50): must NOT trigger speech start
        assertTrue(segmenter.onProbability(pre1, 0.55f).isEmpty())
        assertTrue(segmenter.onProbability(pre2, 0.60f).isEmpty())
        assertTrue(segmenter.onProbability(pre3, 0.65f).isEmpty())

        // Crosses custom threshold -> SpeechStart (Barge-in) + 2 pre-roll frames (pre2, pre3) + current frame
        val activeFrame = ShortArray(512) { 44 }
        val startEvents = segmenter.onProbability(activeFrame, 0.72f)
        assertEquals(4, startEvents.size)
        assertEquals(VadEvent.SpeechStart, startEvents[0])
        assertEquals(22.toShort(), (startEvents[1] as VadEvent.SpeechFrame).pcm16[0])
        assertEquals(33.toShort(), (startEvents[2] as VadEvent.SpeechFrame).pcm16[0])
        assertEquals(44.toShort(), (startEvents[3] as VadEvent.SpeechFrame).pcm16[0])

        // 4 silent frames (< hangover 5) keep speech open
        repeat(4) {
            val evs = segmenter.onProbability(ShortArray(512) { 5 }, 0.1f)
            assertEquals(1, evs.size)
            assertTrue(evs[0] is VadEvent.SpeechFrame)
        }

        // 5th silent frame hits hangover=5 -> SpeechFrame + SpeechEnd
        val endEvents = segmenter.onProbability(ShortArray(512) { 6 }, 0.1f)
        assertEquals(2, endEvents.size)
        assertTrue(endEvents[0] is VadEvent.SpeechFrame)
        assertEquals(VadEvent.SpeechEnd, endEvents[1])
    }

    @Test
    fun sherpaOnnx_missingModelAndMislabeledParaformerFailLoud() = runTest {
        val downloader = createDownloader()
        val missingRecognizer = SherpaOnnxRecognizer(downloader)
        var missingErr: Throwable? = null
        try {
            missingRecognizer.startSession()
        } catch (t: Throwable) {
            missingErr = t
        }
        assertTrue(missingErr is ModelAssetMissingException)

        // Manually write a forged manifest claiming Paraformer is streaming=true
        val dir = downloader.groupDir(ModelAssetGroup.SHERPA_ONNX).apply { mkdirs() }
        File(dir, "model.onnx").writeText("VALID_ONNX:paraformer")
        File(dir, "tokens.txt").writeText("<blank> 0\n你 1\n好 2\n")
        File(dir, "manifest.json").writeText(
            """
            {
              "groupId": "sherpa_onnx",
              "architectureId": "paraformer",
              "isStreaming": true,
              "source": "forged",
              "requiredFiles": ["model.onnx", "tokens.txt"]
            }
            """.trimIndent()
        )

        var mismatchErr: Throwable? = null
        try {
            missingRecognizer.startSession()
        } catch (t: Throwable) {
            mismatchErr = t
        }
        assertTrue(mismatchErr is ModelArchitectureMismatchException)
    }

    @Test
    fun sherpaOnnx_dispatchesStreamingZipformerVsNonStreamingParaformerByManifest() = runTest {
        val downloader = createDownloader()

        // 1. Install STREAMING_ZIPFORMER manifest + files
        val zipformerZip = buildZip(
            mapOf(
                "encoder.int8.onnx" to "VALID_ONNX:enc".toByteArray(),
                "decoder.int8.onnx" to "VALID_ONNX:dec".toByteArray(),
                "joiner.int8.onnx" to "VALID_ONNX:join".toByteArray(),
                "tokens.txt" to "<blk> 0\n打 1\n开 2\n".toByteArray()
            )
        )
        downloader.importLocalZipStream(
            group = ModelAssetGroup.SHERPA_ONNX,
            architectureId = SherpaArchitecture.STREAMING_ZIPFORMER.id,
            zipStream = ByteArrayInputStream(zipformerZip),
            claimedStreaming = true
        )

        var zipformerChunks = 0
        var paraformerCalls = 0
        val fakeBackend = object : SherpaSessionBackend {
            override fun loadZipformer(dir: File, tokens: List<String>) = object : ZipformerSessionHandle {
                override val chunkSizeT: Int = 4
                override val chunkStepFrames: Int = 2
                private var step = 0
                override fun resetState() { step = 0 }
                override fun decodeChunk(segment: Array<FloatArray>) {
                    zipformerChunks++
                    step++
                }
                override fun flushTail(tailSegment: Array<FloatArray>?) {
                    if (tailSegment != null) step++
                }
                override fun currentText(): String = if (step <= 1) "打" else "打开"
                override fun close() = Unit
            }

            override fun loadParaformer(dir: File, tokens: List<String>) = object : ParaformerSessionHandle {
                override fun inferUtterance(fbankFrames: List<FloatArray>): String {
                    paraformerCalls++
                    return "整句识别完成"
                }
                override fun close() = Unit
            }

            override fun close() = Unit
        }

        val recognizer = SherpaOnnxRecognizer(downloader, fakeBackend)
        val zfList = mutableListOf<AsrEvent>()
        val collectJob = launch(start = CoroutineStart.UNDISPATCHED) {
            recognizer.events.collect { ev ->
                zfList += ev
                if (ev is AsrEvent.FinalResult) cancel()
            }
        }
        recognizer.startSession()
        assertEquals(SherpaArchitecture.STREAMING_ZIPFORMER, recognizer.activeArchitecture)
        assertTrue(recognizer.isStreamingMode)

        // 1600 samples (~100ms -> ~8 fbank frames -> >= chunkSizeT=4 -> emits PartialResult)
        recognizer.feedAudio(ShortArray(1600) { 100 })
        recognizer.finishSession()
        collectJob.join()
        assertTrue(zipformerChunks >= 1)
        assertTrue(zfList.any { it is AsrEvent.PartialResult })
        assertEquals(AsrEvent.FinalResult("打开"), zfList.last())

        // 2. Switch slot to PARAFORMER (non-streaming)
        val paraformerZip = buildZip(
            mapOf(
                "model.onnx" to "VALID_ONNX:paraformer".toByteArray(),
                "tokens.txt" to "<blank> 0\n整 1\n句 2\n".toByteArray()
            )
        )
        downloader.importLocalZipStream(
            group = ModelAssetGroup.SHERPA_ONNX,
            architectureId = SherpaArchitecture.PARAFORMER.id,
            zipStream = ByteArrayInputStream(paraformerZip),
            claimedStreaming = false
        )

        val paraformerEvents = async(start = CoroutineStart.UNDISPATCHED) {
            recognizer.events.take(1).toList()
        }
        recognizer.startSession()
        assertEquals(SherpaArchitecture.PARAFORMER, recognizer.activeArchitecture)
        assertFalse(recognizer.isStreamingMode)

        recognizer.feedAudio(ShortArray(3200) { 200 })
        assertEquals(0, paraformerCalls) // buffered during speech, no fake partial inference
        recognizer.finishSession()
        assertEquals(1, paraformerCalls)
        val pfList = paraformerEvents.await()
        assertEquals(listOf(AsrEvent.FinalResult("整句识别完成")), pfList)
    }

    @Test
    fun sherpaOnnx_closeWaitsForInFlightInferenceAndPreventsUseAfterClose() = kotlinx.coroutines.runBlocking {
        val downloader = createDownloader()
        val paraformerZip = buildZip(
            mapOf(
                "model.onnx" to "VALID_ONNX:paraformer".toByteArray(),
                "tokens.txt" to "<blank> 0\n测 1\n试 2\n".toByteArray()
            )
        )
        downloader.importLocalZipStream(
            group = ModelAssetGroup.SHERPA_ONNX,
            architectureId = SherpaArchitecture.PARAFORMER.id,
            zipStream = ByteArrayInputStream(paraformerZip),
            claimedStreaming = false
        )

        val inferenceEntered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val allowInferenceFinish = kotlinx.coroutines.CompletableDeferred<Unit>()
        val handleClosedDuringInference = java.util.concurrent.atomic.AtomicBoolean(false)
        val handleClosed = java.util.concurrent.atomic.AtomicBoolean(false)

        val syncBackend = object : SherpaSessionBackend {
            override fun loadZipformer(dir: File, tokens: List<String>): ZipformerSessionHandle =
                throw AssertionError("Unexpected zipformer load")

            override fun loadParaformer(dir: File, tokens: List<String>) = object : ParaformerSessionHandle {
                override fun inferUtterance(fbankFrames: List<FloatArray>): String {
                    inferenceEntered.complete(Unit)
                    while (!allowInferenceFinish.isCompleted) {
                        Thread.sleep(10)
                    }
                    if (handleClosed.get()) {
                        handleClosedDuringInference.set(true)
                    }
                    return "并发安全"
                }

                override fun close() {
                    handleClosed.set(true)
                }
            }

            override fun close() = Unit
        }

        val recognizer = SherpaOnnxRecognizer(downloader, syncBackend)
        recognizer.startSession()
        recognizer.feedAudio(ShortArray(1600) { 123 })

        val finishJob = launch(kotlinx.coroutines.Dispatchers.Default) {
            recognizer.finishSession()
        }
        kotlinx.coroutines.withTimeout(2_000L) { inferenceEntered.await() }

        val closeJob = launch(kotlinx.coroutines.Dispatchers.IO) {
            recognizer.close()
        }
        Thread.sleep(40)
        // While finishSession() is in flight under sessionLock, close() must NOT have closed the handle yet!
        assertFalse(handleClosed.get())

        allowInferenceFinish.complete(Unit)
        finishJob.join()
        closeJob.join()
        assertFalse(handleClosedDuringInference.get())
        assertTrue(handleClosed.get())
    }

    @Test
    fun sileroVadEngine_closeWaitsForInFlightInferenceAndRejectsSubsequentFrames(): Unit = kotlinx.coroutines.runBlocking {
        val downloader = ModelAssetDownloader(
            modelsRoot = tempFolder.newFolder(),
            bundledAssetOpener = { path ->
                if (path == "models/silero_vad/silero_vad.onnx") {
                    ByteArrayInputStream("VALID_ONNX:vad".toByteArray())
                } else {
                    throw java.io.FileNotFoundException(path)
                }
            },
            contentUriOpener = null,
            onnxValidator = OnnxModelValidator {}
        )
        val inferenceEntered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val allowInferenceFinish = kotlinx.coroutines.CompletableDeferred<Unit>()
        val closedDuringInference = java.util.concurrent.atomic.AtomicBoolean(false)
        val handleClosed = java.util.concurrent.atomic.AtomicBoolean(false)

        val vadEngine = SileroVadEngine(
            assetDownloader = downloader,
            backend = VadSessionBackend {
                object : VadSessionHandle {
                    override fun inferSpeechProbability(floatInput: FloatArray, state: FloatArray): Float {
                        inferenceEntered.complete(Unit)
                        while (!allowInferenceFinish.isCompleted) {
                            Thread.sleep(10)
                        }
                        if (handleClosed.get()) {
                            closedDuringInference.set(true)
                        }
                        return 0.85f
                    }

                    override fun close() {
                        handleClosed.set(true)
                    }
                }
            }
        )
        vadEngine.initializeOrThrow()
        vadEngine.updateConfig(speechThreshold = 0.6f, silenceHangoverFrames = 4)
        assertEquals(0.6f, vadEngine.currentSpeechThreshold, 1e-5f)
        assertEquals(4, vadEngine.currentSilenceHangoverFrames)

        val frameEvents = java.util.concurrent.atomic.AtomicReference<List<VadEvent>>()
        val processJob = launch(kotlinx.coroutines.Dispatchers.Default) {
            frameEvents.set(vadEngine.processFrame(ShortArray(SileroVadEngine.FRAME_SAMPLES) { 10 }))
        }
        kotlinx.coroutines.withTimeout(2_000L) { inferenceEntered.await() }

        val closeJob = launch(kotlinx.coroutines.Dispatchers.IO) {
            vadEngine.close()
        }
        Thread.sleep(40)
        assertFalse("close() must wait on sessionLock while inference is running", handleClosed.get())

        allowInferenceFinish.complete(Unit)
        processJob.join()
        closeJob.join()

        assertFalse(closedDuringInference.get())
        assertTrue(handleClosed.get())
        assertTrue(frameEvents.get().firstOrNull() is VadEvent.SpeechStart)

        assertThrows(IllegalStateException::class.java) {
            vadEngine.processFrame(ShortArray(SileroVadEngine.FRAME_SAMPLES))
        }
    }

    @Test
    fun sherpaOnnx_paraformerLfrCmvnAndTokenDecodingProduceExpectedDimensionsAndText() {
        val rawFrames = List(13) { t -> FloatArray(80) { d -> (t * 10 + d).toFloat() } }
        val negMean = FloatArray(560) { -1f }
        val invStd = FloatArray(560) { 0.5f }

        val lfr = SherpaOnnxRecognizer.applyLfrAndCmvn(
            fbankFrames = rawFrames,
            lfrWindowSize = 7,
            lfrWindowShift = 6,
            negMean = negMean,
            invStddev = invStd
        )
        // ceil(13 / 6) = 3 stacked frames, each 7 * 80 = 560 dims
        assertEquals(3, lfr.size)
        assertEquals(560, lfr[0].size)

        val tokens = listOf("<blank>", "<s>", "</s>", "领", "取", "奖", "励", "win@@", "ner")
        val decoded = SherpaOnnxRecognizer.decodeParaformerTokenIds(
            tokenIds = listOf(1, 0, 3, 4, 5, 6, 2, 7),
            tokens = tokens
        )
        assertEquals("领取奖励", decoded)
    }

    @Test
    fun sherpaOnnx_supportsBothDecoderInt8AndZipformerLargeDecoderOnnxViaManifest() = runTest {
        val downloader = createDownloader()
        val largeZip = buildZip(
            mapOf(
                "encoder.int8.onnx" to "VALID_ONNX:large-enc".toByteArray(),
                "decoder.onnx" to "VALID_ONNX:large-dec-fp32".toByteArray(),
                "joiner.int8.onnx" to "VALID_ONNX:large-join".toByteArray(),
                "tokens.txt" to "<blk> 0\n高 1\n精 2\n".toByteArray()
            )
        )
        val manifest = downloader.importLocalZipStream(
            group = ModelAssetGroup.SHERPA_ONNX,
            architectureId = SherpaArchitecture.STREAMING_ZIPFORMER.id,
            zipStream = ByteArrayInputStream(largeZip),
            claimedStreaming = true
        )
        assertTrue("decoder.onnx" in manifest.requiredFiles)
        assertFalse("decoder.int8.onnx" in manifest.requiredFiles)

        var capturedRequiredFiles: List<String> = emptyList()
        val backend = object : SherpaSessionBackend {
            override fun loadZipformer(dir: File, tokens: List<String>): ZipformerSessionHandle =
                throw AssertionError("Expected 3-arg loadZipformer with requiredFiles")

            override fun loadZipformer(
                dir: File,
                tokens: List<String>,
                requiredFiles: List<String>
            ): ZipformerSessionHandle {
                capturedRequiredFiles = requiredFiles
                assertTrue(File(dir, "decoder.onnx").isFile)
                return object : ZipformerSessionHandle {
                    override val chunkSizeT: Int = 4
                    override val chunkStepFrames: Int = 2
                    override fun resetState() = Unit
                    override fun decodeChunk(segment: Array<FloatArray>) = Unit
                    override fun flushTail(tailSegment: Array<FloatArray>?) = Unit
                    override fun currentText(): String = "高精"
                    override fun close() = Unit
                }
            }

            override fun loadParaformer(dir: File, tokens: List<String>): ParaformerSessionHandle =
                throw AssertionError("Unexpected paraformer load")

            override fun close() = Unit
        }

        val recognizer = SherpaOnnxRecognizer(downloader, backend)
        val events = async(start = CoroutineStart.UNDISPATCHED) {
            recognizer.events.take(1).toList()
        }
        recognizer.startSession()
        assertTrue("decoder.onnx" in capturedRequiredFiles)
        assertEquals(SherpaArchitecture.STREAMING_ZIPFORMER, recognizer.activeArchitecture)
        recognizer.finishSession()
        assertEquals(listOf(AsrEvent.FinalResult("高精")), events.await())
    }

    private fun createDownloader(): ModelAssetDownloader {
        val magic = "VALID_ONNX:".toByteArray()
        return ModelAssetDownloader(
            modelsRoot = tempFolder.newFolder(),
            bundledAssetOpener = null,
            contentUriOpener = null,
            onnxValidator = OnnxModelValidator { file ->
                val bytes = file.readBytes()
                if (bytes.size < magic.size || !bytes.copyOfRange(0, magic.size).contentEquals(magic)) {
                    throw IllegalStateException("Invalid test ONNX: ${file.name}")
                }
            }
        )
    }

    private fun buildZip(entries: Map<String, ByteArray>): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            entries.forEach { (name, bytes) ->
                zos.putNextEntry(ZipEntry(name))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }
}
