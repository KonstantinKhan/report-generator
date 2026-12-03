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
    fun `customer representative block is optional and only appears on first sheet`() {
        val fonts = DefaultFontRegistry.load()
        val data = PurchasedItemsData(
            documentDesignation = "ИЗД.001 ВП", documentName = "Редуктор", customerIndex = "ИНД-7",
            rows = (1..38).map { n -> PurchasedItemRow(
                itemId = n, group = PurchasedItemGroup.BOLT, name = "Болт М8x$n",
                inclusion = "ИЗД.001", unit = "pcs", quantityOnProduct = BigDecimal.ONE,
                quantityInKits = BigDecimal.ZERO, quantityAdjustment = BigDecimal.ZERO,
            ) },
        )
        fun pages(customerRepresentative: Boolean) = layOutStandaloneTemplate(
            purchasedItemsReport(data, customerRepresentative),
            PdfBoxTextMeasurer(fonts.registry, fonts::resolve), fonts::resolve,
        ).pages

        val withRepresentative = pages(customerRepresentative = true)
        assertEquals(2, withRepresentative.size)
        assertTrue(withRepresentative.first().elements.filterIsInstance<PositionedText>().any { it.text == "ИНД-7" })
        assertTrue(withRepresentative.last().elements.filterIsInstance<PositionedText>().none { it.text == "ИНД-7" })
        val withoutRepresentative = pages(customerRepresentative = false)
        assertTrue(withoutRepresentative.flatMap { it.elements }.filterIsInstance<PositionedText>().none { it.text == "ИНД-7" })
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
        assertEquals(2, document.pages.size)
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
        assertTrue(first.any { it.text == "2" && it.rect.x >= 395.mm && it.rect.y >= 250.mm },
            "the first stamp must print the final page count")
        val rest = document.pages.last().elements.filterIsInstance<PositionedText>()
        assertTrue(rest.any { it.text == "2" && it.rect.x >= 400.mm && it.rect.y >= 270.mm },
            "the continuation stamp must print its page number")
        System.getenv("GOLDEN_PDF_DIR")?.let { directory ->
            File(directory).mkdirs()
            File(directory, "purchased-items-validation.pdf").writeBytes(renderToPdf(document, fonts.registry))
        }
    }
}
