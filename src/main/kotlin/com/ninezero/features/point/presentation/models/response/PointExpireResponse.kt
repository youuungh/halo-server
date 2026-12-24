package com.ninezero.features.point.presentation.models.response

import kotlinx.serialization.Serializable

@Serializable
data class PointExpireResponse(
    val expiredCount: Int,
    val message: String
)
