package com.ninezero.features.coupon.presentation.models.response

import kotlinx.serialization.Serializable

@Serializable
data class CouponExpireResponse(
    val expiredCount: Int,
    val message: String
)
