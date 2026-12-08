package xyz.neodustry.yamusicrs

import uniffi.yamusic_android.LyricLine

internal data class TimedWord(val text: String, val startMs: Long, val endMs: Long)

internal fun splitGigaLyrics(decoded: List<TimedWord>): List<LyricLine> {
    val words = mutableListOf<TimedWord>()
    for (word in decoded) {
        // A space before a standalone closing punctuation mark can come from the CTC head.
        if (words.isNotEmpty() && word.text.all { it in ".,!?…;:" }) {
            val previous = words.removeAt(words.lastIndex)
            words += previous.copy(text = previous.text + word.text, endMs = word.endMs)
        } else {
            words += word
        }
    }
    val lines = mutableListOf<LyricLine>()
    val text = StringBuilder()
    val times = mutableListOf<ULong>()
    val starts = mutableListOf<UInt>()
    var previous: TimedWord? = null

    for (word in words) {
        val last = previous
        if (last != null && text.isNotEmpty()) {
            val pause = word.startMs - last.endMs
            val ending = last.text.trimEnd('"', '»', '”', ')').lastOrNull()
            val sentence = ending != null && ending in ".!?…"
            val clause = ending != null && ending in ",;:—"
            val duration = word.startMs - times.first().toLong()
            val nextLength = text.length + 1 + word.text.length
            val breakLine = pause >= 750 ||
                times.size >= 2 && (pause >= 420 || sentence || clause && pause >= 180) ||
                times.size >= 9 || nextLength > 54 || duration >= 5_500
            if (breakLine) {
                lines += LyricLine(times.first(), text.toString(), times.toList(), starts.toList())
                text.clear()
                times.clear()
                starts.clear()
            }
        }
        if (text.isNotEmpty()) text.append(' ')
        starts += text.length.toUInt()
        times += word.startMs.toULong()
        text.append(word.text)
        previous = word
    }
    if (text.isNotEmpty()) lines += LyricLine(times.first(), text.toString(), times, starts)
    return lines
}
