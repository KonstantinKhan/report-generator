package dev.reportgenerator.reports.purchaseditems

import dev.reportgenerator.geometry.Insets
import dev.reportgenerator.geometry.mm
import dev.reportgenerator.ir.FlowTables
import dev.reportgenerator.ir.IrDocument
import dev.reportgenerator.ir.IrGroup
import dev.reportgenerator.ir.IrRow
import dev.reportgenerator.ir.PageSetup
import dev.reportgenerator.ir.Styles
import dev.reportgenerator.template.FlowBlock
import dev.reportgenerator.template.Template
import dev.reportgenerator.template.TemplateLoader
import dev.reportgenerator.template.TemplateResolver
import dev.reportgenerator.template.PageKind

private val template: Template by lazy {
    val yaml = requireNotNull(object {}.javaClass.getResourceAsStream("/purchased-items.yaml")) {
        "resource missing: /purchased-items.yaml"
    }.readBytes().toString(Charsets.UTF_8)
    TemplateLoader.load(yaml, Styles.named.keys)
}

fun purchasedItemsReport(data: PurchasedItemsData): IrDocument {
    val context = data.toDataContext()
    val index = template.blocks.indexOfFirst { it is FlowBlock && it.table != null }
    require(index >= 0) { "purchased-items.yaml has no flow table" }
    val flow = (template.blocks[index] as FlowBlock).table!!
    val first = TemplateResolver.resolve(template, PageKind.FIRST)
    val margins = template.sheet.margins
    val table = FlowTables.build(flow, context.schema, data.itemRecords(), "blocks[$index].table")
    val name = table.columns.indexOfFirst { it.id == "name" }
    val total = table.columns.indexOfFirst { it.id == "total" }
    val inclusion = table.columns.indexOfFirst { it.id == "inclusion" }
    val content = table.content.map { group ->
        if (group !is IrGroup) return@map group
        val rows = group.rows.flatMapIndexed { index, row ->
            val next = group.rows.getOrNull(index + 1)
            when {
                next == null -> listOf(row)
                next.cells[name].text.isNotEmpty() -> listOf(row, IrRow(row.cells.map { it.copy(text = "") }))
                next.cells[inclusion].text.isEmpty() -> listOf(row.copy(
                    constraints = row.constraints.copy(keepWithNext = true),
                    cells = row.cells.mapIndexed { i, cell ->
                        if (i == total) cell.copy(style = cell.style.copy(underline = true)) else cell
                    }
                ))
                else -> listOf(row)
            }
        }
        group.copy(rows = rows)
    }
    return IrDocument(
        PageSetup(
            format = first.sheet.format,
            margins = Insets(margins.top.mm, margins.right.mm, margins.bottom.mm, margins.left.mm),
            dataContext = context,
            staticTemplate = template,
            bindStaticSlots = false,
        ),
        listOf(table.copy(content = content)),
    )
}

