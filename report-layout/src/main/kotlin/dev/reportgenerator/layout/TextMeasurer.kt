package dev.reportgenerator.layout

import dev.reportgenerator.geometry.Length
import dev.reportgenerator.ir.TextStyle
import dev.reportgenerator.layoutir.FontRef
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.font.PDFont

interface TextMeasurer {
    // breakLongWords: a single word wider than maxWidth is split by characters instead of being
    // left to overflow. Off by default — frame/header cells keep their historical "overflow the
    // padding but stay in the cell" behavior (e.g. "Изм" in a narrow stamp cell); only table body
    // cells (splitRowIntoPhysicalRows) opt in.
    fun measure(
        text: String,
        style: TextStyle,
        maxWidth: Length,
        breakLongWords: Boolean = false,
        keepNormativeReference: Boolean = false
    ): TextMeasurement
}

data class TextMeasurement(
    val width: Length,
    val height: Length,
    val lineCount: Int,
    val lines: List<String>
)

class PdfBoxTextMeasurer(
    private val fontRegistry: FontRegistry,
    private val fontResolver: (TextStyle) -> FontRef
) : TextMeasurer {

    private val measurementDocument = PDDocument()
    private val fontCache = mutableMapOf<String, PDFont>()

    @Synchronized
    override fun measure(
        text: String, style: TextStyle, maxWidth: Length, breakLongWords: Boolean, keepNormativeReference: Boolean
    ): TextMeasurement {
        // '\n' is a hard line break: every segment is wrapped on its own; trailing breaks are dropped, see hardBreakSegments
        val segments = hardBreakSegments(text)
        if (segments.isEmpty()) return TextMeasurement(Length.ZERO, Length.ZERO, 0, emptyList())

        val ref = fontResolver(style)
        // PDType0Font loading parses and embeds the whole TTF. Loading it for every cell caused
        // unbounded heap growth across reports; one measurement document needs one instance per font.
        val font = fontCache.getOrPut(ref.id) { fontRegistry.loadInto(measurementDocument, ref) }
        val sizePt = style.fontSizeMm / PT_TO_MM
        val lines = segments.flatMap { segment ->
            val words = segment.split(' ').filter { it.isNotEmpty() }
            wrapIntoLines(if (keepNormativeReference) groupNormativeReferences(words) else words, font, sizePt, maxWidth, breakLongWords)
        }
        val width = lines.maxOf { lineWidth(it, font, sizePt) }
        val lineHeight = Length.ofMillimeters(style.fontSizeMm * LINE_HEIGHT_FACTOR)

        return TextMeasurement(width, lineHeight * lines.size, lines.size, lines)
    }

    // The segments of `text` between hard breaks (\n, \r\n and \r all count). An empty segment (a\n\nb) is an empty
    // line, leading breaks give leading empty lines, trailing breaks are dropped (a YAML block scalar ends with one).
    // No text, or only breaks = no segments = no lines (like an empty text).
    private fun hardBreakSegments(text: String): List<String> {
        if (text.indexOf('\n') < 0 && text.indexOf('\r') < 0) return if (text.isEmpty()) emptyList() else listOf(text)
        val trimmed = text.replace("\r\n", "\n").replace('\r', '\n').trimEnd('\n')
        return if (trimmed.isEmpty()) emptyList() else trimmed.split('\n')
    }

    private fun lineWidth(line: String, font: PDFont, sizePt: Double): Length {
        val widthInPt = font.getStringWidth(line) / 1000.0 * sizePt
        return Length.ofMillimeters(widthInPt * PT_TO_MM)
    }

    // Turn the type and the first word of its designation into one wrap unit, retaining ordinary spaces
    // in the output. Work on one hard-break segment at a time; never absorb another document type.
    private fun groupNormativeReferences(words: List<String>): List<String> = buildList {
        var start = 0
        while (start < words.size) {
            var end = start + 1
            val type = words[start].trimStart('(', '[', '«', '"')
            if (type in NORMATIVE_TYPES) {
                if (type == "ГОСТ" && words.getOrNull(end) == "Р") end++
                val designation = words.getOrNull(end)
                if (designation != null && designation.trimStart('(', '[', '«', '"') !in NORMATIVE_TYPES) end++
            }
            add(if (end == start + 1) words[start] else words.subList(start, end).joinToString(" "))
            start = end
        }
    }

    // Greedy word wrap. An oversized unit starts on a fresh line, then can be split by characters
    // so the type stays with as much of the designation as fits. A single oversized glyph must still go somewhere.
    private fun wrapIntoLines(words: List<String>, font: PDFont, sizePt: Double, maxWidth: Length, breakLongWords: Boolean): List<String> {
        val lines = mutableListOf<String>()
        var current = ""

        for (word in words) {
            val candidate = if (current.isEmpty()) word else "$current $word"
            if (lineWidth(candidate, font, sizePt) <= maxWidth) {
                current = candidate
                continue
            }
            if (current.isNotEmpty()) lines += current
            // Fresh line for this word; the tail of a hard-broken word stays open for the next word.
            var rest = word
            while (breakLongWords && rest.length > 1 && lineWidth(rest, font, sizePt) > maxWidth) {
                val fit = (1 until rest.length).lastOrNull { lineWidth(rest.substring(0, it), font, sizePt) <= maxWidth } ?: 1
                lines += rest.substring(0, fit).trimEnd(' ')
                rest = rest.substring(fit).trimStart(' ')
            }
            current = rest
        }
        if (current.isNotEmpty()) lines += current

        return lines.ifEmpty { listOf("") }
    }

    companion object {
        private val NORMATIVE_TYPES = setOf("ГОСТ", "ТУ", "СТО")
        private const val PT_TO_MM = 25.4 / 72.0
        private const val LINE_HEIGHT_FACTOR = 1.2
    }
}
