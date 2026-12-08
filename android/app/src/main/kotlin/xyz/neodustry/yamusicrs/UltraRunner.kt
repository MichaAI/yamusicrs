package xyz.neodustry.yamusicrs

import android.content.Context
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.Environment
import com.google.ai.edge.litert.TensorBuffer
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import uniffi.yamusic_android.LyricLine
import uniffi.yamusic_android.LyricsData
import uniffi.yamusic_android.UltraJoint
import uniffi.yamusic_android.UltraMetadata
import uniffi.yamusic_android.UltraPhrases
import uniffi.yamusic_android.UltraToken
import uniffi.yamusic_android.ultraAlign
import uniffi.yamusic_android.ultraRecognize
import kotlin.math.exp
import kotlin.math.ln

private const val SAMPLES = 160_000
private const val FRAMES = 125
private const val FRAME_MS = 80
private const val CHANNELS = 640
private const val BLANK = 8192
private const val VOCAB = BLANK + 1
private const val PREDICTOR_STATE = 2 * CHANNELS

internal class UltraRunner(private val context: Context, private val model: UltraModel) {
    private val environment by lazy {
        Environment.create(mapOf(Environment.Option.DispatchLibraryDir to context.applicationInfo.nativeLibraryDir))
    }

    private fun compile(name: String): CompiledModel =
        CompiledModel.create(File(model.directory, name).path, NeuralAccelerator.Tpu.liteRtOptions(), environment)

    fun run(
        path: String, metadata: UltraMetadata, reference: LyricsData?, align: Boolean, progress: (UInt) -> Unit,
    ): LyricsData? {
        check(tensorG4Supported && model.installed()) { "Импортируйте сборку Parakeet Ultra для Tensor G4" }
        val tokenizer = UltraTokenizer(File(model.directory, "tokenizer.json"))
        compile("mel.tflite").use { mel ->
            compile("encoder.tflite").use { encoder ->
                compile("decoder.tflite").use { decoder ->
                    Invocation(mel, "serving_default", listOf("audio", "n_valid"),
                        listOf("features", "mel_mask", "frame_mask")).use { features ->
                        Invocation(encoder, "serving_default", listOf("features", "mel_mask"), listOf("enc")).use { encode ->
                            Invocation(decoder, "predict", listOf("token", "h", "c"), listOf("dec_out", "h_out", "c_out")).use { predict ->
                                Invocation(decoder, "joint", listOf("enc_frame", "dec_out"), listOf("logits")).use { joint ->
                                    return decode(path, metadata, reference, align, tokenizer, features, encode, predict, joint, progress)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun decode(
        path: String, metadata: UltraMetadata, reference: LyricsData?, align: Boolean, tokenizer: UltraTokenizer,
        features: Invocation, encode: Invocation, predict: Invocation, joint: Invocation, progress: (UInt) -> Unit,
    ): LyricsData? {
        val windows = mutableListOf<EncoderWindow>()
        val recognized = mutableListOf<TimedWord>()
        val phrases = if (align) null else {
            val fragments = reference?.lines.orEmpty().asSequence().map { it.text }
                .distinct().take(16).map(tokenizer::encode).toList()
            UltraPhrases(
                tokenizer.encode(metadata.title), metadata.artists.map(tokenizer::encode),
                tokenizer.encode(metadata.album), tokenizer.encode(metadata.genre), fragments, emptyList(),
            )
        }
        val recurring = linkedMapOf<String, Int>()
        RandomAccessFile(path, "r").use { pcm ->
            val total = pcm.length() / Float.SIZE_BYTES
            val bytes = ByteBuffer.allocate(SAMPLES * Float.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
            val samples = FloatArray(SAMPLES)
            var offset = 0L
            while (offset < total) {
                val count = minOf(SAMPLES.toLong(), total - offset).toInt()
                if (count < 320) break
                pcm.readFully(bytes.array(), 0, count * Float.SIZE_BYTES)
                bytes.asFloatBuffer().get(samples, 0, count)
                samples.fill(0f, count)
                features.inputs.getValue("audio").writeFloat(samples)
                features.inputs.getValue("n_valid").writeInt(intArrayOf(count))
                features.run()
                val mask = features.outputs.getValue("frame_mask").readFloat()
                val valid = mask.take(FRAMES).count { it > 0f }
                if (valid > 0) {
                    encode.inputs.getValue("features").writeFloat(features.outputs.getValue("features").readFloat())
                    encode.inputs.getValue("mel_mask").writeFloat(features.outputs.getValue("mel_mask").readFloat().copyOf(1000))
                    encode.run()
                    val at = offset * 1000 / 16_000
                    val window = EncoderWindow(at, valid, encode.outputs.getValue("enc").readFloat())
                    if (phrases == null) {
                        windows += window
                    } else {
                        val tdt = Joint(listOf(window), predict, joint, tokenizer.controls)
                        val choruses = recurring.asSequence().filter { it.value >= 2 }.take(12)
                            .map { tokenizer.encode(it.key) }.toList()
                        val tokens = ultraRecognize(valid.toUInt(), phrases.copy(choruses = choruses), tdt)
                        tdt.failure?.let { throw it }
                        val words = tokenizer.words(tokens, at)
                        recognized += words
                        for (phrase in words.windowed(4).map { span -> span.joinToString(" ") { it.text.lowercase() } }.distinct()) {
                            recurring[phrase] = recurring.getOrDefault(phrase, 0) + 1
                        }
                    }
                }
                offset += count
                progress((offset * (if (align) 5 else 100) / total).toUInt())
            }
        }
        val lines = if (align) {
            alignUltraLines(checkNotNull(reference).lines, windows, tokenizer) { frames, expected ->
                var reported = 5u
                val tdt = Joint(windows, predict, joint, tokenizer.controls, expected) { frame ->
                    val percent = (5 + frame.toLong() * 95 / frames).toUInt()
                    if (percent > reported) {
                        reported = percent
                        progress(percent)
                    }
                }
                ultraAlign(frames.toUInt(), expected, tdt).also { tdt.failure?.let { error -> throw error } }
            }
        } else {
            splitGigaLyrics(recognized)
        }
        progress(100u)
        return lines.takeIf { it.isNotEmpty() }?.let { LyricsData(true, it) }
    }
}

internal data class EncoderWindow(val startMs: Long, val frames: Int, val hidden: FloatArray)

private class Invocation(
    val model: CompiledModel, val signature: String, inputs: List<String>, outputs: List<String>,
) : AutoCloseable {
    private val allocated = mutableListOf<TensorBuffer>()
    val inputs: Map<String, TensorBuffer>
    val outputs: Map<String, TensorBuffer>

    init {
        try {
            this.inputs = inputs.associateWith { model.createInputBuffer(it, signature).also(allocated::add) }
            this.outputs = outputs.associateWith { model.createOutputBuffer(it, signature).also(allocated::add) }
        } catch (error: Exception) {
            close()
            throw error
        }
    }

    fun run() = model.run(inputs, outputs, signature)
    override fun close() = allocated.asReversed().forEach { it.close() }
}

private data class Prediction(val decoded: FloatArray, val h: FloatArray, val c: FloatArray)

private class Joint(
    val windows: List<EncoderWindow>, val predict: Invocation, val joint: Invocation, val controls: IntArray,
    val reference: List<UInt> = emptyList(),
    val onFrame: (Int) -> Unit = {},
) : UltraJoint {
    var failure: Exception? = null
        private set
    private var freePrefix = -1
    private var freePrediction: Prediction? = null
    private val forced = mutableListOf<Prediction>()
    private val frameValues = FloatArray(CHANNELS)
    private var lastFrame = -1
    private var windowIndex = 0
    private var windowStartFrame = 0
    private var lastPrediction: Prediction? = null

    private fun predict(id: Int, prior: Prediction?): Prediction {
        predict.inputs.getValue("token").writeInt(intArrayOf(id))
        predict.inputs.getValue("h").writeFloat(prior?.h ?: FloatArray(PREDICTOR_STATE))
        predict.inputs.getValue("c").writeFloat(prior?.c ?: FloatArray(PREDICTOR_STATE))
        predict.run()
        return Prediction(predict.outputs.getValue("dec_out").readFloat(),
            predict.outputs.getValue("h_out").readFloat(), predict.outputs.getValue("c_out").readFloat())
    }

    private fun logits(frame: Int, prediction: Prediction): FloatArray {
        if (lastFrame != frame) {
            while (frame - windowStartFrame >= windows[windowIndex].frames) {
                windowStartFrame += windows[windowIndex++].frames
            }
            val localFrame = frame - windowStartFrame
            windows[windowIndex].hidden.copyInto(frameValues,
                startIndex = localFrame * CHANNELS, endIndex = (localFrame + 1) * CHANNELS)
            joint.inputs.getValue("enc_frame").writeFloat(frameValues)
            lastFrame = frame
            onFrame(frame)
        }
        if (lastPrediction !== prediction) {
            joint.inputs.getValue("dec_out").writeFloat(prediction.decoded)
            lastPrediction = prediction
        }
        joint.run()
        val output = joint.outputs.getValue("logits").readFloat()
        check(output.size >= VOCAB + 5) { "Несовместимый выход декодера Ultra" }
        return output
    }

    override fun recognitionLogits(frame: UInt, prefix: UInt, lastToken: UInt?): ByteArray = try {
        if (freePrefix != prefix.toInt()) {
            freePrediction = predict(lastToken?.toInt() ?: BLANK, freePrediction)
            freePrefix = prefix.toInt()
        }
        val scores = logits(frame.toInt(), checkNotNull(freePrediction))
        maskUltraControlTokens(scores, controls)
        ByteBuffer.allocate((VOCAB + 5) * Float.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN).apply {
            asFloatBuffer().put(scores, 0, VOCAB + 5)
        }.array()
    } catch (error: Exception) {
        failure = error
        ByteArray(0)
    }

    override fun alignmentScores(frame: UInt, prefix: UInt, next: UInt?): List<Float> = try {
        val index = prefix.toInt()
        while (forced.size <= index) {
            val id = reference.getOrNull(forced.size - 1)?.toInt() ?: BLANK
            forced += predict(id, forced.lastOrNull())
        }
        val scores = logits(frame.toInt(), forced[index])
        val tokenNorm = logSum(scores, 0, VOCAB)
        val durationNorm = logSum(scores, VOCAB, VOCAB + 5)
        buildList {
            add(scores[BLANK] - tokenNorm)
            add(next?.let { scores[it.toInt()] - tokenNorm } ?: Float.NEGATIVE_INFINITY)
            for (i in VOCAB until VOCAB + 5) add(scores[i] - durationNorm)
        }
    } catch (error: Exception) {
        failure = error
        emptyList()
    }

    private fun logSum(values: FloatArray, from: Int, to: Int): Float {
        var max = Float.NEGATIVE_INFINITY
        for (i in from until to) max = maxOf(max, values[i])
        var sum = 0.0
        for (i in from until to) sum += exp((values[i] - max).toDouble())
        return max + ln(sum).toFloat()
    }
}

internal fun maskUltraControlTokens(scores: FloatArray, controls: IntArray) {
    for (control in controls) {
        if (control in 0 until BLANK) scores[control] = Float.NEGATIVE_INFINITY
    }
}

private data class ReferenceWord(val line: Int, val offset: Int, val firstToken: Int)

internal fun alignUltraLines(
    lines: List<LyricLine>, windows: List<EncoderWindow>, tokenizer: UltraTokenizer,
    align: (Int, List<UInt>) -> List<UltraToken>,
): List<LyricLine> {
    val tokens = mutableListOf<UInt>()
    val words = mutableListOf<ReferenceWord>()
    val wordPattern = Regex("\\S+")
    for ((line, value) in lines.withIndex()) {
        for (match in wordPattern.findAll(value.text)) {
            val pieces = tokenizer.encodeWord(match.value)
            check(pieces.isNotEmpty() && 0u !in pieces) {
                "Слово «${match.value}» в строке ${line + 1} содержит символы вне словаря"
            }
            words += ReferenceWord(line, match.range.first, tokens.size)
            tokens += pieces
        }
    }
    val frameTimes = LongArray(windows.sumOf { it.frames })
    check(tokens.isNotEmpty() && frameTimes.isNotEmpty()) { "Для разметки нужны текст и аудио" }
    var frameIndex = 0
    for (window in windows) {
        for (localFrame in 0 until window.frames) {
            frameTimes[frameIndex++] = window.startMs + FRAME_MS * localFrame
        }
    }
    val aligned = align(frameTimes.size, tokens)
    check(aligned.size == tokens.size) { "Не удалось выровнять все слова по аудио" }
    return words.groupBy { it.line }.map { (line, wordsInLine) ->
        val times = wordsInLine.map { frameTimes[aligned[it.firstToken].startFrame.toInt()].toULong() }
        LyricLine(times.first(), lines[line].text, times, wordsInLine.map { it.offset.toUInt() })
    }
}
