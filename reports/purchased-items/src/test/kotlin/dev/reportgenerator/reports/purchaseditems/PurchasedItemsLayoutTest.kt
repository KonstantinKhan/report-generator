package dev.reportgenerator.reports.purchaseditems

import dev.reportgenerator.geometry.mm
import dev.reportgenerator.layout.DefaultFontRegistry
import dev.reportgenerator.layout.PdfBoxTextMeasurer
import dev.reportgenerator.layout.layOutStandaloneTemplate
import dev.reportgenerator.layoutir.PositionedText
import dev.reportgenerator.renderpdf.renderToPdf
import org.junit.jupiter.api.Test
import java.io.File
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PurchasedItemsLayoutTest {
    @Test
    fun `shared item has one name and a ruled grand total`() {
        val fonts = DefaultFontRegistry.load()
        val rows = listOf("А.001", "А.002").map { parent ->
            PurchasedItemRow(9, PurchasedItemGroup.BOLT, "Болт М8", inclusion = parent, unit = "pcs",
                quantityOnProduct = BigDecimal("2"), quantityInKits = BigDecimal.ZERO,
                quantityAdjustment = BigDecimal.ZERO)
        }
        val data = PurchasedItemsData("А.000 ВП", "Контрольный пример", rows = rows)
        val document = layOutStandaloneTemplate(purchasedItemsReport(data),
            PdfBoxTextMeasurer(fonts.registry, fonts::resolve), fonts::resolve)
        val elements = document.pages.single().elements
        val texts = elements.filterIsInstance<PositionedText>()
        assertEquals(1, texts.count { it.text == "Болт М8" })
        val totals = texts.filter { it.rect.x >= 375.mm && it.rect.x < 391.mm && it.rect.y >= 32.mm && it.rect.y < 240.mm }
        assertEquals(listOf("2", "2", "4"), totals.map { it.text })
        assertTrue(elements.filterIsInstance<dev.reportgenerator.layoutir.Line>().any {
            it.from.x > 375.mm && it.to.x < 391.mm && it.from.y == it.to.y &&
                it.from.y > totals[1].rect.y && it.from.y < totals[2].rect.y
        })
        System.getenv("GOLDEN_PDF_DIR")?.let { File(it, "vp-example.pdf").writeBytes(renderToPdf(document, fonts.registry)) }
    }

    @Test
    fun `form 5 and continuation have continuous grid numbers and correct sheet fields`() {
        val fonts = DefaultFontRegistry.load()
        val data = PurchasedItemsData(
            documentDesignation = "ИЗД.001 ВП", documentName = "Редуктор",
            rows = (1..38).map { n -> PurchasedItemRow(
                itemId = n, group = PurchasedItemGroup.BOLT, name = "Болт М8x$n",
                inclusion = "ИЗД.001", unit = "pcs", quantityOnProduct = BigDecimal.ONE,
                quantityInKits = BigDecimal.ZERO, quantityAdjustment = BigDecimal.ZERO,
            ) },
        )
        val document = layOutStandaloneTemplate(purchasedItemsReport(data),
            PdfBoxTextMeasurer(fonts.registry, fonts::resolve), fonts::resolve)
        assertTrue(document.pages.size >= 2)
        val numbers = document.pages.flatMap { page ->
            page.elements.filterIsInstance<PositionedText>()
                .filter { it.rect.x >= 20.mm && it.rect.x < 27.mm && it.rect.y >= 32.mm }
                .sortedBy { it.rect.y.raw }.map { it.text.toInt() }
        }
        assertTrue(numbers.size > 38, "titles, spacers and fillers must also be numbered")
        assertEquals((1..numbers.size).toList(), numbers)
        val first = document.pages.first().elements.filterIsInstance<PositionedText>()
        assertTrue(first.any { it.text == "Лист" })
        assertTrue(first.any { it.text == "Листов" })
        assertEquals(19.84, first.single { it.text == data.documentDesignation }.style.sizePt,
            "standalone static fontSize is in points; designation must be approximately 7 mm")
        assertTrue(first.none { it.text in setOf("Масса", "Масштаб") })
        assertTrue(first.any { it.text == document.pages.size.toString() && it.rect.x >= 395.mm && it.rect.y >= 250.mm },
            "the first stamp must print the final page count")
        val rest = document.pages.last().elements.filterIsInstance<PositionedText>()
        assertTrue(rest.any { it.text == document.pages.size.toString() && it.rect.x >= 400.mm && it.rect.y >= 270.mm },
            "the continuation stamp must print its page number")
        System.getenv("GOLDEN_PDF_DIR")?.let { directory ->
            File(directory).mkdirs()
            File(directory, "purchased-items-validation.pdf").writeBytes(renderToPdf(document, fonts.registry))
        }
    }
}
