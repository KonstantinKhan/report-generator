package dev.reportgenerator.reports.specification

import dev.reportgenerator.domain.AttributeKey
import dev.reportgenerator.domain.CompositionUsage
import dev.reportgenerator.domain.DocumentUsage
import dev.reportgenerator.domain.NodeKey
import dev.reportgenerator.domain.PdmNode
import dev.reportgenerator.domain.PdmNodeKind
import dev.reportgenerator.domain.ReplacementType
import dev.reportgenerator.reports.specification.SpecificationOrder.sortedByDesignationAndName

/** Sections of the specification list. References to nested lists always follow the kits. */
enum class SpecificationListSection { ASSEMBLY, KIT, REFERENCE }

// Data of the specification list ("Ведомость спецификаций", ВС): one row per object (an assembly unit or a kit) of the whole
// product structure, the designation and the name are the ones of its specification. The cell "Куда входит" lists the
// parents of the object: the designation of the parent's specification and the quantity of the composition link, one line
// per link. The rows of a section are sorted as in the group specification (SpecificationOrder).
//
// The walk goes down the composition at any depth; the head specification is the first row. An object of the kind Assembly
// or Kit, a composition child of a walked node:
// - with an operational documents list of the code «ВС» is skipped with its whole subtree (it is not walked);
// - without a specification is skipped as a row, its children are still walked (decision: the object is not a parent in
//   the cells, so the links from it are not listed; a child of it gets the parents from its other links with a specification).
// One record per object: every root path contributes to its total, while every direct parent link is counted once
// in the parent's quantity. Parents are the walked objects with a specification (the root included).
//
// `rows` = the rows in the order of the sheet: the assemblies, then the kits, each by designation and name.
data class SpecificationListData(
    val documentDesignation: String,
    val documentName: String,
    val rows: List<SpecificationListRow>,
    // «Индекс заказчика» корня (null = атрибута нет или он пуст): в нижнюю ячейку основной надписи с представителем заказчика.
    val customerIndex: String? = null,
)

// One row of the sheet: the designation and the name of the object's specification. `section` is ASSEMBLY or KIT;
// `parents` = one line of "Куда входит" per link (empty: the object has no parent with a specification).
class SpecificationListRow(
    val section: SpecificationListSection,
    override val designation: String,
    override val name: String,
    val parents: List<SpecificationListParent>,
    val total: Double? = null,
    val notes: String? = null,
) : PositionedItem {
    override val position: Int? = null
}

// A line of "Куда входит": the designation of the parent's specification and the quantity of the composition link.
class SpecificationListParent(
    val designation: String,
    /** Null for a member of a permissible replacement: its quantity is printed in the notes. */
    val quantity: Double?,
    val quantityInProduct: Double? = null,
)

// The specification list data of a root node. The structure is the one of [specificationListQuery] (every depth, the
// specifications and the operational documents lists of the objects).
fun PdmNode.toSpecificationListData(): SpecificationListData {
    val rootSpecification = listSpecification()
        ?: throw SpecificationDataException("Root node ${id.asInt()}: specification is missing")
    val rootLabel = rootSpecification.labelOf()
    val (_, rootRowName) = rootSpecification.designationAndName()
    val rootRowDesignation = rootSpecification.listDesignation()
    val rootDesignation = documentNames().first
    val documentDesignation = specificationListDocument()?.listDesignation() ?: "$rootDesignation ВС"
    val documentName = listOf(rootRowName, "Ведомость спецификаций").joinToString("\n")
    val builders = LinkedHashMap<Int, RowBuilder>()
    val references = LinkedHashMap<Int, RowBuilder>()

    // ГОСТ includes the specification of the head product itself as the first row.
    builders[id.asInt()] = RowBuilder(
        section = SpecificationListSection.ASSEMBLY,
        designation = rootRowDesignation ?: throw SpecificationDataException(
            "Node ${rootSpecification.id.asInt()}: designation of the specification is missing"
        ),
        name = rootRowName,
        total = 1.0,
        baseNote = rootSpecification.attributes[AttributeKey.Note].textOrNull(),
    )

    // Each path is walked separately, so the total contains the product of quantities along every path.
    fun walk(node: PdmNode, label: String?, factor: Double, path: Set<Int>) {
        node.usages.filterIsInstance<CompositionUsage>()
            .filter { it.target.kind == PdmNodeKind.Assembly || it.target.kind == PdmNodeKind.Kit }
            .forEachIndexed { edgeIndex, usage ->
                val child = usage.target
                val childId = child.id.asInt()
                if (childId in path) {
                    throw SpecificationDataException("Cycle in composition: ${(path + childId).joinToString(" -> ")}")
                }
                val quantity = usage.quantityOf()
                val cumulativeQuantity = factor * quantity
                val specification = child.listSpecification()
                val childList = child.specificationListDocument()

                // A nested ВС stops this branch, but its own document is listed after the kits.
                if (childList != null) {
                    val listDesignation = childList.listDesignation()
                    val (_, childName) = specification?.designationAndName() ?: child.designationAndName()
                    val builder = references.getOrPut(childId) {
                        RowBuilder(
                            section = SpecificationListSection.REFERENCE,
                            designation = listDesignation ?: throw SpecificationDataException(
                                "Node ${childList.id.asInt()}: designation of the specification list is missing"
                            ),
                            name = childName,
                            total = 0.0,
                            baseNote = specification?.attributes?.get(AttributeKey.Note).textOrNull(),
                        )
                    }
                    if (label != null) builder.addParent(label, quantity, node.id.asInt(), edgeIndex, cumulativeQuantity)
                    builder.total = (builder.total ?: 0.0) + cumulativeQuantity
                    return@forEachIndexed
                }

                val replacementText = node.replacementTextOf(usage)
                if (specification != null) {
                    val builder = builders.getOrPut(childId) {
                            val (_, name) = specification.designationAndName()
                            val designation = specification.listDesignation()
                        RowBuilder(
                            section = if (child.kind == PdmNodeKind.Kit) {
                                SpecificationListSection.KIT
                            } else {
                                SpecificationListSection.ASSEMBLY
                            },
                            designation = designation ?: throw SpecificationDataException(
                                "Node ${specification.id.asInt()}: designation of the specification is missing"
                            ),
                            name = name,
                            total = 0.0,
                            baseNote = specification.attributes[AttributeKey.Note].textOrNull(),
                        )
                    }
                    // Direct assemblies and kits keep their quantities but omit the head designation in ВС.
                    val parentLabel = if (node.id == this.id) "" else label
                    if (replacementText != null) {
                        if (parentLabel != null) builder.addParent(parentLabel, null, node.id.asInt(), edgeIndex)
                        builder.replacementNotes += "${formatQuantity(quantity, false)} шт. $replacementText"
                        builder.replacement = true
                        builder.total = null
                    } else {
                        if (parentLabel != null) builder.addParent(parentLabel, quantity, node.id.asInt(), edgeIndex, cumulativeQuantity)
                        if (!builder.replacement) builder.total = (builder.total ?: 0.0) + cumulativeQuantity
                    }
                }
                walk(child, specification?.labelOf(), cumulativeQuantity, path + childId)
            }
    }
    walk(this, rootLabel, 1.0, setOf(id.asInt()))

    val headRow = builders.remove(id.asInt())!!.toRow()
    val rows = listOf(headRow) + listOf(SpecificationListSection.ASSEMBLY, SpecificationListSection.KIT).flatMap { section ->
        builders.values.filter { it.section == section }
            .map { it.toRow() }
            .sortedByDesignationAndName()
    } + references.values.map { it.toRow() }.sortedByDesignationAndName()
    return SpecificationListData(
        documentDesignation = documentDesignation,
        documentName = documentName,
        rows = rows,
        customerIndex = customerIndex() ?: rootSpecification.customerIndex(),
    )
}

// The builder of a row: the parents are added by the walk, the row is made once per object.
private class RowBuilder(
    val section: SpecificationListSection,
    val designation: String,
    val name: String,
    var total: Double? = null,
    val baseNote: String? = null,
) {
    private val parents = linkedMapOf<String, SpecificationListParent>()
    private val parentEdges = mutableSetOf<Pair<Int, Int>>()
    val replacementNotes = mutableListOf<String>()
    var replacement: Boolean = false

    fun addParent(designation: String, quantity: Double?, parentId: Int, edgeIndex: Int, cumulative: Double? = null) {
        // A shared parent is revisited along each root path. Count its direct link once,
        // while retaining separate links to the same child inside that specification.
        val newEdge = parentEdges.add(parentId to edgeIndex)
        val previous = parents[designation]
        val combined = if (previous == null) quantity
            else if (previous.quantity == null || quantity == null) null
            else if (newEdge) previous.quantity + quantity else previous.quantity
        val inProduct = if (previous == null) cumulative
            else if (previous.quantityInProduct == null || cumulative == null) null else previous.quantityInProduct + cumulative
        parents[designation] = SpecificationListParent(designation, combined, inProduct)
    }

    fun toRow(): SpecificationListRow = SpecificationListRow(
        section = section,
        designation = designation,
        name = name,
        parents = parents.values.toList(),
        total = total.takeUnless { replacement },
        notes = (listOfNotNull(baseNote) + replacementNotes).distinct().joinToString(" ").ifBlank { null },
    )
}

// The specification document of the object (the first document of the kind Specification), null when there is none.
private fun PdmNode.listSpecification(): PdmNode? = usages.filterIsInstance<DocumentUsage>()
    .firstOrNull { it.target.kind == PdmNodeKind.Specification }?.target

// The designation of a specification: a missing designation is a data problem (the cell of the parent has no text).
private fun PdmNode.labelOf(): String = listDesignation()
    ?: throw SpecificationDataException("Node ${id.asInt()}: designation of the specification is missing")

private fun PdmNode.listDesignation(): String? =
    (key as? NodeKey.Value)?.text?.trim()?.takeIf { it.isNotEmpty() } ?: designationAndName().first

private const val SPECIFICATION_LIST_CODE = "ВС"

private fun PdmNode.specificationListDocument(): PdmNode? = usages.filterIsInstance<DocumentUsage>()
    .map { it.target }
    .firstOrNull { document ->
        (document.kind == PdmNodeKind.OperationalDocumentsList || document.kind == PdmNodeKind.Unmapped("Ведомость")) &&
            document.attributes[AttributeKey.DocumentCode].textOrNull()?.trim() == SPECIFICATION_LIST_CODE
    }

private fun PdmNode.replacementTextOf(usage: CompositionUsage): String? {
    if (replacements.isEmpty()) return null
    val linkId = usage.linkId ?: return null
    val compositionByLinkId = usages.filterIsInstance<CompositionUsage>()
        .mapNotNull { candidate -> candidate.linkId?.let { it to candidate } }
        .toMap()
    val messages = replacements.filter { it.type == ReplacementType.Permissible }.mapNotNull { group ->
        val basic = group.variants.singleOrNull { it.basic }
            ?: throw SpecificationDataException("Replacement group ${group.id}: needs exactly one basic variant")
        val nonBasic = group.variants.filterNot { it.basic }
        when {
            linkId in basic.linkIds -> nonBasic.flatMap { it.linkIds }
                .counterpartDesignations(compositionByLinkId)
                .takeIf { it.isNotEmpty() }
                ?.let { "Допуск.замена на ${it.joinToString(" или ")}" }
            nonBasic.any { linkId in it.linkIds } -> basic.linkIds
                .counterpartDesignations(compositionByLinkId)
                .takeIf { it.isNotEmpty() }
                ?.let { "Взамен на ${it.joinToString(" или ")}" }
            else -> null
        }
    }
    return messages.distinct().joinToString("; ").ifBlank { null }
}

private fun List<Int>.counterpartDesignations(
    compositionByLinkId: Map<Int, CompositionUsage>,
): List<String> = mapNotNull { linkId ->
    compositionByLinkId[linkId]?.target?.let { target ->
        target.listSpecification()?.designationAndName()?.first ?: target.designationAndName().first
    }
}.distinct()
