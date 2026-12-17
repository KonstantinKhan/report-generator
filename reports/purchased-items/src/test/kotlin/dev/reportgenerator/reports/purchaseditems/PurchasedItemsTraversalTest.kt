package dev.reportgenerator.reports.purchaseditems

import dev.reportgenerator.domain.AttributeKey
import dev.reportgenerator.domain.AttributeValue
import dev.reportgenerator.domain.CompositionUsage
import dev.reportgenerator.domain.DocumentUsage
import dev.reportgenerator.domain.Field
import dev.reportgenerator.domain.LinkAttributeKey
import dev.reportgenerator.domain.NodeKey
import dev.reportgenerator.domain.PdmNode
import dev.reportgenerator.domain.PdmNodeId
import dev.reportgenerator.domain.PdmNodeKind
import dev.reportgenerator.domain.Quantity
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import java.math.BigDecimal
import dev.reportgenerator.ir.IrGroup
import dev.reportgenerator.ir.IrTable
import dev.reportgenerator.template.DataValue

class PurchasedItemsTraversalTest {
    @Test
    fun `nested 2 x 2 x 3 and second branch 6 are summed as 18`() {
        val purchased = item(9, "Болт", adjustment = "1")
        val nested = assembly(3, "A.003", uses(purchased, 3.0))
        val parent = assembly(2, "A.002", uses(nested, 2.0))
        val second = assembly(4, "A.004", uses(purchased, 6.0))
        val root = root(uses(parent, 2.0), uses(second, 1.0))

        val data = root.toPurchasedItemsData()

        assertEquals(2, data.rows.size, "different immediate parents must remain separate for 'Куда входит'")
        assertEquals(0, BigDecimal("12.0").compareTo(data.rows.first { it.inclusion == "A.003" }.quantityOnProduct))
        assertEquals(0, BigDecimal("6.0").compareTo(data.rows.first { it.inclusion == "A.004" }.quantityOnProduct))
        assertEquals(BigDecimal("1"), data.rows.first().quantityAdjustment)
    }

    @Test
    fun `shared item has a final total after its parent occurrences`() {
        val shared = item(9, "Болт")
        val data = root(uses(assembly(2, "A.002", uses(shared, 3.0)), 2.0),
            uses(assembly(3, "A.003", uses(shared, 4.0)), 1.0)).toPurchasedItemsData()
        val records = data.itemRecords()
        assertEquals(3, records.size)
        assertEquals(0, BigDecimal.TEN.compareTo((records.last().fields.getValue("total") as DataValue.Decimal).value))
        val table = purchasedItemsReport(data).elements.single() as IrTable
        val group = table.content.single() as IrGroup
        assertEquals(2, group.rows.size)
        assertEquals("", group.rows.last().cells[1].text)
        assertEquals("A.003", group.rows.last().cells[5].text)
        kotlin.test.assertTrue(group.rows.last().cells[9].style.underline)
        assertEquals("10", group.rows.last().footer.single().cells[9].text)
    }

    @Test
    fun `inclusion uses parent specification designation`() {
        val specification = PdmNode(PdmNodeId(90), PdmNodeKind.Specification, attributes = attrs("ROOT СП"))
        val root = root(uses(item(9, "Болт"), 1.0))
        val data = root.copy(usages = root.usages + DocumentUsage(specification)).toPurchasedItemsData()
        assertEquals("ROOT СП", data.rows.single().inclusion)
    }

    @Test
    fun `negative adjustment is rejected`() {
        assertFailsWith<PurchasedItemsDataException> {
            root(uses(item(9, "Болт", adjustment = "-0,2"), 1.0)).toPurchasedItemsData()
        }
    }

    @Test
    fun `ordinary and selection occurrences of the same item remain separate`() {
        val shared = item(9, "Болт")
        val ordinary = uses(shared, 2.0)
        val selection = uses(shared, 3.0).copy(attributes = mapOf(
            LinkAttributeKey.SpecificationSection to AttributeValue.Text("Подборные элементы")))
        val rows = root(ordinary, selection).toPurchasedItemsData().rows
        assertEquals(listOf(false, true), rows.map { it.selectionRelated })
        assertEquals(listOf(2, 3), rows.map { it.quantityOnProduct.intValueExact() })
    }

    @Test
    fun `dimensions within an item name grow numerically`() {
        val rows = root(uses(item(9, "Болт М12x10"), 1.0), uses(item(10, "Болт М8x10"), 1.0),
            uses(item(11, "Болт М8x2"), 1.0)).toPurchasedItemsData().rows
        assertEquals(listOf("Болт М8x2", "Болт М8x10", "Болт М12x10"), rows.map { it.name })
    }

    @Test
    fun `kit quantity goes to in-kits column`() {
        val purchased = item(9, "DIN bearing")
        val kit = PdmNode(PdmNodeId(5), PdmNodeKind.Kit, attributes = attrs("K.001"), usages = listOf(uses(purchased, 4.0)))
        val row = root(uses(kit, 2.0)).toPurchasedItemsData().rows.single()
        assertEquals(BigDecimal.ZERO, row.quantityOnProduct)
        assertEquals(BigDecimal("8.00"), row.quantityInKits)
    }

    @Test
    fun `type without explicit purchased source is excluded`() {
        val notPurchased = item(9, "Болт", purchased = false)
        assertEquals(emptyList(), root(uses(notPurchased, 1.0)).toPurchasedItemsData().rows)
    }

    @Test
    fun `range quantity uses max quantity from composition link`() {
        val child = item(9, "Болт")
        val usage = uses(child, 1.0).copy(quantity = Quantity.Range(1.0, 4.0))
        val row = root(usage).toPurchasedItemsData().rows.single()
        assertEquals(0, BigDecimal("4").compareTo(row.quantityOnProduct))
    }

    @Test
    fun `document designation appends VP code without a space`() {
        val data = root(uses(item(9, "Болт"), 1.0)).toPurchasedItemsData()
        assertEquals("ROOTВП", data.documentDesignation)
    }

    @Test
    fun `invalid range quantity fails with path identifiers`() {
        val child = item(9, "Болт")
        val usage = uses(child, 1.0).copy(quantity = Quantity.Range(4.0, 1.0))
        val error = assertFailsWith<PurchasedItemsDataException> { root(usage).toPurchasedItemsData() }
        kotlin.test.assertTrue(error.message!!.contains("1 -> 9"))
    }

    @Test
    fun `cycle is rejected`() {
        val a0 = assembly(2, "A.002")
        val b = assembly(3, "A.003", uses(a0, 1.0))
        val a = a0.copy(usages = listOf(uses(b, 1.0)))
        val error = assertFailsWith<PurchasedItemsDataException> { root(uses(a, 1.0)).toPurchasedItemsData() }
        kotlin.test.assertTrue(error.message!!.contains("Cycle"))
    }

    @Test
    fun `items are grouped by product type and sorted alphabetically`() {
        val rows = root(
            uses(item(10, "Шайба Б"), 1.0),
            uses(item(11, "Болт Я"), 1.0),
            uses(item(12, "Болт А"), 1.0),
        ).toPurchasedItemsData().rows

        assertEquals(listOf(PurchasedItemGroup.BOLT, PurchasedItemGroup.BOLT, PurchasedItemGroup.WASHER), rows.map { it.group })
        assertEquals(listOf("Болт А", "Болт Я", "Шайба Б"), rows.map { it.name })
    }

    @Test
    fun `selection elements are placed after ordinary items inside product group`() {
        val selectionContainer = assembly(4, "Подборные элементы", uses(item(12, "Болт А"), 1.0))
        val rows = root(
            uses(selectionContainer, 1.0),
            uses(item(11, "Болт Я"), 1.0),
        ).toPurchasedItemsData().rows

        assertEquals(listOf("Болт Я", "Болт А"), rows.map { it.name })
        assertEquals(listOf(false, true), rows.map { it.selectionRelated })
    }

    @Test
    fun `nested own VP stops traversal while root own VP is ignored`() {
        val nestedItem = item(9, "Болт скрытый")
        val nestedVp = vp(91, "A.002 ВП")
        val nested = assembly(2, "A.002", uses(nestedItem, 1.0)).copy(
            attributes = attrs("A.002") + mapOf(AttributeKey.Name to AttributeValue.Text("Узел")),
            usages = listOf(DocumentUsage(nestedVp), uses(nestedItem, 1.0)),
        )
        val rootItem = item(10, "Шайба корневая")
        val data = root(uses(nested, 1.0), uses(rootItem, 1.0)).copy(
            usages = listOf(DocumentUsage(vp(90, "ROOT ВП")), uses(nested, 1.0), uses(rootItem, 1.0)),
        ).toPurchasedItemsData()

        assertEquals(listOf("Шайба корневая"), data.rows.map { it.name })
        assertEquals(PurchasedDocumentReference(2, "Узел", "A.002 ВП", "ROOT", BigDecimal("1.0")), data.references.single())
        assertEquals("ROOT ВП", data.documentDesignation)
    }

    @Test
    fun `print one designation and a ruled sum for two parents`() {
        val bolt = item(9, "Болт М8 ГОСТ 7798-70")
        val shared = bolt.copy(attributes = bolt.attributes +
            (AttributeKey.StandardDesignation to AttributeValue.Text("ГОСТ 7798-70")))
        val data = root(uses(assembly(2, "А-01", uses(shared, 2.0)), 1.0),
            uses(assembly(3, "А-02", uses(shared, 2.0)), 1.0)).toPurchasedItemsData()
        val table = purchasedItemsReport(data).elements.single() as IrTable
        val rows = (table.content.single() as IrGroup).rows
        // two occurrences of the same item: the name and the supply document are printed once,
        // the final total is a footer of the last occurrence (it moves with it across pages)
        assertEquals(listOf("Болт М8", ""), rows.map { it.cells[1].text })
        assertEquals("ГОСТ 7798-70", rows.first().cells[3].text)
        assertEquals(listOf("2", "2"), rows.map { it.cells[9].text })
        val total = rows.last().footer.single()
        assertEquals("4", total.cells[9].text)
        assertEquals(true, total.numbered)
        assertEquals(true, rows.last().cells[9].style.underline)
    }

    @Test
    fun `standard designation moves from the key to the supply document column`() {
        val child = item(9, "Болт М8 ГОСТ 7798-70").copy(
            attributes = item(9, "Болт").attributes +
                (AttributeKey.StandardDesignation to AttributeValue.Text("ГОСТ 7798-70"))
        )
        val row = root(uses(child, 2.0)).toPurchasedItemsData().rows.single()
        assertEquals("Болт М8", row.name)
        assertEquals("ГОСТ 7798-70", row.supplyDocument)
        kotlin.test.assertTrue(row.standard)
    }

    private fun root(vararg usages: CompositionUsage) = PdmNode(
        PdmNodeId(1), PdmNodeKind.Assembly,
        attributes = attrs("ROOT") + mapOf(AttributeKey.Name to AttributeValue.Text("Редуктор")),
        usages = usages.toList(),
    )

    private fun assembly(id: Int, designation: String, vararg usages: CompositionUsage) = PdmNode(
        PdmNodeId(id), PdmNodeKind.Assembly, attributes = attrs(designation), usages = usages.toList()
    )

    private fun item(id: Int, product: String, purchased: Boolean = true, adjustment: String? = null) = PdmNode(
        PdmNodeId(id), PdmNodeKind.Standard,
        attributes = buildMap {
            put(AttributeKey.SourceReceipt, AttributeValue.Text(if (purchased) "Покупное" else "Собственное"))
            put(AttributeKey.SupplyDocument, AttributeValue.Text("ГОСТ 1"))
            adjustment?.let { put(AttributeKey.AdjustmentQuantity, AttributeValue.Text(it)) }
        },
        key = NodeKey.Value(AttributeKey.Designation, product),
    )

    private fun vp(id: Int, designation: String) = PdmNode(
        PdmNodeId(id), PdmNodeKind.Unmapped("Ведомость покупных изделий"), attributes = attrs(designation)
    )

    private fun attrs(designation: String): Map<AttributeKey, AttributeValue> =
        mapOf(AttributeKey.Designation to AttributeValue.Text(designation))

    private fun uses(target: PdmNode, quantity: Double) = CompositionUsage(
        target = target,
        position = Field.Missing,
        quantity = Quantity.Exact(quantity),
        unit = Field.Value("pcs"),
        attributes = mapOf(LinkAttributeKey.SpecificationSection to AttributeValue.Text("Крепёж")),
    )
}
