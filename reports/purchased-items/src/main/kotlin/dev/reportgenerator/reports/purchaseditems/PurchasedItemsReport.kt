package dev.reportgenerator.reports.purchaseditems

import dev.reportgenerator.geometry.Insets
import dev.reportgenerator.geometry.mm
import dev.reportgenerator.ir.FlowTables
import dev.reportgenerator.ir.IrDocument
import dev.reportgenerator.ir.IrGroup
import dev.reportgenerator.ir.IrRow
import dev.reportgenerator.ir.IrTotalRow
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

fun purchasedItemsReport(data: PurchasedItemsData, customerRepresentative: Boolean = false): IrDocument {
    val reportTemplate = if (customerRepresentative) template else template.copy(
        blocks = template.blocks.filterNot { it.id == "mainTitleRight" },
    )
    val context = data.toDataContext()
    val index = reportTemplate.blocks.indexOfFirst { it is FlowBlock && it.table != null }
    require(index >= 0) { "purchased-items.yaml has no flow table" }
    val flow = (reportTemplate.blocks[index] as FlowBlock).table!!
    val first = TemplateResolver.resolve(reportTemplate, PageKind.FIRST)
    val margins = template.sheet.margins
    val body = FlowTables.build(flow, context.schema, data.itemRecords(), "blocks[$index].table")
    val nameColumn = body.columns.indexOfFirst { it.id == "name" }
    val totalColumn = body.columns.indexOfFirst { it.id == "total" }
    val inclusion = body.columns.indexOfFirst { it.id == "inclusion" }
    fun attachTotals(rows: List<IrRow>): List<IrRow> {
        val result = mutableListOf<IrRow>()
        for (row in rows) {
            if (row.cells[nameColumn].text.isEmpty() && row.cells[inclusion].text.isEmpty() &&
                row.cells[totalColumn].text.isNotEmpty()) {
                val previous = result.removeLast()
                val cells = previous.cells.mapIndexed { column, cell ->
                    if (column == totalColumn) cell.copy(style = cell.style.copy(underline = true)) else cell
                }
                result += previous.copy(cells = cells, footer = listOf(IrTotalRow(row.cells, numbered = true)))
            } else result += row
        }
        // A blank separator between the records (PR #5 look): a plain empty row — numbered with the records and
        // outside the keepWithNext chain of the record's total footer.
        return result.flatMapIndexed { index, row ->
            val next = result.getOrNull(index + 1)
            if (next != null && next.cells[nameColumn].text.isNotEmpty())
                listOf(row, IrRow(row.cells.map { it.copy(text = "", manualLines = null) }))
            else listOf(row)
        }
    }
    return IrDocument(
        PageSetup(
            format = first.sheet.format,
            margins = Insets(margins.top.mm, margins.right.mm, margins.bottom.mm, margins.left.mm),
            dataContext = context,
            staticTemplate = reportTemplate,
            bindStaticSlots = false,
        ),
        listOf(body.copy(occurrenceColumns = inclusion..totalColumn, content = body.content.map { element ->
            if (element is IrGroup) element.copy(rows = attachTotals(element.rows)) else element
        })),
    )
}

