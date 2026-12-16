package dev.reportgenerator.reports.purchaseditems

import dev.reportgenerator.template.DataContext
import dev.reportgenerator.template.DataValue
import dev.reportgenerator.template.RecordBuilder
import dev.reportgenerator.template.dataContext

private val sections = listOf("STANDARD", "OTHER", "DOCUMENT_REFERENCE")

fun PurchasedItemsData.toDataContext(): DataContext = dataContext {
    doc {
        string("designation", documentDesignation)
        string("name", documentName)
        string("companyName", companyName)
        string("developedBy", developedBy)
        string("primaryApplicability", primaryApplicability)
        string("state", state)
        string("version", version)
        string("lastModifiedNumber", lastModifiedNumber)
    }
    item { itemFields(null, sections) }
}

fun PurchasedItemsData.itemRecords(): List<DataValue.Record> {
    val groups = sections
    val ordered = rows.sortedWith(compareBy({ it.selectionRelated }, { it.name.lowercase() }, { it.inclusion }))
    return ordered.groupBy { listOf(it.itemId, it.supplyDocument, it.unit, it.selectionRelated) }.values.flatMap { occurrences ->
        occurrences.mapIndexed { index, row ->
            dataContext { item { itemFields(if (index == 0) row else row.copy(name = "", productCode = null, supplyDocument = null, supplier = null), groups) } }.get("item") as DataValue.Record
        } + if (occurrences.size > 1) listOf(
            dataContext { item {
                itemFields(null, groups)
                enum("section", groups, if (occurrences.first().standard) "STANDARD" else "OTHER")
                decimal("total", occurrences.sumOf { it.quantityTotal })
            } }.get("item") as DataValue.Record
        ) else emptyList()
    } + references.groupBy { it.parentId to it.documentDesignation }.values.flatMap { occurrences ->
        occurrences.mapIndexed { index, reference ->
            dataContext { item {
                itemFields(null, groups)
                enum("section", groups, "DOCUMENT_REFERENCE")
                string("name", reference.name.takeIf { index == 0 })
                string("supplyDocument", reference.documentDesignation.takeIf { index == 0 })
                string("inclusion", reference.inclusion)
                decimal("onProduct", reference.quantity)
                decimal("total", reference.quantity)
            } }.get("item") as DataValue.Record
        } + if (occurrences.size > 1) listOf(dataContext { item {
            itemFields(null, groups)
            enum("section", groups, "DOCUMENT_REFERENCE")
            decimal("total", occurrences.mapNotNull { it.quantity }.sumOf { it })
        } }.get("item") as DataValue.Record) else emptyList()
    }
}

private fun RecordBuilder.itemFields(row: PurchasedItemRow?, groups: List<String>) {
    enum("section", groups, row?.let { if (it.standard) "STANDARD" else "OTHER" })
    string("name", row?.name)
    string("productCode", row?.productCode)
    string("supplyDocument", row?.supplyDocument)
    string("supplier", row?.supplier)
    string("inclusion", row?.inclusion)
    // Empty quantity cells match Form 5: zero is absence of a quantity in that column,
    // while a positive value is printed. The arithmetic stays in PurchasedItemRow.
    decimal("onProduct", row?.quantityOnProduct?.takeUnless { it.signum() == 0 })
    decimal("inKits", row?.quantityInKits?.takeUnless { it.signum() == 0 })
    decimal("adjustment", row?.quantityAdjustment?.takeUnless { it.signum() == 0 })
    decimal("total", row?.quantityTotal?.takeUnless { it.signum() == 0 })
    string("note", row?.note)
    decimal("selectionRank", row?.let { if (it.selectionRelated) java.math.BigDecimal.ONE else java.math.BigDecimal.ZERO })
}
