package xyz.neodustry.yamusicrs

import java.io.File
import java.text.Normalizer
import org.json.JSONObject
import uniffi.yamusic_android.UltraToken

internal class UltraTokenizer(file: File) {
    private val document = JSONObject(file.readText())
    private val model = document.getJSONObject("model")
    private val vocabulary = model.getJSONObject("vocab").let { vocab ->
        vocab.keys().asSequence().associateWith { vocab.getInt(it).toUInt() }
    }
    private val pieces = vocabulary.entries.associate { (piece, id) -> id to piece }
    val controls = document.getJSONArray("added_tokens").let { tokens ->
        (0 until tokens.length()).map { tokens.getJSONObject(it).getInt("id") }.toIntArray()
    }
    private val merges = model.getJSONArray("merges").let { rows ->
        (0 until rows.length()).associateBy { index ->
            val row = rows.getJSONArray(index)
            row.getString(0) to row.getString(1)
        }
    }
    private val separators = Regex("\\s+")

    fun encode(text: String): List<UInt> = Normalizer.normalize(text, Normalizer.Form.NFKC)
        .trim().split(separators).filter(String::isNotEmpty).flatMap(::encodeWord)

    fun encodeWord(word: String): List<UInt> {
        // The Ultra vocabulary has е/Е but no ё/Ё. Keep the original text for display.
        val text = "▁" + Normalizer.normalize(word, Normalizer.Form.NFKC)
            .replace('ё', 'е').replace('Ё', 'Е')
        val symbols = text.codePoints().toArray().map { String(Character.toChars(it)) }.toMutableList()
        while (symbols.size > 1) {
            var rank = Int.MAX_VALUE
            var position = -1
            for (i in 0 until symbols.lastIndex) {
                val candidate = merges[symbols[i] to symbols[i + 1]] ?: continue
                if (candidate < rank) {
                    rank = candidate
                    position = i
                }
            }
            if (position < 0) break
            symbols[position] += symbols.removeAt(position + 1)
        }
        return symbols.flatMap { symbol ->
            vocabulary[symbol]?.let(::listOf) ?: symbol.toByteArray().map { byte ->
                vocabulary["<0x%02X>".format(byte.toInt() and 255)] ?: 0u
            }
        }
    }

    fun words(tokens: List<UltraToken>, offsetMs: Long): List<TimedWord> {
        val result = mutableListOf<TimedWord>()
        val word = StringBuilder()
        val bytes = java.io.ByteArrayOutputStream()
        var start = 0L
        var end = 0L
        fun flushBytes() {
            if (bytes.size() > 0) {
                word.append(String(bytes.toByteArray(), Charsets.UTF_8))
                bytes.reset()
            }
        }
        for (token in tokens) {
            val piece = pieces[token.id] ?: continue
            if (piece.startsWith("▁")) {
                flushBytes()
                if (word.isNotEmpty()) result += TimedWord(word.toString(), start, end)
                word.clear()
            }
            if (word.isEmpty() && bytes.size() == 0) start = offsetMs + 80L * token.startFrame.toLong()
            end = offsetMs + 80L * token.endFrame.toLong()
            if (piece.length == 6 && piece.startsWith("<0x") && piece.endsWith(">")) {
                bytes.write(piece.substring(3, 5).toInt(16))
            } else {
                flushBytes()
                word.append(piece.removePrefix("▁"))
            }
        }
        flushBytes()
        if (word.isNotEmpty()) result += TimedWord(word.toString(), start, end)
        return result
    }
}
