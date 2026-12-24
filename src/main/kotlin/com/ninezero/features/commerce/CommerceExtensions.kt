package com.ninezero.features.commerce

import com.ninezero.core.common.config.Constants
import com.ninezero.core.common.config.OrderStatus
import com.ninezero.core.common.config.ShippingStatus
import com.ninezero.core.common.config.SubscriptionPlanTier
import com.ninezero.core.common.util.decodeJsonToList
import com.ninezero.core.common.util.nowUtc
import com.ninezero.core.common.util.toAmountString
import com.ninezero.core.database.entities.commerce.*
import com.ninezero.features.commerce.domain.dealPricingAt
import com.ninezero.features.commerce.presentation.models.DetailContentBlock
import com.ninezero.features.commerce.presentation.models.response.*
import com.ninezero.features.tag.presentation.models.response.TagResponse
import com.ninezero.features.user.presentation.models.response.UserSummaryResponse
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.Json
import java.math.BigDecimal

fun ProductDao.toProductResponse(
    creator: UserSummaryResponse,
    canAccess: Boolean? = null,
    sectionTag: TagResponse? = null
): ProductResponse {
    val imageList = imageUrls.decodeJsonToList()
    val detailContentList = detailContent.decodeDetailContent()
    val tagList = tags.decodeJsonToList()
    val pricing = dealPricingAt(nowUtc())  // 타임딜 활성 시 딜가로 override

    return ProductResponse(
        id = id.value,
        creator = creator,
        name = name,
        description = description,
        price = pricing.price.toAmountString(),
        originalPrice = pricing.originalPrice?.toAmountString(),
        discountRate = pricing.discountRate,
        dealPrice = dealPrice?.toAmountString(),
        dealStartAt = dealStartAt,
        dealEndAt = dealEndAt,
        isDealActive = pricing.isDealActive,
        // 수정화면 prefill용 원본값
        basePrice = price.toAmountString(),
        baseOriginalPrice = originalPrice?.toAmountString(),
        stock = stock,
        categoryId = categoryId,
        brandName = brandName,
        imageUrls = imageList,
        detailContent = detailContentList,
        tags = tagList,
        sectionTag = sectionTag,
        status = status,
        viewCount = viewCount,
        likeCount = likeCount,
        salesCount = salesCount,
        rating = rating.toString(),
        reviewCount = reviewCount,
        isActive = isActive,
        shippingFee = Constants.Commerce.DEFAULT_SHIPPING_FEE.toAmountString(),
        requiredTier = requiredTier,
        canAccess = canAccess,
        createdAt = createdAt,
        updatedAt = updatedAt
    )
}

/** 상세 블록 JSON 디코드, 비었거나 깨졌으면 빈 목록 */
fun String?.decodeDetailContent(): List<DetailContentBlock> {
    if (isNullOrBlank()) return emptyList()
    return try {
        Json.decodeFromString<List<DetailContentBlock>>(this)
    } catch (_: Exception) {
        emptyList()
    }
}

fun extractDetailContentImageUrls(raw: String?): List<String> {
    return raw.decodeDetailContent()
        .filter { it.type == "image" }
        .mapNotNull { it.url }
}

fun CartDao.toCartItemResponse(productResponse: ProductResponse): CartItemResponse {
    val price = BigDecimal(productResponse.price)
    val subtotal = price.multiply(BigDecimal(quantity))

    return CartItemResponse(
        id = id.value,
        product = productResponse,
        quantity = quantity,
        subtotal = subtotal.toAmountString(),
        createdAt = createdAt
    )
}

fun OrderItemDao.toOrderItemResponse(
    productName: String,
    productImageUrl: String?,
    creatorId: Int? = null,
    creatorName: String? = null,
    creatorAvatarUrl: String? = null,
    hasReview: Boolean = false,
    reviewId: Int? = null,
    isProductActive: Boolean = true,
    requiredTier: SubscriptionPlanTier = SubscriptionPlanTier.FREE,
    canAccess: Boolean = true
): OrderItemResponse {
    val subtotal = price.multiply(BigDecimal(quantity))

    return OrderItemResponse(
        id = id.value,
        productId = productId,
        productName = productName,
        productImageUrl = productImageUrl,
        quantity = quantity,
        price = price.toAmountString(),
        originalPrice = originalPrice?.toAmountString(),
        subtotal = subtotal.toAmountString(),
        creatorId = creatorId,
        creatorName = creatorName,
        creatorAvatarUrl = creatorAvatarUrl,
        hasReview = hasReview,
        reviewId = reviewId,
        isProductActive = isProductActive,
        requiredTier = requiredTier,
        canAccess = canAccess
    )
}

fun OrderDao.toOrderResponse(
    items: List<OrderItemResponse>,
    status: OrderStatus,
    shippingStatus: ShippingStatus,
    payment: PaymentDao? = null,
    creatorGroups: List<OrderCreatorGroupResponse> = emptyList(),
    shippingFeeOverride: String? = null,
    trackingNumberOverride: String? = null,
    carrierOverride: String? = null,
    estimatedDeliveryDateOverride: LocalDateTime? = null,
    actualDeliveryDateOverride: LocalDateTime? = null,
    couponCode: String? = null
): OrderResponse {
    return OrderResponse(
        id = id.value,
        userId = userId,
        orderNumber = orderNumber,
        items = items,
        creatorGroups = creatorGroups,
        totalPrice = totalPrice.toAmountString(),
        status = status,
        shippingAddress = shippingAddress,
        shippingPhone = shippingPhone,
        shippingName = shippingName,
        paymentProvider = payment?.provider,
        paymentStatus = payment?.status,
        memo = memo,
        pointsUsed = pointsUsed.toAmountString(),
        couponDiscount = couponDiscount.toAmountString(),
        couponCode = couponCode,
        shippingFee = shippingFeeOverride ?: shippingFee.toAmountString(),
        // 서버 확정값
        totalEarnPoints = creatorGroups
            .sumOf { it.earnPoints.toBigDecimalOrNull() ?: BigDecimal.ZERO }
            .toAmountString(),
        trackingNumber = trackingNumberOverride ?: trackingNumber,
        carrier = carrierOverride ?: carrier,
        shippingStatus = shippingStatus,
        estimatedDeliveryDate = estimatedDeliveryDateOverride ?: estimatedDeliveryDate,
        actualDeliveryDate = actualDeliveryDateOverride ?: actualDeliveryDate,
        refundAmount = payment?.refundAmount?.toAmountString(),
        refundReason = payment?.refundReason,
        refundedAt = payment?.refundCompletedAt,
        createdAt = createdAt,
        updatedAt = updatedAt
    )
}

fun WishlistDao.toWishlistResponse(productResponse: WishlistProductResponse): WishlistResponse {
    return WishlistResponse(
        id = id.value,
        userId = userId,
        product = productResponse,
        createdAt = createdAt
    )
}

fun ReviewDao.toReviewResponse(
    author: UserSummaryResponse,
    productName: String? = null,
    productImageUrl: String? = null,
    canAccess: Boolean = true
): ReviewResponse {
    val imageList = images.decodeJsonToList()

    return ReviewResponse(
        id = id.value,
        user = author,
        productId = productId,
        orderId = orderId,
        rating = rating,
        content = content,
        images = imageList,
        productName = productName,
        productImageUrl = productImageUrl,
        canAccess = canAccess,
        createdAt = createdAt,
        updatedAt = updatedAt
    )
}

fun BillingKeyDao.toBillingKeyResponse(): BillingKeyResponse {
    return BillingKeyResponse(
        registered = true,
        cardCompany = cardCompany,
        cardNumberMasked = cardNumberMasked,
        cardType = cardType
    )
}

fun List<String>.normalizeProductImages(): List<String> {
    return this
        .filter { it.isNotBlank() }
        .distinct()
}

fun SubscriptionPlanTier.toDisplayName(): String {
    return when (this) {
        SubscriptionPlanTier.FREE -> "무료"
        SubscriptionPlanTier.TIER1 -> "1티어"
        SubscriptionPlanTier.TIER2 -> "2티어"
    }
}
