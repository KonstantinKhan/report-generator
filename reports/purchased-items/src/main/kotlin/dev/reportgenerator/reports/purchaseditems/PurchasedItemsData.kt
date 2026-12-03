package dev.reportgenerator.reports.purchaseditems

import java.math.BigDecimal

enum class PurchasedItemGroup { BOLT, SCREW, RING, BEARING, OTHER, WASHER, KEY, DOCUMENT_REFERENCE }

private val nameParts = Regex("\\d+|\\D+")

// ГОСТ 4.5.2: dimensions grow numerically (M8, M10, M12), within the name/type.
internal val purchasedItemRowOrder: Comparator<PurchasedItemRow> = Comparator { left, right ->
    val group = compareValuesBy(left, right, { it.group.ordinal }, { it.selectionRelated })
    if (group != 0) group else {
        val a = nameParts.findAll(left.name.lowercase()).map { it.value }.toList()
        val b = nameParts.findAll(right.name.lowercase()).map { it.value }.toList()
        val name = a.zip(b).firstNotNullOfOrNull { (x, y) ->
            val compared = if (x.first().isDigit() && y.first().isDigit()) x.toBigInteger().compareTo(y.toBigInteger())
                else x.compareTo(y)
            compared.takeUnless { it == 0 }
        } ?: a.size.compareTo(b.size)
        if (name != 0) name else left.inclusion.compareTo(right.inclusion)
    }
}

fun purchasedItemGroup(name: String): PurchasedItemGroup = when (name.trim().substringBefore(' ').lowercase()) {
    "болт" -> PurchasedItemGroup.BOLT
    "винт" -> PurchasedItemGroup.SCREW
    "кольцо" -> PurchasedItemGroup.RING
    "подшипник" -> PurchasedItemGroup.BEARING
    "шайба" -> PurchasedItemGroup.WASHER
    "шпонка" -> PurchasedItemGroup.KEY
    else -> PurchasedItemGroup.OTHER
}

data class PurchasedItemsData(
    val documentDesignation: String,
    val documentName: String,
    val companyName: String? = null,
    val customerIndex: String? = null,
    val developedBy: String? = null,
    val primaryApplicability: String? = null,
    val version: String? = null,
    val state: String? = null,
    val lastModifiedNumber: String? = null,
    val rows: List<PurchasedItemRow>,
    val references: List<PurchasedDocumentReference> = emptyList(),
    val warnings: List<String> = emptyList(),
)

data class PurchasedItemRow(
    val itemId: Int,
    val group: PurchasedItemGroup,
    val name: String,
    val productCode: String? = null,
    val supplyDocument: String? = null,
    val supplier: String? = null,
    val inclusion: String,
    val unit: String,
    val quantityOnProduct: BigDecimal,
    val quantityInKits: BigDecimal,
    val quantityAdjustment: BigDecimal,
    val note: String? = null,
    val selectionRelated: Boolean = false,
    val standard: Boolean = true,
) {
    val quantityTotal: BigDecimal get() = quantityOnProduct + quantityInKits + quantityAdjustment
}

data class PurchasedDocumentReference(
    val parentId: Int,
    val name: String,
    val documentDesignation: String,
    val inclusion: String? = null,
    val quantity: BigDecimal? = null,
)

class PurchasedItemsDataException(message: String) : IllegalArgumentException(message)
