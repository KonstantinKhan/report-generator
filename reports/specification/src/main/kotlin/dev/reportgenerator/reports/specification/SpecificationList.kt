package dev.reportgenerator.reports.specification

import dev.reportgenerator.geometry.Insets
import dev.reportgenerator.geometry.PageFormat
import dev.reportgenerator.geometry.mm
import dev.reportgenerator.ir.FlowTables
import dev.reportgenerator.ir.IrDocument
import dev.reportgenerator.ir.IrGroup
import dev.reportgenerator.ir.IrCell
import dev.reportgenerator.ir.IrTotalRow
import dev.reportgenerator.ir.TextAlign
import dev.reportgenerator.ir.StaticSlot
import dev.reportgenerator.ir.document
import dev.reportgenerator.ir.frames.GostSpecTemplate

// The specification list sheet ("Ведомость спецификаций", ВС): A3 landscape (420 x 297), the working area 395 x 287 with the
// left margin of 20 mm (binding strip), the rest 5 mm. The sheet template is resources/templates/gost-spec-list.yaml (its
// geometry is the same as the constants below). There are no left-margin and spec-left blocks on this sheet.
private val LIST_MARGINS = Insets(top = 5.mm, right = 5.mm, bottom = 5.mm, left = 20.mm)

// A3 landscape: PageFormat.A3 is the portrait sheet (297 x 420) in report-geometry; the list is 420 x 297 (no such constant).
private val A3_LANDSCAPE = PageFormat("A3L", 420.mm, 297.mm)

// Specification list: one flow table of the whole list (the rows of the sheet, the sections, the parents in "Куда входит").
// The title blocks are the same as on the group sheet; the customer representative table is on when `customerRepresentative`.
fun specificationList(data: SpecificationListData, customerRepresentative: Boolean = true): IrDocument {
    val dataContext = data.toDataContext()
    val sheet = GostSpecTemplate.LIST_LANDSCAPE

    return document {
        title(data.documentName)

        pageSetup(
            format = A3_LANDSCAPE,
            margins = LIST_MARGINS,
            frame = sheet.frameSpec(StaticSlot.FRAME),
            dataContext = dataContext,
            continuationFrame = sheet.frameSpec(StaticSlot.CONTINUATION_FRAME),
            mainTitleRightTable = if (customerRepresentative) sheet.frameSpec(StaticSlot.MAIN_TITLE_RIGHT) else null,
            belowFrame = sheet.frameSpec(StaticSlot.BELOW_FRAME),
            staticTemplate = sheet.template,
        )

        val body = FlowTables.build(sheet.flowTable, dataContext.schema, data.itemRecords(), sheet.flowTablePath)
        val totalColumn = body.columns.indexOfFirst { it.id == "total" }
        val sections = SpecificationListSection.entries.filter { section -> data.rows.any { it.section == section } }.iterator()
        table(body.copy(content = body.content.flatMap { element ->
            if (element !is IrGroup) listOf(element) else {
                val section = sections.next()
                val records = data.rows.filter { it.section == section }
                val withTotals = element.copy(rows = element.rows.mapIndexed { index, row ->
                    val source = records[index]
                    val withTotal = if (!source.hasParentTotals()) row else row.copy(footer = listOf(IrTotalRow(
                        row.cells.mapIndexed { column, cell ->
                            if (column == totalColumn) cell.copy(text = formatQuantity(source.total!!, false))
                            else IrCell("", align = TextAlign.CENTER)
                        }
                    )))
                    if (source === data.rows.last()) withTotal else withTotal.copy(
                        footer = withTotal.footer + IrTotalRow(row.cells.map { it.copy(text = "") })
                    )
                })
                if (withTotals.title.isEmpty()) withTotals.rows else listOf(withTotals)
            }
        }))
    }
}
