package xyz.neodustry.yamusicrs

import android.content.Context
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.Environment
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import uniffi.yamusic_android.LyricsData

/** GigaAM-v4 CTC E2E with a log-mel front end in both LiteRT builds. */
internal class GigaAm(private val context: Context) {
    private val tpuWeights = NeuralModelFile(
        File(context.filesDir, "models/gigaam-v4-ctc/gigaam-v4-g4.tflite"),
        491_055_776L,
        "1c38b8d7d5aaa31a7fbbb5720cfda0096fe529048cd570ceeb7e35a0e96c6837",
        "https://huggingface.co/MichaaAI/gigaam-v4-ctc-litert-g4/resolve/4cb4a1f46cc1a32e174aabc2e61c06c69f6ff7c1/gigaam-v4-g4.tflite",
    )

    private val cpuWeights = NeuralModelFile(
        File(context.filesDir, "models/gigaam-v4-ctc/gigaam-v4-cpu-int8.tflite"),
        247_375_840L,
        "46c25b9f705eae360fb5fe90e48390d6df4da41f037ecc5bef3f900e9e7190fc",
        "https://huggingface.co/MichaaAI/gigaam-v4-ctc-litert-g4/resolve/fc43e2340ea42d51459da48c97bf03d739fd91d8/gigaam-v4-cpu-int8.tflite",
    )

    fun weights(accelerator: NeuralAccelerator): NeuralModelFile = when (accelerator) {
        NeuralAccelerator.Tpu -> tpuWeights
        NeuralAccelerator.Cpu -> cpuWeights
        NeuralAccelerator.Gpu -> error("Для GigaAM нет сборки GPU")
    }

    private val environment by lazy {
        Environment.create(mapOf(
            Environment.Option.DispatchLibraryDir to context.applicationInfo.nativeLibraryDir
        ))
    }
    private var loaded: Pair<NeuralAccelerator, CompiledModel>? = null

    @Synchronized
    fun delete(accelerator: NeuralAccelerator) {
        loaded?.takeIf { it.first == accelerator }?.let {
            loaded = null
            it.second.close()
        }
        weights(accelerator).delete()
    }

    private fun load(accelerator: NeuralAccelerator): CompiledModel {
        loaded?.let { (active, model) ->
            if (active == accelerator) return model
            model.close()
            loaded = null
        }
        return CompiledModel.create(weights(accelerator).file.path, accelerator.liteRtOptions(), environment).also {
            loaded = accelerator to it
        }
    }

    @Synchronized
    fun transcribe(path: String, accelerator: NeuralAccelerator, progress: (UInt) -> Unit): LyricsData? {
        val unavailable = NeuralVariant.GigaCtc.unavailableReason(accelerator)
        check(unavailable == null) { unavailable.orEmpty() }
        check(weights(accelerator).installed()) { "Загрузите GigaAM в настройках «Нейросети»" }
        val compiled = load(accelerator)
        val tokens = context.assets.open("gigaam-v4-tokens.txt").bufferedReader().useLines { rows ->
            rows.mapIndexed { index, row ->
                check(row.substringAfterLast(' ').toInt() == index) { "Некорректный словарь GigaAM" }
                row.substringBeforeLast(' ').replace('▁', ' ')
            }.toList()
        }
        check(tokens.size == CLASS_COUNT && tokens.last() == "<blk>") { "Несовместимый словарь GigaAM" }
        return compiled.createInputBuffer("args_0").use { waveform ->
            compiled.createInputBuffer("args_1").use { length ->
                compiled.createOutputBuffers().single().use { output ->
                    transcribeAudio(path, tokens, progress) { samples, frames ->
                        waveform.writeFloat(samples)
                        length.writeInt(intArrayOf(frames))
                        compiled.run(listOf(waveform, length), listOf(output))
                        output.readFloat()
                    }
                }
            }
        }
    }

    private fun transcribeAudio(
        path: String,
        tokens: List<String>,
        progress: (UInt) -> Unit,
        infer: (FloatArray, Int) -> FloatArray,
    ): LyricsData? {
        val words = mutableListOf<TimedWord>()
        RandomAccessFile(path, "r").use { audio ->
            val total = audio.length() / Float.SIZE_BYTES
            val buffer = ByteBuffer.allocate(MAX_SAMPLES * Float.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
            val samples = FloatArray(MAX_SAMPLES)
            var start = 0L
            while (start < total) {
                val count = minOf(total - start, MAX_SAMPLES.toLong()).toInt()
                audio.seek(start * Float.SIZE_BYTES)
                audio.readFully(buffer.array(), 0, count * Float.SIZE_BYTES)
                buffer.asFloatBuffer().get(samples, 0, count)
                val end = if (start + count == total) count else quietBoundary(samples)
                if (end >= SAMPLE_RATE / 10) {
                    samples.fill(0f, end)
                    val frames = (end - WINDOW_SAMPLES) / HOP_SAMPLES + 1
                    val encoded = (frames + SUBSAMPLING - 1) / SUBSAMPLING
                    val logits = infer(samples, frames)
                    check(logits.size >= encoded * CLASS_COUNT) { "Неполный результат GigaAM" }
                    appendWords(logits, encoded, tokens, start * 1000 / SAMPLE_RATE, words)
                }
                start += end
                progress((start * 100 / total).toUInt())
            }
        }
        return splitGigaLyrics(words).takeIf { it.isNotEmpty() }?.let { LyricsData(true, it) }
    }

    private fun appendWords(
        logits: FloatArray,
        frames: Int,
        tokens: List<String>,
        startMs: Long,
        words: MutableList<TimedWord>,
    ) {
        val frameMs = HOP_SAMPLES * SUBSAMPLING * 1000 / SAMPLE_RATE
        var previous = BLANK
        val word = StringBuilder()
        var onset = startMs
        var end = startMs
        for (frame in 0 until frames) {
            val row = frame * CLASS_COUNT
            var token = 0
            for (i in 1 until CLASS_COUNT) {
                if (logits[row + i] > logits[row + token]) token = i
            }
            val repeated = token == previous
            previous = token
            if (repeated || token == BLANK) continue
            val piece = tokens[token]
            if (piece.isBlank()) {
                if (word.isNotEmpty()) words += TimedWord(word.toString(), onset, end)
                word.clear()
            } else {
                val at = startMs + frame * frameMs
                if (word.isEmpty()) onset = at
                end = at + frameMs
                word.append(piece)
            }
        }
        if (word.isNotEmpty()) words += TimedWord(word.toString(), onset, end)
    }

    private fun quietBoundary(samples: FloatArray): Int {
        val step = SAMPLE_RATE / 20
        var best = samples.size
        var lowest = Float.POSITIVE_INFINITY
        for (at in (18 * SAMPLE_RATE until samples.size - step).step(step)) {
            var energy = 0f
            for (i in at until at + step) energy += samples[i] * samples[i]
            if (energy <= lowest) {
                best = at + step / 2
                lowest = energy
            }
        }
        return best
    }

    companion object {
        private const val SAMPLE_RATE = 16_000
        private const val WINDOW_SAMPLES = 320
        private const val HOP_SAMPLES = 160
        private const val SUBSAMPLING = 4
        private const val CLASS_COUNT = 146
        private const val BLANK = CLASS_COUNT - 1
        private const val MAX_SAMPLES = 22 * SAMPLE_RATE
    }
}
