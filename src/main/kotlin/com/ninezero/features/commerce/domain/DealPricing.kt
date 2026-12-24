package com.ninezero.features.commerce.domain

import com.ninezero.core.common.util.nowUtc
import com.ninezero.core.common.util.toAmountString
import com.ninezero.core.database.entities.commerce.ProductDao
import com.ninezero.features.commerce.presentation.models.response.ProductResponse
import kotlinx.datetime.LocalDateTime
import java.math.BigDecimal
import java.math.RoundingMode

/** 상품·캐시·주문 청구 공용 타임딜 가격 */
data class DealPricing(
    val price: BigDecimal,
    val originalPrice: BigDecimal?,
    val discountRate: Int?,
    val isDealActive: Boolean
)

fun computeDealPricing(
    now: LocalDateTime,
    price: BigDecimal,
    originalPrice: BigDecimal?,
    dealPrice: BigDecimal?,
    dealStartAt: LocalDateTime?,
    dealEndAt: LocalDateTime?
): DealPricing {
    // 딜가 > 0이고 시작 이상 종료 미만 구간
    val active = dealPrice != null && dealStartAt != null && dealEndAt != null &&
        dealPrice > BigDecimal.ZERO && now >= dealStartAt && now < dealEndAt
    val actualPrice = if (active) dealPrice else price  // 타임딜 활성 시 딜가, 아니면 판매가
    val actualOriginal = if (active) (originalPrice ?: price) else originalPrice  // 타임딜 활성 시 원가 또는 판매가, 아니면 원가

    // 저장 자릿수로 맞춰 문자열 복원값도 같은 할인율
    val discountRate = if (actualOriginal != null && actualOriginal > BigDecimal.ZERO) {
        val original = actualOriginal.setScale(2, RoundingMode.HALF_UP)
        val discount = ((original - actualPrice.setScale(2, RoundingMode.HALF_UP)) / original) * BigDecimal(100)
        discount.setScale(0, RoundingMode.HALF_UP).toInt()
    } else {
        null
    }
    return DealPricing(actualPrice, actualOriginal, discountRate, active)
}

fun ProductDao.dealPricingAt(now: LocalDateTime = nowUtc()): DealPricing =
    computeDealPricing(now, price, originalPrice, dealPrice, dealStartAt, dealEndAt)

/** 캐시된 응답의 딜 반영 가격을 지금 기준으로 다시 계산 */
fun ProductResponse.withCurrentDeal(now: LocalDateTime = nowUtc()): ProductResponse {
    val pricing = computeDealPricing(
        now = now,
        price = BigDecimal(basePrice),
        originalPrice = baseOriginalPrice?.let { BigDecimal(it) },
        dealPrice = dealPrice?.let { BigDecimal(it) },
        dealStartAt = dealStartAt,
        dealEndAt = dealEndAt
    )
    return copy(
        price = pricing.price.toAmountString(),
        originalPrice = pricing.originalPrice?.toAmountString(),
        discountRate = pricing.discountRate,
        isDealActive = pricing.isDealActive
    )
}
