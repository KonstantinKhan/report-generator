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
    fun `wrapped name does not add a blank line between parent designations`() {
        val fonts = DefaultFontRegistry.load()
        val rows = listOf("А.001", "А.002").map { parent ->
            PurchasedItemRow(9, PurchasedItemGroup.BOLT, "Болт первой строки\nпродолжение", inclusion = parent,
                note = if (parent == "А.001") "текст\nдлинного\nпримечания" else null,
                unit = "pcs", quantityOnProduct = BigDecimal.ONE, quantityInKits = BigDecimal.ZERO,
                quantityAdjustment = BigDecimal.ZERO)
        }
        val report = purchasedItemsReport(PurchasedItemsData("А.000 ВП", "Пример", rows = rows))
        val texts = layOutStandaloneTemplate(report, PdfBoxTextMeasurer(fonts.registry, fonts::resolve), fonts::resolve)
            .pages.single().elements.filterIsInstance<PositionedText>()
        fun y(text: String) = texts.single { it.text == text }.rect.y
        assertEquals(8.mm, y("А.002") - y("А.001"))
        assertEquals(y("продолжение"), y("А.002"))
        val total = texts.single { it.text == "2" && it.rect.x >= 375.mm && it.rect.x < 391.mm }
        assertEquals(y("А.002") + 8.mm, total.rect.y)
        assertEquals(y("примечания"), total.rect.y)
        assertEquals(y("А.001"), texts.single { it.text == "4" && it.rect.x < 27.mm }.rect.y)
    }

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
        fun layout(customerRepresentative: Boolean) = layOutStandaloneTemplate(
            purchasedItemsReport(data, customerRepresentative),
            PdfBoxTextMeasurer(fonts.registry, fonts::resolve), fonts::resolve,
        )

        val document = layout(customerRepresentative = true)
        val withRepresentative = document.pages
        assertTrue(withRepresentative.size >= 2)
        assertTrue(withRepresentative.first().elements.filterIsInstance<PositionedText>().any { it.text == "ИНД-7" })
        assertTrue(withRepresentative.drop(1).flatMap { it.elements }
            .filterIsInstance<PositionedText>().none { it.text == "ИНД-7" })
        val withoutRepresentative = layout(customerRepresentative = false).pages
        assertTrue(withoutRepresentative.flatMap { it.elements }.filterIsInstance<PositionedText>().none { it.text == "ИНД-7" })
        System.getenv("GOLDEN_PDF_DIR")?.let {
            File(it, "vp-customer-representative.pdf").writeBytes(renderToPdf(document, fonts.registry))
        }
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
        assertTrue(numbers.size > 75, "titles, spacers and filler lines must also be numbered")
        assertEquals((1..numbers.size).toList(), numbers)
        assertTrue(document.pages.all { page ->
            page.elements.filterIsInstance<PositionedText>().any { it.text == "Формат А3" }
        })
        val first = document.pages.first().elements.filterIsInstance<PositionedText>()
        fun headerHeight(text: String) = first.single { it.text == text && it.rect.y < 32.mm }.style.sizePt * 25.4 / 72
        assertEquals(5.0, headerHeight("Наименование"), 0.01)
        assertEquals(3.5, headerHeight("всего"), 0.01)
        assertEquals(3.5, headerHeight("№ строки"), 0.01)
        // The first stamp of the ВП form (PR #5): Лит./Масса/Масштаб, no "Лист/Листов" strip.
        assertTrue(first.any { it.text == "Лит." }, "the first-page stamp must be present")
        assertTrue(first.any { it.text == "Масса" })
        assertTrue(first.any { it.text == "Масштаб" })
        assertTrue(first.none { it.text == "Листов" },
            "'Листов' must not be on the first page of the ВП form")
        assertEquals(19.84, first.single { it.text == data.documentDesignation }.style.sizePt,
            "standalone static fontSize is in points; designation must be approximately 7 mm")
        val rest = document.pages.last().elements.filterIsInstance<PositionedText>()
        assertTrue(rest.any { it.text == "Лист" }, "the continuation stamp must be present")
        assertTrue(rest.any { it.text == document.pages.size.toString() && it.rect.x >= 400.mm && it.rect.y >= 270.mm },
            "the continuation stamp must print its page number")
        System.getenv("GOLDEN_PDF_DIR")?.let { directory ->
            File(directory).mkdirs()
            File(directory, "purchased-items-validation.pdf").writeBytes(renderToPdf(document, fonts.registry))
        }
    }
}
