package dev.reportgenerator.reports.specification

import dev.reportgenerator.domain.AttributeKey
import dev.reportgenerator.domain.AttributeValue
import dev.reportgenerator.domain.CompositionUsage
import dev.reportgenerator.domain.DocumentUsage
import dev.reportgenerator.domain.Field
import dev.reportgenerator.domain.PdmNode
import dev.reportgenerator.domain.PdmNodeId
import dev.reportgenerator.domain.PdmNodeKind
import dev.reportgenerator.domain.Quantity
import dev.reportgenerator.domain.ReplacementGroup
import dev.reportgenerator.domain.ReplacementType
import dev.reportgenerator.domain.ReplacementVariant
import dev.reportgenerator.domain.Usage
import dev.reportgenerator.domain.VariantUsage
import io.kotest.core.spec.style.ShouldSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe

// The matrix of the group specification: a row per item of the union of the main part and the executions, a value per
// execution column ("х" for documentation, "-" for no item or a zero quantity, otherwise the quantity).
class GroupSpecificationDataTest : ShouldSpec({

    var nextId = 100
    fun node(kind: PdmNodeKind, designation: String, name: String, id: Int = nextId++) = PdmNode(
        id = PdmNodeId(id),
        kind = kind,
        attributes = mapOf(
            AttributeKey.Designation to AttributeValue.Text(designation),
            AttributeKey.Name to AttributeValue.Text(name),
        ),
    )

    fun part(designation: String) = node(PdmNodeKind.Part, designation, "Деталь $designation")

    fun link(target: PdmNode, quantity: Quantity = Quantity.Exact(1.0)) = CompositionUsage(
        target = target,
        position = Field.Missing,
        quantity = quantity,
        unit = Field.Missing,
    )

    fun execution(designation: String, vararg usages: Usage) = PdmNode(
        id = PdmNodeId(nextId++),
        kind = PdmNodeKind.Assembly,
        attributes = mapOf(
            AttributeKey.Designation to AttributeValue.Text(designation),
            AttributeKey.Name to AttributeValue.Text("Изделие $designation"),
        ),
        usages = usages.toList(),
    )

    fun root(vararg usages: Usage, variants: List<PdmNode> = emptyList()) = PdmNode(
        id = PdmNodeId(1),
        kind = PdmNodeKind.Assembly,
        attributes = mapOf(
            AttributeKey.Designation to AttributeValue.Text("ИЗД.00"),
            AttributeKey.Name to AttributeValue.Text("Изделие"),
        ),
        usages = usages.toList() + variants.map { VariantUsage(target = it) },
    )

    fun nameOf(node: PdmNode): String = (node.attributes[AttributeKey.Name] as AttributeValue.Text).value

    fun rowOf(data: GroupSpecificationData, node: PdmNode): GroupRow =
        data.rows.single { it.item.name == nameOf(node) }

    should("show the quantity of an item in every execution column and a dash where the item is not") {
        val a = part("АБ.01")
        val b = part("АБ.02")
        val c = part("АБ.03")
        val v1 = execution("ИЗД-2", link(a, Quantity.Exact(2.0)), link(c, Quantity.Exact(3.0)))
        val v2 = execution("ИЗД-10", link(b, Quantity.Exact(1.0)))
        val data = root(link(a, Quantity.Exact(2.0)), link(b, Quantity.Exact(1.0)), variants = listOf(v1, v2))
            .toGroupSpecificationData()

        data.executions shouldBe listOf("ИЗД.00", "ИЗД-2", "ИЗД-10")
        rowOf(data, a).values shouldBe listOf("2", "2", "-")
        rowOf(data, b).values shouldBe listOf("1", "-", "1")
        rowOf(data, c).values shouldBe listOf("-", "3", "-")
    }

    should("take the lower bound of a quantity range") {
        val a = part("АБ.01")
        val data = root(link(a, Quantity.Range(1.0, 5.0))).toGroupSpecificationData()

        rowOf(data, a).values shouldBe listOf("1")
    }

    should("keep quantities and legacy notes for permissible replacements") {
        val basic = part("АБ.01")
        val replacement = part("АБ.02")
        val data = root(
            link(basic, Quantity.Exact(4.0)).copy(position = Field.Value(5), linkId = 101),
            link(replacement, Quantity.Range(2.0, 5.0)).copy(position = Field.Value(7), linkId = 102),
        ).copy(replacements = listOf(
            ReplacementGroup(
                id = 1, name = null, type = ReplacementType.Permissible, inCurrentConfiguration = true,
                variants = listOf(
                    ReplacementVariant(11, null, true, listOf(101), true),
                    ReplacementVariant(12, null, false, listOf(102), true),
                ),
            ),
        )).toGroupSpecificationData()

        rowOf(data, basic).values shouldBe listOf("4")
        rowOf(data, basic).item.notes shouldBe listOf("Допуск. замена на поз. 7")
        rowOf(data, replacement).values shouldBe listOf("2")
        rowOf(data, replacement).item.notes shouldBe listOf("2 шт.", "Наиб. кол. 5", "примен. взамен поз. 5")
    }

    should("show the mark х in every column for a documentation row") {
        val drawing = node(PdmNodeKind.AssemblyDrawing, "СБ.00", "Сборочный чертёж")
        val variant = execution("ИЗД-2")
        val data = root(
            DocumentUsage(target = drawing),
            variants = listOf(variant),
        ).toGroupSpecificationData()

        rowOf(data, drawing).values shouldBe listOf("х", "х")
    }

    should("order direct documents by the shared code priorities and omit specifications and unlabelled documents") {
        fun doc(kind: PdmNodeKind, designation: String, code: String): DocumentUsage {
            val target = node(kind, designation, designation)
            return DocumentUsage(target.copy(attributes = target.attributes + (AttributeKey.DocumentCode to AttributeValue.Text(code))))
        }
        val data = root(
            doc(PdmNodeKind.AssemblyDrawing, "АБ.03", "СБ"),
            doc(PdmNodeKind.DetailDrawing, "АБ.04", "ЧД"),
            doc(PdmNodeKind.Unmapped("Инструкция"), "АБ.01", "ИМ"),
            doc(PdmNodeKind.Unmapped("Извещение"), "АБ.05", "И2"),
            doc(PdmNodeKind.Unmapped("Прочий документ"), "АБ.02", "другой"),
            doc(PdmNodeKind.Unmapped("Прочий документ"), "АБ.07", " "),
            doc(PdmNodeKind.Specification, "АБ.00", "МД"),
            DocumentUsage(node(PdmNodeKind.AssemblyDrawing, "", " ")),
        ).toGroupSpecificationData()

        data.rows.map { it.item.designation } shouldBe listOf("АБ.04", "АБ.03", "АБ.05", "АБ.01", "АБ.02", "АБ.07")
    }

    should("merge first-level part models from all executions by id without taking other part documents or nested models") {
        val kind = PdmNodeKind.Unmapped("3D-модель детали")
        val shared = node(kind, "МОД.2", "Модель из основного исполнения")
        val variantOnly = node(kind, "МОД.3", "Модель только в исполнении")
        val drawing = node(PdmNodeKind.DetailDrawing, "ЧД.1", "Чертёж детали")
        val subpart = part("АБ.03").copy(usages = listOf(DocumentUsage(node(kind, "МОД.4", "Глубже первого уровня"))))
        val subassembly = execution("АБ.04", link(subpart), DocumentUsage(node(kind, "МОД.5", "Документ дочерней сборки")))
        val rootPart = part("АБ.01").copy(usages = listOf(DocumentUsage(shared), DocumentUsage(drawing)))
        val variantPart = part("АБ.02").copy(usages = listOf(
            DocumentUsage(shared.copy(attributes = shared.attributes + (AttributeKey.Name to AttributeValue.Text("Другая строка")))),
            DocumentUsage(variantOnly),
        ))
        val variant = execution("ИЗД-2", link(variantPart))

        val data = root(DocumentUsage(shared), link(rootPart), link(subassembly), variants = listOf(variant))
            .toGroupSpecificationData()

        val documents = data.rows.filter { it.item.section == SpecificationSection.DOCUMENTATION }
        documents.map { it.item.name } shouldBe listOf(nameOf(shared), nameOf(variantOnly))
        documents.map { it.values } shouldBe listOf(listOf("х", "х"), listOf("х", "х"))
    }

    should("keep a row whose every column is a dash") {
        val a = part("АБ.01")
        val variant = execution("ИЗД-2")
        val data = root(link(a, Quantity.Exact(0.0)), variants = listOf(variant)).toGroupSpecificationData()

        rowOf(data, a).values shouldBe listOf("-", "-")
    }

    should("show a material as its number with a decimal comma") {
        val material = node(PdmNodeKind.Material, "Сталь 45", "Сталь 45")
        val variant = execution("ИЗД-2", link(material, Quantity.Exact(0.35)))
        val data = root(link(material, Quantity.Exact(0.35)), variants = listOf(variant)).toGroupSpecificationData()

        rowOf(data, material).values shouldBe listOf("0,35", "0,35")
    }

    should("take a row with the same item and a different quantity as another row") {
        val a = part("АБ.01")
        val variant = execution("ИЗД-2", link(a, Quantity.Exact(3.0)))
        val data = root(link(a, Quantity.Exact(2.0)), variants = listOf(variant)).toGroupSpecificationData()

        data.rows.map { it.item.name to it.values } shouldBe listOf(nameOf(a) to listOf("2", "-"), nameOf(a) to listOf("-", "3"))
    }

    should("have no rows without items") {
        root().toGroupSpecificationData().rows.shouldBeEmpty()
    }
})
