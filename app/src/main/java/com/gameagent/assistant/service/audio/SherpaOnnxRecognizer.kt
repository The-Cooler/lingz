package com.gameagent.assistant.service.audio

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import com.gameagent.assistant.core.assets.ModelArchitectureMismatchException
import com.gameagent.assistant.core.assets.ModelAssetDownloader
import com.gameagent.assistant.core.assets.ModelAssetGroup
import com.gameagent.assistant.core.assets.ModelAssetMissingException
import com.gameagent.assistant.core.assets.SherpaArchitecture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.FloatBuffer
import java.nio.IntBuffer
import java.nio.LongBuffer
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.sin

internal data class ParaformerModelMetadata(
    val featureDim: Int,
    val lengthIsInt64: Boolean,
    val lfrWindowSize: Int,
    val lfrWindowShift: Int,
    val negMean: FloatArray?,
    val invStddev: FloatArray?
)

internal interface SherpaSessionBackend : AutoCloseable {
    fun loadZipformer(dir: File, tokens: List<String>): ZipformerSessionHandle
    fun loadZipformer(
        dir: File,
        tokens: List<String>,
        requiredFiles: List<String>
    ): ZipformerSessionHandle = loadZipformer(dir, tokens)

    fun loadParaformer(dir: File, tokens: List<String>): ParaformerSessionHandle
    fun loadParaformer(
        dir: File,
        tokens: List<String>,
        requiredFiles: List<String>
    ): ParaformerSessionHandle = loadParaformer(dir, tokens)
}

internal interface ZipformerSessionHandle : AutoCloseable {
    fun resetState()
    fun decodeChunk(segment: Array<FloatArray>)
    fun flushTail(tailSegment: Array<FloatArray>?)
    fun currentText(): String
    val chunkSizeT: Int
    val chunkStepFrames: Int
}

internal interface ParaformerSessionHandle : AutoCloseable {
    fun inferUtterance(fbankFrames: List<FloatArray>): String
}

/**
 * Dual-architecture local Sherpa-ONNX recognizer powered by unified ONNX Runtime.
 * Reads [ModelAssetDownloader.readInstalledManifest] for [ModelAssetGroup.SHERPA_ONNX]
 * and dispatches strictly by [SherpaArchitecture]:
 * - [SherpaArchitecture.STREAMING_ZIPFORMER]: genuine streaming encoder/decoder/joiner + tokens.txt,
 *   emitting live [AsrEvent.PartialResult] and [AsrEvent.FinalResult].
 * - [SherpaArchitecture.PARAFORMER]: non-streaming whole-utterance inference via model.onnx + tokens.txt
 *   with LFR/CMVN + tensor shape validation, emitting only [AsrEvent.FinalResult] (never claims streaming).
 *
 * All ORT session lifecycle operations (load, inference, reset, close) are serialized on [sessionLock]
 * so [close] never frees native [OrtSession] handles while inference is in flight.
 */
class SherpaOnnxRecognizer internal constructor(
    private val assetDownloader: ModelAssetDownloader,
    private val backend: SherpaSessionBackend
) : SpeechRecognizer, AutoCloseable {

    constructor(assetDownloader: ModelAssetDownloader) : this(
        assetDownloader = assetDownloader,
        backend = OrtSherpaSessionBackend()
    )

    private val sessionLock = Any()

    private val _events = MutableSharedFlow<AsrEvent>(
        replay = 0,
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    override val events: Flow<AsrEvent> = _events.asSharedFlow()

    @Volatile
    private var loadedArchitecture: SherpaArchitecture? = null
    private var zipformerHandle: ZipformerSessionHandle? = null
    private var paraformerHandle: ParaformerSessionHandle? = null

    private val pendingPcm = mutableListOf<Short>()
    private val pendingFbankFrames = mutableListOf<FloatArray>()
    private var lastEmittedText: String = ""

    val activeArchitecture: SherpaArchitecture?
        get() = loadedArchitecture

    val isStreamingMode: Boolean
        get() = loadedArchitecture?.isStreaming == true

    override suspend fun startSession() = withContext(Dispatchers.IO) {
        synchronized(sessionLock) {
            ensureLoadedLocked()
            resetSessionBuffersLocked()
        }
    }

    override suspend fun feedAudio(pcm16: ShortArray): Unit = withContext(Dispatchers.Default) {
        val partialsToEmit = mutableListOf<String>()
        var errorToEmit: AsrEvent.Error? = null
        var failureToThrow: IllegalStateException? = null

        synchronized(sessionLock) {
            ensureLoadedLocked()
            val arch = loadedArchitecture
                ?: throw IllegalStateException("Sherpa-ONNX 架构未加载。")

            when (arch) {
                SherpaArchitecture.PARAFORMER -> {
                    // Non-streaming whole-utterance mode: buffer PCM only, never emit fake partial results.
                    for (s in pcm16) pendingPcm.add(s)
                }
                SherpaArchitecture.STREAMING_ZIPFORMER -> {
                    val handle = zipformerHandle
                        ?: throw IllegalStateException("Zipformer 会话句柄未加载。")
                    for (s in pcm16) pendingPcm.add(s)
                    extractCompleteFbankFramesLocked()
                    while (pendingFbankFrames.size >= handle.chunkSizeT) {
                        val segment = Array(handle.chunkSizeT) { i -> pendingFbankFrames[i] }
                        repeat(handle.chunkStepFrames.coerceAtMost(pendingFbankFrames.size)) {
                            pendingFbankFrames.removeAt(0)
                        }
                        try {
                            handle.decodeChunk(segment)
                            val text = handle.currentText()
                            if (text.isNotBlank() && text != lastEmittedText) {
                                lastEmittedText = text
                                partialsToEmit += text
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (t: Throwable) {
                            val msg = "Sherpa-ONNX 流式解码失败: ${t.message}"
                            val err = IllegalStateException(msg, t)
                            errorToEmit = AsrEvent.Error(msg, t)
                            failureToThrow = err
                            break
                        }
                    }
                }
            }
        }

        for (partial in partialsToEmit) {
            _events.tryEmit(AsrEvent.PartialResult(partial))
        }
        errorToEmit?.let { _events.tryEmit(it) }
        failureToThrow?.let { throw it }
    }

    override suspend fun finishSession(): Unit = withContext(Dispatchers.Default) {
        var finalTextToEmit: String? = null
        var errorToEmit: AsrEvent.Error? = null
        var failureToThrow: IllegalStateException? = null

        synchronized(sessionLock) {
            ensureLoadedLocked()
            val arch = loadedArchitecture
                ?: throw IllegalStateException("Sherpa-ONNX 架构未加载。")

            when (arch) {
                SherpaArchitecture.STREAMING_ZIPFORMER -> {
                    val handle = zipformerHandle
                        ?: throw IllegalStateException("Zipformer 会话句柄未加载。")
                    try {
                        repeat(4800) { pendingPcm.add(0) }
                        extractCompleteFbankFramesLocked()
                        val tailSegment = if (pendingFbankFrames.isEmpty()) {
                            null
                        } else {
                            val padded = Array(handle.chunkSizeT) { i ->
                                if (i < pendingFbankFrames.size) pendingFbankFrames[i] else FloatArray(NUM_MEL_BINS)
                            }
                            pendingFbankFrames.clear()
                            padded
                        }
                        handle.flushTail(tailSegment)
                        val finalText = handle.currentText()
                        if (finalText.isNotBlank()) {
                            finalTextToEmit = finalText
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        val msg = "Sherpa-ONNX 结束解码失败: ${t.message}"
                        errorToEmit = AsrEvent.Error(msg, t)
                        failureToThrow = IllegalStateException(msg, t)
                    } finally {
                        resetSessionBuffersLocked()
                    }
                }
                SherpaArchitecture.PARAFORMER -> {
                    val handle = paraformerHandle
                        ?: throw IllegalStateException("Paraformer 会话句柄未加载。")
                    try {
                        if (pendingPcm.isNotEmpty()) {
                            repeat(1600) { pendingPcm.add(0) }
                            extractCompleteFbankFramesLocked()
                            val frames = pendingFbankFrames.toList()
                            if (frames.isNotEmpty()) {
                                val finalText = handle.inferUtterance(frames)
                                if (finalText.isNotBlank()) {
                                    finalTextToEmit = finalText
                                }
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        val msg = "Sherpa-ONNX Paraformer 整句推理失败: ${t.message}"
                        errorToEmit = AsrEvent.Error(msg, t)
                        failureToThrow = IllegalStateException(msg, t)
                    } finally {
                        resetSessionBuffersLocked()
                    }
                }
            }
        }

        finalTextToEmit?.let { _events.tryEmit(AsrEvent.FinalResult(it)) }
        errorToEmit?.let { _events.tryEmit(it) }
        failureToThrow?.let { throw it }
    }

    override fun cancel() {
        synchronized(sessionLock) {
            resetSessionBuffersLocked()
        }
    }

    private fun ensureLoadedLocked() {
        val dir = assetDownloader.requireReady(ModelAssetGroup.SHERPA_ONNX)
        val manifest = assetDownloader.readInstalledManifest(ModelAssetGroup.SHERPA_ONNX)
        val targetArch = if (manifest != null) {
            val arch = SherpaArchitecture.fromIdOrThrow(manifest.architectureId)
            if (manifest.isStreaming == true && !arch.isStreaming) {
                throw ModelArchitectureMismatchException(
                    "严禁将非流式模型架构 [${arch.displayName}] 标称为流式 ASR，请重新安装或更正架构声明。"
                )
            }
            arch
        } else {
            SherpaArchitecture.STREAMING_ZIPFORMER
        }

        val requiredFiles = manifest?.requiredFiles?.takeIf { it.isNotEmpty() } ?: targetArch.requiredFiles
        val missing = requiredFiles.filter { name ->
            val f = File(dir, name)
            !f.exists() || f.length() <= 0L
        }
        if (missing.isNotEmpty()) {
            throw ModelAssetMissingException(ModelAssetGroup.SHERPA_ONNX, missing)
        }

        if (loadedArchitecture == targetArch &&
            ((targetArch == SherpaArchitecture.STREAMING_ZIPFORMER && zipformerHandle != null) ||
                (targetArch == SherpaArchitecture.PARAFORMER && paraformerHandle != null))
        ) {
            return
        }

        closeHandlesLocked()
        val tokensFileName = requiredFiles.firstOrNull { it.equals("tokens.txt", ignoreCase = true) } ?: "tokens.txt"
        val tokens = loadTokens(File(dir, tokensFileName))
        if (tokens.isEmpty()) {
            throw ModelArchitectureMismatchException("Sherpa-ONNX 词表 $tokensFileName 为空或无效。")
        }

        when (targetArch) {
            SherpaArchitecture.STREAMING_ZIPFORMER -> {
                zipformerHandle = backend.loadZipformer(dir, tokens, requiredFiles)
            }
            SherpaArchitecture.PARAFORMER -> {
                paraformerHandle = backend.loadParaformer(dir, tokens, requiredFiles)
            }
        }
        loadedArchitecture = targetArch
        resetSessionBuffersLocked()
    }

    private fun resetSessionBuffersLocked() {
        pendingPcm.clear()
        pendingFbankFrames.clear()
        lastEmittedText = ""
        zipformerHandle?.resetState()
    }

    private fun closeHandlesLocked() {
        zipformerHandle?.close()
        zipformerHandle = null
        paraformerHandle?.close()
        paraformerHandle = null
        loadedArchitecture = null
        pendingPcm.clear()
        pendingFbankFrames.clear()
        lastEmittedText = ""
    }

    private fun extractCompleteFbankFramesLocked() {
        val frameLen = 400 // 25ms @ 16kHz
        val hopLen = 160   // 10ms @ 16kHz
        while (pendingPcm.size >= frameLen) {
            val window = ShortArray(frameLen) { idx -> pendingPcm[idx] }
            repeat(hopLen) { pendingPcm.removeAt(0) }
            pendingFbankFrames += computeSingleFbankFrame(window)
        }
    }

    private val hannWindow by lazy {
        FloatArray(400) { n -> (0.5 - 0.5 * cos(2.0 * PI * n / 399.0)).toFloat() }
    }

    private val melFilters by lazy { buildMelFilterBank(512, NUM_MEL_BINS, 16000) }

    private fun computeSingleFbankFrame(window: ShortArray): FloatArray {
        val fftSize = 512
        val real = FloatArray(fftSize)
        val imag = FloatArray(fftSize)
        for (i in window.indices) {
            val curr = window[i].toFloat() / 32768f
            val prev = if (i > 0) window[i - 1].toFloat() / 32768f else 0f
            real[i] = (curr - 0.97f * prev) * hannWindow[i]
        }
        fftInPlace(real, imag)
        val powerBins = fftSize / 2 + 1
        val power = FloatArray(powerBins) { k -> real[k] * real[k] + imag[k] * imag[k] }
        return FloatArray(NUM_MEL_BINS) { m ->
            var sum = 1e-10f
            val filt = melFilters[m]
            for (k in 0 until powerBins) sum += power[k] * filt[k]
            ln(sum)
        }
    }

    private fun buildMelFilterBank(fftSize: Int, numMels: Int, sampleRate: Int): Array<FloatArray> {
        fun hzToMel(hz: Double) = 2595.0 * kotlin.math.log10(1.0 + hz / 700.0)
        fun melToHz(mel: Double) = 700.0 * (Math.pow(10.0, mel / 2595.0) - 1.0)
        val lowMel = hzToMel(20.0)
        val highMel = hzToMel(sampleRate / 2.0)
        val melPoints = DoubleArray(numMels + 2) { i ->
            melToHz(lowMel + (highMel - lowMel) * i / (numMels + 1))
        }
        val bins = IntArray(numMels + 2) { i ->
            kotlin.math.floor((fftSize + 1) * melPoints[i] / sampleRate).toInt()
        }
        val powerBins = fftSize / 2 + 1
        return Array(numMels) { m ->
            FloatArray(powerBins).also { f ->
                val left = bins[m]; val center = bins[m + 1]; val right = bins[m + 2]
                for (k in left until center) {
                    if (k in 0 until powerBins && center > left) {
                        f[k] = (k - left).toFloat() / (center - left)
                    }
                }
                for (k in center until right) {
                    if (k in 0 until powerBins && right > center) {
                        f[k] = (right - k).toFloat() / (right - center)
                    }
                }
            }
        }
    }

    private fun fftInPlace(real: FloatArray, imag: FloatArray) {
        val n = real.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
            j = j xor bit
            if (i < j) {
                val tr = real[i]; real[i] = real[j]; real[j] = tr
                val ti = imag[i]; imag[i] = imag[j]; imag[j] = ti
            }
        }
        var len = 2
        while (len <= n) {
            val ang = -2.0 * PI / len
            val wLenR = cos(ang).toFloat()
            val wLenI = sin(ang).toFloat()
            for (i in 0 until n step len) {
                var wR = 1f; var wI = 0f
                for (k in 0 until len / 2) {
                    val uR = real[i + k]; val uI = imag[i + k]
                    val vR = real[i + k + len / 2] * wR - imag[i + k + len / 2] * wI
                    val vI = real[i + k + len / 2] * wI + imag[i + k + len / 2] * wR
                    real[i + k] = uR + vR; imag[i + k] = uI + vI
                    real[i + k + len / 2] = uR - vR; imag[i + k + len / 2] = uI - vI
                    val nextWR = wR * wLenR - wI * wLenI
                    wI = wR * wLenI + wI * wLenR
                    wR = nextWR
                }
            }
            len = len shl 1
        }
    }

    override fun close() {
        synchronized(sessionLock) {
            closeHandlesLocked()
        }
    }

    private class OrtSherpaSessionBackend : SherpaSessionBackend {
        override fun loadZipformer(dir: File, tokens: List<String>): ZipformerSessionHandle =
            loadZipformer(dir, tokens, emptyList())

        override fun loadZipformer(
            dir: File,
            tokens: List<String>,
            requiredFiles: List<String>
        ): ZipformerSessionHandle {
            val encFile = resolveRoleFile(dir, requiredFiles, "encoder", listOf("encoder.int8.onnx", "encoder.onnx"))
            val decFile = resolveRoleFile(dir, requiredFiles, "decoder", listOf("decoder.int8.onnx", "decoder.onnx"))
            val joinFile = resolveRoleFile(dir, requiredFiles, "joiner", listOf("joiner.int8.onnx", "joiner.onnx"))

            val env = OrtEnvironment.getEnvironment()
            return OrtSession.SessionOptions().use { opts ->
                var enc: OrtSession? = null
                var dec: OrtSession? = null
                var join: OrtSession? = null
                try {
                    enc = env.createSession(encFile.absolutePath, opts)
                    dec = env.createSession(decFile.absolutePath, opts)
                    join = env.createSession(joinFile.absolutePath, opts)
                    OrtZipformerSessionHandle(env, enc, dec, join, tokens)
                } catch (t: Throwable) {
                    join?.close()
                    dec?.close()
                    enc?.close()
                    throw t
                }
            }
        }

        override fun loadParaformer(dir: File, tokens: List<String>): ParaformerSessionHandle =
            loadParaformer(dir, tokens, emptyList())

        override fun loadParaformer(
            dir: File,
            tokens: List<String>,
            requiredFiles: List<String>
        ): ParaformerSessionHandle {
            val modelFile = resolveParaformerFile(dir, requiredFiles)
            val env = OrtEnvironment.getEnvironment()
            val model = OrtSession.SessionOptions().use { opts ->
                env.createSession(modelFile.absolutePath, opts)
            }
            return OrtParaformerSessionHandle(env, model, tokens)
        }

        private fun resolveRoleFile(
            dir: File,
            requiredFiles: List<String>,
            keyword: String,
            fallbacks: List<String>
        ): File {
            val fromManifest = requiredFiles.firstOrNull {
                it.contains(keyword, ignoreCase = true) && it.endsWith(".onnx", ignoreCase = true)
            }?.let { File(dir, it) }
            if (fromManifest != null && fromManifest.isFile) {
                return fromManifest
            }
            for (candidate in fallbacks) {
                val f = File(dir, candidate)
                if (f.isFile) return f
            }
            val missingName = fromManifest?.name ?: fallbacks.first()
            throw ModelAssetMissingException(ModelAssetGroup.SHERPA_ONNX, listOf(missingName))
        }

        private fun resolveParaformerFile(dir: File, requiredFiles: List<String>): File {
            val fromManifest = requiredFiles.firstOrNull {
                it.endsWith(".onnx", ignoreCase = true)
            }?.let { File(dir, it) }
            if (fromManifest != null && fromManifest.isFile) {
                return fromManifest
            }
            for (candidate in listOf("model.onnx", "model.int8.onnx")) {
                val f = File(dir, candidate)
                if (f.isFile) return f
            }
            throw ModelAssetMissingException(ModelAssetGroup.SHERPA_ONNX, listOf("model.onnx"))
        }

        override fun close() = Unit
    }

    private class OrtZipformerSessionHandle(
        private val env: OrtEnvironment,
        private val encoderSession: OrtSession,
        private val decoderSession: OrtSession,
        private val joinerSession: OrtSession,
        private val tokens: List<String>
    ) : ZipformerSessionHandle {

        private val stateTensors = linkedMapOf<String, StateBuffer>()
        private val hypothesis = mutableListOf<Long>()

        private val encMeta = encoderSession.metadata.customMetadata
        override val chunkStepFrames: Int = encMeta["decode_chunk_len"]?.toIntOrNull() ?: 32
        override val chunkSizeT: Int = encMeta["T"]?.toIntOrNull() ?: (chunkStepFrames + 7)
        private val contextSize: Int = decoderSession.metadata.customMetadata["context_size"]?.toIntOrNull() ?: 2

        private data class StateBuffer(
            val shape: LongArray,
            val isInt64: Boolean,
            var floatData: FloatArray? = null,
            var longData: LongArray? = null
        )

        init {
            resetState()
        }

        override fun resetState() {
            hypothesis.clear()
            repeat(contextSize) { hypothesis.add(0L) }
            stateTensors.clear()

            for ((name, nodeInfo) in encoderSession.inputInfo) {
                if (name == "x") continue
                val tInfo = nodeInfo.info as? TensorInfo ?: continue
                val concreteShape = LongArray(tInfo.shape.size) { idx ->
                    val d = tInfo.shape[idx]
                    if (d <= 0L) 1L else d
                }
                var total = 1
                for (d in concreteShape) total *= d.toInt()
                val isInt64 = tInfo.type == OnnxJavaType.INT64
                stateTensors[name] = if (isInt64) {
                    StateBuffer(concreteShape, isInt64 = true, longData = LongArray(total))
                } else {
                    StateBuffer(concreteShape, isInt64 = false, floatData = FloatArray(total))
                }
            }
        }

        override fun decodeChunk(segment: Array<FloatArray>) {
            val flatX = FloatArray(chunkSizeT * NUM_MEL_BINS)
            for (t in 0 until chunkSizeT) {
                System.arraycopy(segment[t], 0, flatX, t * NUM_MEL_BINS, NUM_MEL_BINS)
            }

            val createdTensors = mutableListOf<OnnxTensor>()
            val encInputs = linkedMapOf<String, OnnxTensor>()
            try {
                val xTensor = OnnxTensor.createTensor(
                    env,
                    FloatBuffer.wrap(flatX),
                    longArrayOf(1L, chunkSizeT.toLong(), NUM_MEL_BINS.toLong())
                )
                createdTensors += xTensor
                encInputs["x"] = xTensor

                for ((name, buf) in stateTensors) {
                    val tensor = if (buf.isInt64) {
                        OnnxTensor.createTensor(env, LongBuffer.wrap(buf.longData!!), buf.shape)
                    } else {
                        OnnxTensor.createTensor(env, FloatBuffer.wrap(buf.floatData!!), buf.shape)
                    }
                    createdTensors += tensor
                    encInputs[name] = tensor
                }

                val encoderOutFrames: Array<FloatArray>
                encoderSession.run(encInputs).use { results ->
                    @Suppress("UNCHECKED_CAST")
                    val encOut3d = results[0].value as Array<Array<FloatArray>>
                    encoderOutFrames = encOut3d[0]

                    val outNames = encoderSession.outputNames.toList()
                    for (i in 1 until outNames.size) {
                        val outName = outNames[i]
                        val stateKey = outName.removePrefix("new_")
                        val targetBuf = stateTensors[stateKey] ?: continue
                        val outTensor = results[i] as? OnnxTensor ?: continue
                        if (targetBuf.isInt64) {
                            val lb = outTensor.longBuffer
                            val dst = targetBuf.longData!!
                            lb.rewind()
                            lb.get(dst, 0, minOf(dst.size, lb.remaining()))
                        } else {
                            val fb = outTensor.floatBuffer
                            val dst = targetBuf.floatData!!
                            fb.rewind()
                            fb.get(dst, 0, minOf(dst.size, fb.remaining()))
                        }
                    }
                }

                val blankId = 0L
                for (encFrame in encoderOutFrames) {
                    var emitted = 0
                    while (emitted < 4) {
                        val ctx = LongArray(contextSize) { i ->
                            hypothesis[hypothesis.size - contextSize + i]
                        }
                        val yTensor = OnnxTensor.createTensor(
                            env,
                            LongBuffer.wrap(ctx),
                            longArrayOf(1L, contextSize.toLong())
                        )
                        val decOut = try {
                            decoderSession.run(mapOf(decoderSession.inputNames.first() to yTensor)).use { res ->
                                @Suppress("UNCHECKED_CAST")
                                (res[0].value as Array<FloatArray>)[0]
                            }
                        } finally {
                            yTensor.close()
                        }

                        val encT = OnnxTensor.createTensor(
                            env,
                            FloatBuffer.wrap(encFrame),
                            longArrayOf(1L, encFrame.size.toLong())
                        )
                        val decT = OnnxTensor.createTensor(
                            env,
                            FloatBuffer.wrap(decOut),
                            longArrayOf(1L, decOut.size.toLong())
                        )
                        val bestId = try {
                            val jInputs = mapOf(
                                joinerSession.inputNames.elementAt(0) to encT,
                                joinerSession.inputNames.elementAt(1) to decT
                            )
                            joinerSession.run(jInputs).use { res ->
                                @Suppress("UNCHECKED_CAST")
                                val logits = (res[0].value as Array<FloatArray>)[0]
                                argmax(logits).toLong()
                            }
                        } finally {
                            encT.close()
                            decT.close()
                        }

                        if (bestId == blankId) break
                        hypothesis.add(bestId)
                        emitted++
                    }
                }
            } finally {
                createdTensors.forEach { it.close() }
            }
        }

        override fun flushTail(tailSegment: Array<FloatArray>?) {
            if (tailSegment != null) {
                decodeChunk(tailSegment)
            }
        }

        override fun currentText(): String = decodeTokenIds(
            tokenIds = hypothesis.drop(contextSize).map { it.toInt() },
            tokens = tokens
        )

        override fun close() {
            encoderSession.close()
            decoderSession.close()
            joinerSession.close()
        }
    }

    private class OrtParaformerSessionHandle(
        private val env: OrtEnvironment,
        private val modelSession: OrtSession,
        private val tokens: List<String>
    ) : ParaformerSessionHandle {

        private val inputNames = modelSession.inputNames.toList()
        private val speechInputName: String
        private val lengthInputName: String
        private val modelMeta: ParaformerModelMetadata

        init {
            if (inputNames.size < 2) {
                throw ModelArchitectureMismatchException(
                    "Paraformer model.onnx 至少需要 2 个输入节点 (speech, speech_lengths)，实际: $inputNames"
                )
            }
            speechInputName = inputNames.firstOrNull { it.contains("speech", ignoreCase = true) && !it.contains("len", ignoreCase = true) }
                ?: inputNames[0]
            lengthInputName = inputNames.firstOrNull { it != speechInputName && it.contains("len", ignoreCase = true) }
                ?: inputNames[1]

            val speechInfo = modelSession.inputInfo[speechInputName]?.info as? TensorInfo
                ?: throw ModelArchitectureMismatchException("Paraformer 输入节点 '$speechInputName' 不是张量。")
            if (speechInfo.shape.size != 3) {
                throw ModelArchitectureMismatchException(
                    "Paraformer 输入 '$speechInputName' 必须为 3D 张量 [B, T, D]，实际维度: ${speechInfo.shape.contentToString()}"
                )
            }
            val lengthInfo = modelSession.inputInfo[lengthInputName]?.info as? TensorInfo
                ?: throw ModelArchitectureMismatchException("Paraformer 输入节点 '$lengthInputName' 不是张量。")

            val meta = modelSession.metadata.customMetadata
            val defaultLfrM = meta["lfr_window_size"]?.toIntOrNull()?.coerceAtLeast(1) ?: 7
            val defaultLfrN = meta["lfr_window_shift"]?.toIntOrNull()?.coerceAtLeast(1) ?: 6
            val rawLastDim = speechInfo.shape[2].toInt()
            val expectedDim = if (rawLastDim > 0) rawLastDim else defaultLfrM * NUM_MEL_BINS
            if (expectedDim % NUM_MEL_BINS != 0) {
                throw ModelArchitectureMismatchException(
                    "Paraformer 输入特征维度 ($expectedDim) 与 80 维 Fbank 不兼容。"
                )
            }
            val effectiveLfrM = expectedDim / NUM_MEL_BINS
            val effectiveLfrN = if (effectiveLfrM == 1) 1 else defaultLfrN

            val negMean = parseFloatArrayMetadata(meta["neg_mean"], expectedDim)
            val invStddev = parseFloatArrayMetadata(meta["inv_stddev"], expectedDim)

            modelMeta = ParaformerModelMetadata(
                featureDim = expectedDim,
                lengthIsInt64 = lengthInfo.type != OnnxJavaType.INT32,
                lfrWindowSize = effectiveLfrM,
                lfrWindowShift = effectiveLfrN,
                negMean = negMean,
                invStddev = invStddev
            )
        }

        override fun inferUtterance(fbankFrames: List<FloatArray>): String {
            val stacked = applyLfrAndCmvn(
                fbankFrames = fbankFrames,
                lfrWindowSize = modelMeta.lfrWindowSize,
                lfrWindowShift = modelMeta.lfrWindowShift,
                negMean = modelMeta.negMean,
                invStddev = modelMeta.invStddev
            )
            if (stacked.isEmpty()) return ""

            val numFrames = stacked.size
            val featDim = modelMeta.featureDim
            val flatFeatures = FloatArray(numFrames * featDim)
            for (t in 0 until numFrames) {
                System.arraycopy(stacked[t], 0, flatFeatures, t * featDim, featDim)
            }

            val speechTensor = OnnxTensor.createTensor(
                env,
                FloatBuffer.wrap(flatFeatures),
                longArrayOf(1L, numFrames.toLong(), featDim.toLong())
            )
            val lengthTensor = if (modelMeta.lengthIsInt64) {
                OnnxTensor.createTensor(env, LongBuffer.wrap(longArrayOf(numFrames.toLong())), longArrayOf(1L))
            } else {
                OnnxTensor.createTensor(env, IntBuffer.wrap(intArrayOf(numFrames)), longArrayOf(1L))
            }

            try {
                val inputs = mapOf(
                    speechInputName to speechTensor,
                    lengthInputName to lengthTensor
                )
                modelSession.run(inputs).use { results ->
                    val rawOut = results[0].value
                    val tokenIds: List<Int> = when (rawOut) {
                        is Array<*> -> {
                            val first = rawOut.firstOrNull()
                            when (first) {
                                is Array<*> -> {
                                    @Suppress("UNCHECKED_CAST")
                                    val logits = rawOut[0] as Array<FloatArray>
                                    logits.map { argmax(it) }
                                }
                                is LongArray -> first.map { it.toInt() }
                                is IntArray -> first.toList()
                                else -> throw ModelArchitectureMismatchException(
                                    "Paraformer 输出张量格式不支持: ${first?.javaClass?.name}"
                                )
                            }
                        }
                        else -> throw ModelArchitectureMismatchException(
                            "Paraformer 输出张量维度异常: ${rawOut?.javaClass?.name}"
                        )
                    }
                    return decodeParaformerTokenIds(tokenIds, tokens)
                }
            } finally {
                speechTensor.close()
                lengthTensor.close()
            }
        }

        override fun close() {
            modelSession.close()
        }

        private fun parseFloatArrayMetadata(raw: String?, expectedLen: Int): FloatArray? {
            if (raw.isNullOrBlank()) return null
            val parts = raw.split(',').mapNotNull { it.trim().toFloatOrNull() }
            return if (parts.size == expectedLen) parts.toFloatArray() else null
        }
    }

    companion object {
        internal const val NUM_MEL_BINS = 80
        private val SKIPPED_SPECIAL_TOKENS = setOf(
            "<blank>", "<pad>", "<s>", "</s>", "<unk>", "<sos/eos>", "<sos>", "<eos>"
        )

        internal fun loadTokens(tokensFile: File): List<String> =
            tokensFile.readLines().mapNotNull { line ->
                val parts = line.trim().split(Regex("\\s+"))
                parts.firstOrNull()?.takeIf { it.isNotEmpty() }
            }

        internal fun applyLfrAndCmvn(
            fbankFrames: List<FloatArray>,
            lfrWindowSize: Int = 7,
            lfrWindowShift: Int = 6,
            negMean: FloatArray? = null,
            invStddev: FloatArray? = null
        ): List<FloatArray> {
            if (fbankFrames.isEmpty()) return emptyList()
            val featBins = fbankFrames.first().size
            val m = lfrWindowSize.coerceAtLeast(1)
            val n = lfrWindowShift.coerceAtLeast(1)
            val tLen = fbankFrames.size
            val leftPad = (m - 1) / 2
            val padded = ArrayList<FloatArray>(tLen + leftPad)
            repeat(leftPad) { padded.add(fbankFrames[0]) }
            padded.addAll(fbankFrames)

            val totalPadded = padded.size
            val outLen = ((tLen + n - 1) / n).coerceAtLeast(1)
            val outDim = featBins * m
            val result = ArrayList<FloatArray>(outLen)

            for (i in 0 until outLen) {
                val start = i * n
                val vec = FloatArray(outDim)
                for (w in 0 until m) {
                    val srcIdx = (start + w).coerceAtMost(totalPadded - 1)
                    System.arraycopy(padded[srcIdx], 0, vec, w * featBins, featBins)
                }
                if (negMean != null && invStddev != null &&
                    negMean.size == outDim && invStddev.size == outDim
                ) {
                    for (d in 0 until outDim) {
                        vec[d] = (vec[d] + negMean[d]) * invStddev[d]
                    }
                }
                result.add(vec)
            }
            return result
        }

        internal fun decodeParaformerTokenIds(tokenIds: List<Int>, tokens: List<String>): String {
            val filtered = mutableListOf<Int>()
            for (id in tokenIds) {
                val sym = tokens.getOrNull(id) ?: continue
                if (sym == "</s>") break
                if (sym !in SKIPPED_SPECIAL_TOKENS) {
                    filtered += id
                }
            }
            return decodeTokenIds(filtered, tokens)
        }

        internal fun decodeTokenIds(tokenIds: List<Int>, tokens: List<String>): String {
            val sb = StringBuilder()
            for (id in tokenIds) {
                val sym = tokens.getOrNull(id).orEmpty()
                if (sym.isEmpty() || sym in SKIPPED_SPECIAL_TOKENS) continue
                val clean = sym.replace("▁", " ")
                if (clean.endsWith("@@")) {
                    sb.append(clean.removeSuffix("@@"))
                } else {
                    sb.append(clean)
                }
            }
            return sb.toString().trim()
        }

        private fun argmax(logits: FloatArray): Int {
            var maxIdx = 0
            var maxVal = Float.NEGATIVE_INFINITY
            for (i in logits.indices) {
                if (logits[i] > maxVal) {
                    maxVal = logits[i]
                    maxIdx = i
                }
            }
            return maxIdx
        }
    }
}
