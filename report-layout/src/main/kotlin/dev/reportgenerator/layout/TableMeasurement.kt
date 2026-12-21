package dev.reportgenerator.layout

import dev.reportgenerator.geometry.Length
import dev.reportgenerator.geometry.mm
import dev.reportgenerator.ir.IrCell
import dev.reportgenerator.ir.IrColumn
import dev.reportgenerator.ir.IrGroup
import dev.reportgenerator.ir.IrSpanRow
import dev.reportgenerator.ir.IrLineNumbers
import dev.reportgenerator.ir.IrRow
import dev.reportgenerator.ir.IrTable
import dev.reportgenerator.ir.IrTotalRow
import dev.reportgenerator.ir.LayoutConstraints
import dev.reportgenerator.ir.Styles
import dev.reportgenerator.ir.TextStyle

private val CELL_PADDING: Length = 1.mm

data class MeasuredLine(
    val text: String,
    val style: TextStyle,
    val x: Length,
    val width: Length,
    val lineIndex: Int
)

data class MeasuredRow(
    val lines: List<MeasuredLine>,
    val lineHeight: Length,
    val height: Length
)

sealed interface LayoutBlock {
    val constraints: LayoutConstraints
    val path: String
    val height: Length
}

// Legacy path (IrTable.rowHeight == null): auto height, no cell borders. Untouched by the
// fixed-height/bordered rewrite below — still exercised by generic (non-specification) tables.
data class GroupHeaderBlock(
    val row: MeasuredRow,
    override val constraints: LayoutConstraints,
    override val path: String
) : LayoutBlock {
    override val height: Length get() = row.height
}

data class DataRowBlock(
    val row: MeasuredRow,
    override val constraints: LayoutConstraints,
    override val path: String
) : LayoutBlock {
    override val height: Length get() = row.height
}

// IrTable.rowHeight != null path: every physical row (data, group-title, blank spacer/filler) is
// one of these — fixed height, always bordered per column (LayoutEngine.drawBorderedRow), text
// alignment honored (unlike the legacy path, where IrCell.align is ignored for body rows).
// numbered: a physical row of a data record, it takes the next IrLineNumbers number when the page is drawn
// (titles, spacers, totals and fillers are not numbered here).
data class BorderedRowBlock(
    val cells: List<IrCell>,
    val columns: List<IrColumn>,
    val offsets: List<Length>,
    val rowHeight: Length,
    override val constraints: LayoutConstraints,
    override val path: String,
    val numbered: Boolean = false,
    val continuesRecord: Boolean = false
) : LayoutBlock {
    override val height: Length get() = rowHeight
}

fun columnOffsets(columns: List<IrColumn>, contentLeft: Length): List<Length> {
    var x = contentLeft
    return columns.map { column ->
        val start = x
        x += column.width
        start
    }
}

fun measureRow(
    row: IrRow,
    columns: List<IrColumn>,
    offsets: List<Length>,
    textMeasurer: TextMeasurer
): MeasuredRow {
    val measurements = row.cells.mapIndexed { index, cell ->
        textMeasurer.measure(cell.text, cell.style, columns[index].width) to cell
    }

    val lineHeight = measurements
        .filter { (measurement, _) -> measurement.lineCount > 0 }
        .maxOfOrNull { (measurement, _) -> measurement.height / measurement.lineCount }
        ?: Length.ZERO

    val lines = measurements.flatMapIndexed { index, (measurement, cell) ->
        measurement.lines.mapIndexed { lineIndex, text ->
            MeasuredLine(text, cell.style, offsets[index], columns[index].width, lineIndex)
        }
    }

    val maxLineCount = measurements.maxOfOrNull { (measurement, _) -> measurement.lineCount } ?: 0
    val height = lineHeight * maxLineCount + CELL_PADDING

    return MeasuredRow(lines, lineHeight, height)
}

fun measureGroupHeader(
    title: String,
    tableWidth: Length,
    contentLeft: Length,
    textMeasurer: TextMeasurer
): MeasuredRow {
    val style = Styles.heading
    val measurement = textMeasurer.measure(title, style, tableWidth)
    val lineHeight = if (measurement.lineCount > 0) measurement.height / measurement.lineCount else Length.ZERO

    val lines = measurement.lines.mapIndexed { lineIndex, text ->
        MeasuredLine(text, style, contentLeft, tableWidth, lineIndex)
    }

    val height = lineHeight * measurement.lineCount + CELL_PADDING
    return MeasuredRow(lines, lineHeight, height)
}

// A logical IrRow can wrap (by word, per column) into several physical table rows when
// IrTable.rowHeight is fixed: rather than growing one row's height to fit multiple lines (the
// legacy auto-height behavior), overflow spills into a whole new bordered physical row. Columns
// that don't need continuation (position/quantity/etc., normally single-line) naturally come back
// blank on lineIndex > 0 — no separate "don't repeat on continuation" branch needed.
fun splitRowIntoPhysicalRows(row: IrRow, columns: List<IrColumn>, textMeasurer: TextMeasurer): List<List<IrCell>> {
    val linesPerColumn = row.cells.mapIndexed { index, cell ->
        textMeasurer.measure(
            cell.text, cell.style, cellTextWidth(columns[index].width),
            breakLongWords = true, keepNormativeReference = cell.keepNormativeReference
        ).lines
    }
    val physicalCount = (linesPerColumn.maxOfOrNull { it.size } ?: 0).coerceAtLeast(1)

    return (0 until physicalCount).map { lineIndex ->
        row.cells.mapIndexed { index, cell ->
            val ownLines = linesPerColumn[index]
            val text = when {
                // stickToFirstRow/stickToLastRow assume a single-line value anchored to one edge
                // of a row stretched by some OTHER column wrapping (e.g. a long "Наименование").
                // If this column's OWN text needs more than one line (e.g. a material's "0,35 кг"
                // overflowing the narrow "Кол." column), that assumption doesn't hold — fall back
                // to normal per-line rendering so no line is silently dropped.
                columns[index].stickToFirstRow && ownLines.size <= 1 -> {
                    if (lineIndex == 0) ownLines.firstOrNull() ?: "" else ""
                }
                columns[index].stickToLastRow && ownLines.size <= 1 -> {
                    if (lineIndex == physicalCount - 1) ownLines.firstOrNull() ?: "" else ""
                }
                else -> {
                    // Normal: show text for this line, empty if doesn't exist
                    ownLines.getOrNull(lineIndex) ?: ""
                }
            }
            cell.copy(text = text)
        }
    }
}

// Width actually available to text inside a bordered cell: the column minus FRAME_CELL_PADDING on
// BOTH sides, for every alignment. LEFT text is drawn 1mm off the left border (drawBorderedRow), so
// wrapping against the full column let a line run into the right border; the same margin on the
// right keeps the text block symmetric, and centered text gets the same limit so a full-width
// line never touches either border.
internal fun cellTextWidth(columnWidth: Length): Length =
    maxOf(columnWidth - FRAME_CELL_PADDING * 2, Length.ZERO)

fun blankBorderedRow(columns: List<IrColumn>, offsets: List<Length>, rowHeight: Length, path: String): BorderedRowBlock =
    BorderedRowBlock(
        cells = columns.map { IrCell("") },
        columns = columns,
        offsets = offsets,
        rowHeight = rowHeight,
        constraints = LayoutConstraints.Default,
        path = path
    )

// The block with `number` written into the cell of column index `column` (IrLineNumbers: style / align of the row cell stay).
internal fun BorderedRowBlock.withLineNumber(column: Int, number: Long, numbers: IrLineNumbers): BorderedRowBlock =
    copy(cells = cells.mapIndexed { i, cell ->
        if (i == column) cell.copy(text = number.toString(), style = numbers.style, align = numbers.align) else cell
    })

// A blank filler row whose cell `column` shows `number` (IrLineNumbers.fillBlank).
internal fun numberedFillerRow(
    columns: List<IrColumn>, offsets: List<Length>, rowHeight: Length, path: String, column: Int, number: Long, numbers: IrLineNumbers
): BorderedRowBlock = blankBorderedRow(columns, offsets, rowHeight, path).let { blank ->
    blank.copy(cells = blank.cells.mapIndexed { i, cell ->
        if (i == column) IrCell(number.toString(), numbers.style, align = numbers.align) else cell
    })
}

private fun withKeepWithNext(block: LayoutBlock): LayoutBlock = when (block) {
    is GroupHeaderBlock -> block.copy(constraints = block.constraints.copy(keepWithNext = true))
    is DataRowBlock -> block.copy(constraints = block.constraints.copy(keepWithNext = true))
    is BorderedRowBlock -> block.copy(constraints = block.constraints.copy(keepWithNext = true))
}

fun buildBlocks(
    table: IrTable,
    offsets: List<Length>,
    tableWidth: Length,
    contentLeft: Length,
    textMeasurer: TextMeasurer,
    tablePath: String
): List<LayoutBlock> {
    val rowHeight = table.rowHeight
    require(table.lineNumbers == null || rowHeight != null) { "line numbers (IrTable.lineNumbers) need a fixed IrTable.rowHeight" }
    table.lineNumbers?.let { numbers ->
        require(table.columns.any { it.id == numbers.column }) {
            "line numbers column '${numbers.column}' is not a column of the table (${table.columns.joinToString { it.id }})"
        }
    }
    return if (rowHeight != null) {
        buildBorderedBlocks(table, offsets, tableWidth, contentLeft, rowHeight, textMeasurer, tablePath)
    } else {
        buildLegacyBlocks(table, offsets, tableWidth, contentLeft, textMeasurer, tablePath)
    }
}

private fun buildLegacyBlocks(
    table: IrTable,
    offsets: List<Length>,
    tableWidth: Length,
    contentLeft: Length,
    textMeasurer: TextMeasurer,
    tablePath: String
): List<LayoutBlock> {
    require(table.footer.isEmpty() && table.content.none {
        (it is IrGroup && (it.footer.isNotEmpty() || it.rows.any { row -> row.footer.isNotEmpty() })) ||
            (it is IrRow && it.footer.isNotEmpty())
    }) {
        "total rows (IrRow.footer / IrGroup.footer / IrTable.footer) need a fixed IrTable.rowHeight"
    }
    val blocks = mutableListOf<LayoutBlock>()

    table.content.forEachIndexed { elementIndex, element ->
        when (element) {
            is IrGroup -> {
                val headerPath = "$tablePath/Group[${element.title}]"
                val headerRow = measureGroupHeader(element.title, tableWidth, contentLeft, textMeasurer)
                val headerBlock = GroupHeaderBlock(headerRow, element.constraints, headerPath)

                val rowBlocks = element.rows.mapIndexed { rowIndex, row ->
                    val rowPath = "$headerPath/Row[$rowIndex]"
                    DataRowBlock(measureRow(row, table.columns, offsets, textMeasurer), row.constraints, rowPath)
                }

                val groupBlocks: List<LayoutBlock> = listOf(headerBlock) + rowBlocks

                val effective = if (element.constraints.keepTogether && groupBlocks.size > 1) {
                    groupBlocks.mapIndexed { i, block -> if (i < groupBlocks.lastIndex) withKeepWithNext(block) else block }
                } else {
                    groupBlocks
                }

                blocks += effective
            }

            is IrRow -> {
                val rowPath = "$tablePath/Row[$elementIndex]"
                blocks += DataRowBlock(measureRow(element, table.columns, offsets, textMeasurer), element.constraints, rowPath)
            }

            is IrSpanRow -> throw IllegalArgumentException("span rows (IrSpanRow) need a fixed IrTable.rowHeight")
        }
    }

    return blocks
}

// Every physical row — group title, blank spacer, or a (possibly word-wrapped) data line — is a
// BorderedRowBlock so it's uniformly bordered per column. The spacer rule around a group title
// (IrGroupTitle.spacerBefore blanks before, spacerAfter after; 2 / 1 on the specification form) is
// expressed here as a keepWithNext chain (blanks, header, blanks all bind to the next block, ending at
// the group's first data line) so they can never be split by a page break or left orphaned at the
// bottom of a page — independent of the group's own keepTogether (which only decides whether the
// WHOLE group binds). IrGroupTitle.keepWithRows = false drops the chain.
//
// Total rows (IrGroup.footer, IrTable.footer) are bordered rows after the data. They chain backwards: the block
// before the footer (the group's last data line, or the last block of its title prefix when it has no data
// rows; for the table footer the last block of the table) and all footer rows but the last bind forward, so the
// footer is always in one unit with the line it totals and never starts a page alone. The chain adds
// 1 + footer rows to the unit; LayoutOverflowException needs such a unit taller than a whole page.
private fun buildBorderedBlocks(
    table: IrTable,
    offsets: List<Length>,
    tableWidth: Length,
    contentLeft: Length,
    rowHeight: Length,
    textMeasurer: TextMeasurer,
    tablePath: String
): List<LayoutBlock> {
    val blocks = mutableListOf<LayoutBlock>()
    val title = table.groupTitle
    val numberStructural = table.lineNumbers?.numberStructural == true

    // `numbered`: the lines of a data record (IrLineNumbers); titles and totals pass false.
    fun physicalRowBlocks(row: IrRow, path: String, numbered: Boolean = false): List<BorderedRowBlock> =
        splitRowIntoPhysicalRows(row, table.columns, textMeasurer).mapIndexed { lineIndex, cells ->
            BorderedRowBlock(cells, table.columns, offsets, rowHeight, row.constraints, "$path/Line[$lineIndex]", numbered,
                continuesRecord = table.keepRecordsTogether && numbered && lineIndex > 0)
        }

    // The physical rows of a footer, each one a plain bordered row. A total is numbered when the template numbers
    // structural rows (numberStructural) or when the total itself is marked `numbered` (a substantive total).
    fun footerBlocks(footer: List<IrTotalRow>, path: String): List<BorderedRowBlock> =
        footer.flatMapIndexed { i, total ->
            physicalRowBlocks(IrRow(total.cells), "$path/Total[$i]", numbered = numberStructural || total.numbered)
        }

    // The physical rows of a data record, preceded by its sub-title rows (IrRow.subTitle) bound to the first data
    // line (like the group title prefix, IrGroupTitle.keepWithRows = false drops the chain).
    fun recordBlocks(row: IrRow, path: String): List<BorderedRowBlock> {
        val physical = physicalRowBlocks(row, path, numbered = true)
        val footer = footerBlocks(row.footer, path)
        val data = if (footer.isEmpty()) physical else {
            physical.dropLast(1) + (physical.takeLast(1) + footer).mapIndexed { index, block ->
                if (index < footer.size) block.copy(constraints = block.constraints.copy(keepWithNext = true)) else block
            }
        }
        val text = row.subTitle ?: return data
        val sub = requireNotNull(table.subTitle) { "IrRow.subTitle needs IrTable.subTitle (the look of the sub-title row)" }
        val column = table.columns.indexOfFirst { it.id == sub.column }
        require(column >= 0) { "sub-title column '${sub.column}' is not a column of the table (${table.columns.joinToString { it.id }})" }
        val titleRow = IrRow(
            cells = table.columns.mapIndexed { i, _ -> if (i == column) IrCell(text, style = sub.style, align = sub.align) else IrCell("") },
            constraints = row.constraints
        )
        val titleBlocks = physicalRowBlocks(titleRow, "$path/SubTitle")
        return (if (title.keepWithRows) titleBlocks.map { it.copy(constraints = it.constraints.copy(keepWithNext = true)) } else titleBlocks) + data
    }

    // Keep designation and quantities in lockstep. Wrapped names and notes use their
    // own columns and must not insert blank lines between occurrences.
    fun groupRecords(rows: List<IrRow>, path: String): List<BorderedRowBlock> {
        val range = table.occurrenceColumns
            ?: return rows.flatMapIndexed { i, row -> recordBlocks(row, "$path/Row[$i]") }
        require(!range.isEmpty() && range.first > 0 && range.last < table.columns.size)
        val result = mutableListOf<BorderedRowBlock>()
        var i = 0
        while (i < rows.size) {
            val start = i++
            val first = rows[start]
            val recordPath = "$path/Row[$start]"
            while (i < rows.size && rows[i].cells.take(range.first).all { it.text.isEmpty() } &&
                rows[i].cells.slice(range).any { it.text.isNotEmpty() }) i++
            if (i == start + 1) {
                result += recordBlocks(first, recordPath)
                continue
            }
            val lines = mutableListOf<MutableList<IrCell>>()
            val empty = first.cells.map { it.copy(text = "", manualLines = null) }
            fun place(row: IrRow, columns: IntRange, offset: Int): Int {
                val wrapped = splitRowIntoPhysicalRows(IrRow(row.cells.slice(columns)), table.columns.slice(columns), textMeasurer)
                wrapped.forEachIndexed { line, cells ->
                    while (lines.size <= offset + line) lines += empty.toMutableList()
                    cells.forEachIndexed { col, cell -> lines[offset + line][columns.first + col] = cell }
                }
                return offset + wrapped.size
            }
            place(first, 0 until range.first, 0)
            val notes = range.last + 1 until table.columns.size
            var next = 0
            var nextNote = 0
            for (row in rows.subList(start, i)) {
                if (notes.any { row.cells[it].text.isNotEmpty() }) {
                    nextNote = place(row, notes, maxOf(next, nextNote))
                }
                next = place(row, range, next)
            }
            // Put the total directly below the last quantity, even alongside a long note.
            val lastOccurrence = next - 1
            for (total in rows[i - 1].footer) next = place(IrRow(total.cells), range, next)
            lines.forEachIndexed { line, cells ->
                val bind = line in lastOccurrence until next - 1
                result += BorderedRowBlock(cells, table.columns, offsets, rowHeight,
                    first.constraints.copy(keepWithNext = bind), "$recordPath/Line[$line]", numbered = true)
            }
        }
        return result
    }

    table.content.forEachIndexed { elementIndex, element ->
        when (element) {
            is IrGroup -> {
                val headerPath = "$tablePath/Group[${element.title}]"
                val titleColumnIndex = title.column?.let { id -> table.columns.indexOfFirst { it.id == id } }

                // A title too wide for its cell must wrap onto a new physical row, exactly like a
                // data cell would (splitRowIntoPhysicalRows) — not overflow its fixed 8mm height
                // into the rows around it.
                val headerBlocks = if (titleColumnIndex != null && titleColumnIndex >= 0) {
                    val titleRow = IrRow(
                        cells = table.columns.mapIndexed { i, _ ->
                            if (i == titleColumnIndex) IrCell(element.title, style = title.style, align = title.align) else IrCell("")
                        },
                        constraints = element.constraints
                    )
                    physicalRowBlocks(titleRow, headerPath, numbered = numberStructural)
                } else {
                    listOf(
                        BorderedRowBlock(
                            cells = listOf(IrCell(element.title, style = title.style, align = title.align)),
                            columns = listOf(IrColumn("groupHeader", tableWidth)),
                            offsets = listOf(contentLeft),
                            rowHeight = rowHeight,
                            constraints = element.constraints,
                            path = headerPath,
                            numbered = numberStructural
                        )
                    )
                }

                val blanksBefore = (0 until title.spacerBefore).map {
                    blankBorderedRow(table.columns, offsets, rowHeight, "$headerPath/Blank[$it]").copy(numbered = numberStructural)
                }
                val blanksAfter = (0 until title.spacerAfter).map {
                    blankBorderedRow(table.columns, offsets, rowHeight, "$headerPath/Blank[${title.spacerBefore + it}]")
                        .copy(numbered = numberStructural)
                }

                val rowBlocks = groupRecords(element.rows, headerPath)

                val prefix = blanksBefore + headerBlocks + blanksAfter
                val footer = footerBlocks(element.footer, headerPath)
                val unit = prefix + rowBlocks + footer
                // first block of the chain that ends in the footer: the line it totals
                val footerChainStart = (unit.size - footer.size - 1).coerceAtLeast(0)

                val effective = unit.mapIndexed { i, block ->
                    // Every block of the prefix binds forward (blanks -> header line(s) ->
                    // blanksAfter), and the last one binds to the FIRST data line only — so a title
                    // plus its spacers can never be stranded at the bottom of a page, while the
                    // rest of a long group stays free to break. A group without data rows has
                    // nothing to bind to (and must not bind to the next group's spacers). The
                    // whole group binds together only when keepTogether says so.
                    val inPrefix = title.keepWithRows && (i < prefix.size - 1 || (i == prefix.size - 1 && rowBlocks.isNotEmpty()))
                    val boundToRows = element.constraints.keepTogether && i < unit.lastIndex
                    val inFooterChain = footer.isNotEmpty() && i >= footerChainStart && i < unit.lastIndex
                    if (inPrefix || boundToRows || inFooterChain) withKeepWithNext(block) else block
                }

                blocks += effective
            }

            is IrRow -> {
                blocks += recordBlocks(element, "$tablePath/Row[$elementIndex]")
            }

            is IrSpanRow -> blocks += spanRowBlocks(element, table.columns, offsets, rowHeight, textMeasurer, "$tablePath/Span[$elementIndex]")
        }
    }

    val footer = footerBlocks(table.footer, tablePath)
    if (footer.isNotEmpty()) {
        if (blocks.isNotEmpty()) blocks[blocks.lastIndex] = withKeepWithNext(blocks.last())
        blocks += footer.mapIndexed { i, block -> if (i < footer.lastIndex) withKeepWithNext(block) else block }
    }

    return blocks
}

// A spanning row: its text wraps over the width of the columns from..to, every physical line is a bordered row. The
// span is one merged column of the row; the other columns of the table stay their own bordered cells (their vertical
// lines are drawn in the span row too), and no border is drawn inside the span. The span is contiguous and in column
// order; an unknown column is a template bug.
private fun spanRowBlocks(
    row: IrSpanRow,
    columns: List<IrColumn>,
    offsets: List<Length>,
    rowHeight: Length,
    textMeasurer: TextMeasurer,
    path: String
): List<BorderedRowBlock> {
    val from = columns.indexOfFirst { it.id == row.from }
    val to = columns.indexOfFirst { it.id == row.to }
    require(from >= 0 && to >= from) { "span row $path: columns '${row.from}'..'${row.to}' are not a column range of the table" }
    val merged = IrColumn(row.from, columns.subList(from, to + 1).map { it.width }.reduce { a, b -> a + b })
    val spanColumns = columns.take(from) + merged + columns.drop(to + 1)
    val spanOffsets = columnOffsets(spanColumns, offsets.first())
    val spanCells = spanColumns.indices.map { if (it == from) row.cell else IrCell("") }
    return splitRowIntoPhysicalRows(IrRow(spanCells), spanColumns, textMeasurer).mapIndexed { lineIndex, cells ->
        BorderedRowBlock(cells, spanColumns, spanOffsets, rowHeight, row.constraints, "$path/Line[$lineIndex]")
    }
}

fun groupIntoUnits(blocks: List<LayoutBlock>): List<List<LayoutBlock>> {
    val units = mutableListOf<List<LayoutBlock>>()
    var i = 0
    while (i < blocks.size) {
        val unit = mutableListOf(blocks[i])
        var j = i
        while (blocks[j].constraints.keepWithNext && j + 1 < blocks.size) {
            j += 1
            unit += blocks[j]
        }
        units += unit
        i = j + 1
    }
    return units
}
