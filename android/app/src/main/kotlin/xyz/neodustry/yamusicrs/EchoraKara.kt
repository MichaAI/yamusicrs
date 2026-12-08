package xyz.neodustry.yamusicrs

import android.content.Context
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.Environment
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.Normalizer
import uniffi.yamusic_android.LyricLine
import uniffi.yamusic_android.LyricsData
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sqrt

internal class EchoraKara(context: Context, private val weights: TensorModelPackage) {
    private val environment by lazy {
        Environment.create(mapOf(Environment.Option.DispatchLibraryDir to context.applicationInfo.nativeLibraryDir))
    }

    private data class Word(val line: Int, val offset: Int, val letters: IntArray)
    private data class Window(val start: Int, val frames: Int, val from: Int, val to: Int)
    private data class Bonus(val window: Window, val firstWord: Int, val count: Int, val scores: FloatArray)

    @Synchronized
    fun align(audio: String, reference: LyricsData, progress: (UInt) -> Unit): LyricsData {
        check(tensorG4Supported && weights.installed()) { "Установите сборку Echora Kara для Tensor G4" }
        val words = reference.lines.flatMapIndexed { line, lyric ->
            WORD.findAll(lyric.text).map { match ->
                Word(line, match.range.first, letters(match.value))
            }.toList()
        }
        check(words.isNotEmpty()) { "В песне нет слов для разметки" }
        val owner = words.flatMapIndexed { word, value -> List(value.letters.size) { word } }.toIntArray()
        val labels = words.flatMap { it.letters.asIterable() }.toIntArray()
        val models = mutableListOf<CompiledModel>()
        try {
            for (file in listOf("audio--3-0-125", "audio--2-0-1250") +
                (0 until 24 step 4).map { "audio-$it-${it + 4}-1250" } + "text-float-1250-128") {
                models += CompiledModel.create(
                    File(weights.directory, "$file-g4.tflite").path,
                    NeuralAccelerator.Tpu.liteRtOptions(), environment,
                )
            }
            RandomAccessFile(audio, "r").use { pcm ->
                val samples = pcm.length() / 4
                val frameCount = ((samples - 80) / 320).toInt()
                check(frameCount >= labels.size) { "Аудио слишком короткое для этого текста" }
                check(frameCount.toLong() * (2L * labels.size + 1) <= 160_000_000) {
                    "Трек и текст слишком длинные для локальной разметки Echora Kara"
                }
                val windows = windows(frameCount)
                val emissions = FloatArray(frameCount * CLASSES)
                windows.forEachIndexed { index, window ->
                    val (_, raw) = acoustic(pcm, window, models)
                    logSoftmaxRows(raw, CLASSES, window.frames)
                    raw.copyInto(emissions, (window.start + window.from) * CLASSES,
                        window.from * CLASSES, window.to * CLASSES)
                    progress(((index + 1) * 47 / windows.size).toUInt())
                }
                val seed = alignFrames(emissions, frameCount, words.size, labels, owner, emptyList())
                val bonuses = windows.mapIndexed { index, window ->
                    val first = (seed.indexOfFirst { it >= window.start }.takeIf { it >= 0 } ?: words.lastIndex)
                        .minus(8).coerceAtLeast(0)
                    val last = seed.indexOfLast { it < window.start + window.frames }.coerceAtLeast(first)
                    val count = (last - first + 9).coerceIn(1, minOf(TOKENS, words.size - first))
                    val result = textBonus(pcm, window, models, words, first, count)
                    progress((47 + (index + 1) * 48 / windows.size).toUInt())
                    result
                }
                val aligned = alignFrames(emissions, frameCount, words.size, labels, owner, bonuses)
                val byLine = words.indices.groupBy { words[it].line }
                var lastTime = 0uL
                val lines = reference.lines.mapIndexed { line, lyric ->
                    val ids = byLine[line].orEmpty()
                    val times = ids.map { (aligned[it] * 20 + 12).toULong() }
                    lastTime = times.firstOrNull() ?: lastTime
                    LyricLine(lastTime, lyric.text, times, ids.map { words[it].offset.toUInt() })
                }
                progress(100u)
                return LyricsData(true, lines)
            }
        } finally {
            models.asReversed().forEach { it.close() }
        }
    }

    private fun windows(total: Int): List<Window> = buildList {
        var start = 0
        while (start < total) {
            val frames = minOf(FRAMES, total - start)
            val last = start + frames == total
            add(Window(start, frames, if (start == 0) 0 else OVERLAP / 2,
                if (last) frames else frames - OVERLAP / 2))
            if (last) break
            start += FRAMES - OVERLAP
        }
    }

    private fun acoustic(pcm: RandomAccessFile, window: Window, models: List<CompiledModel>): Pair<FloatArray, FloatArray> {
        val audio = FloatArray(FRAMES * 320 + 80)
        val count = window.frames * 320 + 80
        val bytes = ByteArray(count * 4)
        pcm.seek(window.start.toLong() * 320 * 4)
        pcm.readFully(bytes)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(audio, 0, count)
        var sum = 0.0
        var energy = 0.0
        for (i in 0 until count) {
            sum += audio[i]
            energy += audio[i].toDouble() * audio[i]
        }
        val mean = sum / count
        val scale = sqrt((energy / count - mean * mean).coerceAtLeast(0.0) + 1e-7)
        for (i in 0 until count) audio[i] = ((audio[i] - mean) / scale).toFloat()
        val features = FloatArray(FRAMES * WIDTH)
        for (start in 0 until window.frames step 125) {
            val patch = audio.copyOfRange(start * 320, (start + 125) * 320 + 80)
            val result = models[0].infer(patch).single()
            result.copyInto(features, start * WIDTH, 0, minOf(125, window.frames - start) * WIDTH)
        }
        var state = models[1].infer(features).single()
        val mask = FloatArray(FRAMES) { if (it < window.frames) 0f else MASK }
        for (part in 2..6) state = models[part].infer(state, mask).single()
        val result = models[7].infer(state, mask)
        return result[0] to result[1]
    }

    private fun textBonus(
        pcm: RandomAccessFile, window: Window, models: List<CompiledModel>,
        words: List<Word>, first: Int, count: Int,
    ): Bonus {
        val (hidden, lead) = acoustic(pcm, window, models)
        val frameBias = FloatArray(FRAMES) { if (it < window.frames) 0f else MASK }
        val textBias = FloatArray(TOKENS) { if (it < count) 0f else MASK }
        val letters = FloatArray(TOKENS * 16 * 33)
        val voice = FloatArray(TOKENS * 2)
        val line = FloatArray(TOKENS * 256)
        val position = FloatArray(TOKENS * 64)
        var previousLine = -1
        var positionInLine = 0
        for (i in 0 until TOKENS) {
            val token = if (i < count) words[first + i] else null
            for (slot in 0 until 16) letters[(i * 16 + slot) * 33 + (token?.letters?.getOrNull(slot) ?: 32)] = 1f
            voice[i * 2] = 1f
            val lineId = token?.line ?: previousLine
            positionInLine = if (lineId == previousLine) positionInLine + 1 else 0
            previousLine = lineId
            line[i * 256 + (lineId - words[first].line).coerceIn(0, 255)] = 1f
            position[i * 64 + positionInLine.coerceIn(0, 63)] = 1f
        }
        val output = models[8].infer(hidden, lead, frameBias, letters, voice, textBias, line, position)[0]
        val scores = FloatArray((window.to - window.from) * count)
        for (frame in window.from until window.to) {
            val start = frame * (TOKENS + 1) + 1
            val normalizer = logSum(output, start, count)
            for (i in 0 until count) {
                val value = output[start + i] - normalizer
                check(value.isFinite()) { "Некорректный результат Echora Kara" }
                scores[(frame - window.from) * count + i] = 0.4f * value
            }
        }
        return Bonus(window, first, count, scores)
    }

    private fun alignFrames(
        emissions: FloatArray, frames: Int, words: Int, labels: IntArray, owner: IntArray, bonuses: List<Bonus>,
    ): IntArray {
        val states = labels.size * 2 + 1
        val choices = ByteArray((states * frames + 3) / 4)
        var previous = FloatArray(states) { Float.NEGATIVE_INFINITY }.also { it[0] = 0f }
        var current = FloatArray(states)
        var nextBonus = 0
        for (frame in 0 until frames) {
            val offset = frame * CLASSES
            val trace = frame * states
            while (nextBonus < bonuses.size && frame >= bonuses[nextBonus].let { it.window.start + it.window.to }) nextBonus++
            val bonus = bonuses.getOrNull(nextBonus)
            for (state in 0 until states) {
                val letter = state / 2
                val sung = state % 2 == 1
                val word = if (sung) owner[letter] else -1
                var score = previous[state]
                var step = 0
                if (state > 0 && previous[state - 1] > score) {
                    score = previous[state - 1]
                    step = 1
                }
                if (sung && letter > 0 && labels[letter - 1] != labels[letter] && previous[state - 2] > score) {
                    score = previous[state - 2]
                    step = 2
                }
                val text = if (bonus != null && word >= bonus.firstWord && word < bonus.firstWord + bonus.count) {
                    bonus.scores[(frame - bonus.window.start - bonus.window.from) * bonus.count + word - bonus.firstWord]
                } else 0f
                current[state] = score + emissions[offset + if (sung) labels[letter] else 29] + text
                val cell = trace + state
                val slot = cell / 4
                choices[slot] = (choices[slot].toInt() or (step shl (2 * (cell % 4)))).toByte()
            }
            val swap = previous
            previous = current
            current = swap
        }
        var state = if (previous[states - 1] >= previous[states - 2]) states - 1 else states - 2
        check(previous[state].isFinite()) { "Не удалось совместить слова и вокал" }
        val starts = IntArray(words) { -1 }
        for (frame in frames - 1 downTo 0) {
            if (state % 2 == 1) starts[owner[state / 2]] = frame
            val cell = frame * states + state
            state -= (choices[cell / 4].toInt() ushr (2 * (cell % 4))) and 3
        }
        check(starts.all { it >= 0 })
        return starts
    }

    private fun logSoftmaxRows(values: FloatArray, columns: Int, rows: Int) {
        for (row in 0 until rows) {
            val start = row * columns
            val normalizer = logSum(values, start, columns)
            check(normalizer.isFinite()) { "Некорректные акустические оценки Echora Kara" }
            for (i in start until start + columns) values[i] -= normalizer
        }
    }

    private fun logSum(values: FloatArray, start: Int, size: Int): Float {
        var maximum = Float.NEGATIVE_INFINITY
        for (i in start until start + size) maximum = maxOf(maximum, values[i])
        var sum = 0.0
        for (i in start until start + size) sum += exp((values[i] - maximum).toDouble())
        return maximum + ln(sum).toFloat()
    }

    private fun letters(word: String): IntArray {
        val roman = Normalizer.normalize(word.lowercase().map { RUSSIAN[it] ?: it.toString() }.joinToString(""),
            Normalizer.Form.NFKD).filterNot { Character.getType(it) == Character.NON_SPACING_MARK.toInt() }
        check(roman.all { it in 'a'..'z' || it == '\'' || it == '’' } && roman.isNotEmpty()) {
            "В тексте есть слова, для которых Echora Kara не может построить произношение"
        }
        return roman.map { if (it == '\'' || it == '’') 27 else it - 'a' + 1 }.toIntArray()
    }

    private companion object {
        const val FRAMES = 1250
        const val OVERLAP = 250
        const val TOKENS = 128
        const val WIDTH = 1024
        const val CLASSES = 30
        const val MASK = -10000f
        val WORD = Regex("[\\p{L}\\p{M}]+(?:['’][\\p{L}\\p{M}]+)*")
        val RUSSIAN = "абвгдеёжзийклмнопрстуфхцчшщъыьэюя".toList().zip(
            listOf("a", "b", "v", "g", "d", "e", "yo", "zh", "z", "i", "y", "k", "l", "m", "n", "o",
                "p", "r", "s", "t", "u", "f", "kh", "ts", "ch", "sh", "shch", "", "y", "", "e", "yu", "ya"),
        ).toMap()
    }
}
