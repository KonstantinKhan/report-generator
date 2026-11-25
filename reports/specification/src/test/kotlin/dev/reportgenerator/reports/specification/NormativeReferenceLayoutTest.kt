package dev.reportgenerator.reports.specification

import dev.reportgenerator.geometry.Length
import dev.reportgenerator.ir.TextStyle
import dev.reportgenerator.layout.DefaultFontRegistry
import dev.reportgenerator.layout.PdfBoxTextMeasurer
import dev.reportgenerator.layout.TextMeasurement
import dev.reportgenerator.layout.TextMeasurer
import dev.reportgenerator.layout.layOut
import dev.reportgenerator.layoutir.LaidOutDocument
import dev.reportgenerator.layoutir.PositionedText
import dev.reportgenerator.renderpdf.renderToPdf
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

class NormativeReferenceLayoutTest {
    @Test
    fun `name keeps normative types next to the reference while wrapping`() {
        val samples = listOf(
            Triple("Болт стальной оцинкованный", "ГОСТ", "7798-70"),
            Triple("Гайка шестигранная стальная", "ГОСТ Р", "2.105-2019"),
            Triple("Прокладка уплотнительная", "ТУ", "28.14.13-001-2026"),
            Triple("Кольцо резиновое уплотнительное", "СТО", "12345678-001-2026")
        )
        val shortName = "Шайба ГОСТ 11371-78"
        val data = SpecificationData(
            documentDesignation = "TEST.00.000",
            documentName = "Проверка переноса обозначений",
            standards = (samples.map { (name, type, designation) -> "$name $type $designation" } + shortName)
                .mapIndexed { index, name -> StandardItem(position = index + 1, name = name, quantity = 1.0) }
        )
        val fonts = DefaultFontRegistry.load()
        val measurer = PdfBoxTextMeasurer(fonts.registry, fonts::resolve)
        val legacyMeasurer = object : TextMeasurer {
            override fun measure(
                text: String, style: TextStyle, maxWidth: Length, breakLongWords: Boolean, keepNormativeReference: Boolean
            ): TextMeasurement = measurer.measure(text, style, maxWidth, breakLongWords)
        }
        val document = specification(data)
        val before = layOut(document, legacyMeasurer, fonts::resolve)
        val after = layOut(document, measurer, fonts::resolve)

        val beforeLines = samples.flatMap { (name, type, designation) -> listOf("$name $type", designation) } + shortName
        val afterLines = samples.flatMap { (name, type, designation) -> listOf(name, "$type $designation") } + shortName
        val candidates = (beforeLines + afterLines).toSet()
        fun lines(layout: LaidOutDocument) = layout.pages.flatMap { page ->
            page.elements.filterIsInstance<PositionedText>().map { it.text }.filter { it in candidates }
        }
        assertEquals(beforeLines, lines(before))
        assertEquals(afterLines, lines(after))

        System.getenv("GOLDEN_PDF_DIR")?.let { path ->
            val dir = File(path).apply { mkdirs() }
            File(dir, "test-before.pdf").writeBytes(renderToPdf(before, fonts.registry))
            File(dir, "test-after.pdf").writeBytes(renderToPdf(after, fonts.registry))
        }
    }
}
