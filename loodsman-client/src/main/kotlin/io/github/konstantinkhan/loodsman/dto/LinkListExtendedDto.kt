package io.github.konstantinkhan.loodsman.dto

import kotlinx.serialization.Serializable

@Serializable
data class LinkListExtendedDto(
    val linkTypeId: Int,
    val linkTypeName: String? = null,
    val linkTypeKind: Int,
    val linkTypeInverseName: String? = null,
)
