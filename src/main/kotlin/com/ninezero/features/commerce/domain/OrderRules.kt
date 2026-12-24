package com.ninezero.features.commerce.domain

import com.ninezero.core.common.config.Carrier
import com.ninezero.core.common.config.Constants
import com.ninezero.core.common.config.OrderStatus
import com.ninezero.core.common.config.PaymentStatus
import com.ninezero.core.common.config.ShippingStatus
import com.ninezero.core.common.config.SubscriptionPlanTier
import com.ninezero.core.common.exception.ConflictException
import com.ninezero.core.common.exception.Errors
import com.ninezero.core.common.exception.ForbiddenException
import com.ninezero.core.common.exception.UserNotFoundException
import com.ninezero.core.common.util.nowUtc
import com.ninezero.core.common.util.utcFromNow
import com.ninezero.core.database.entities.commerce.OrderDao
import com.ninezero.core.database.entities.commerce.OrderItemDao
import com.ninezero.core.database.entities.commerce.OrderShipmentDao
import com.ninezero.core.database.entities.commerce.ProductDao
import com.ninezero.features.commerce.data.PaymentRepository
import com.ninezero.features.commerce.presentation.models.response.OrderCreatorGroupResponse
import com.ninezero.features.user.data.UserRepository
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.format
import kotlinx.serialization.json.Json
import java.math.BigDecimal
import java.math.RoundingMode
import kotlin.time.Duration.Companion.days

// ===== 금액 계산 =====

/** 그룹 취소로 되돌릴 금액 */
internal data class GroupCancelAmounts(
    val gross: BigDecimal,
    val couponShare: BigDecimal,
    val net: BigDecimal,
    val pointShare: BigDecimal
) {
    /** 현금 환불액 */
    val cashRefund: BigDecimal get() = (net - pointShare).coerceAtLeast(BigDecimal.ZERO).setScale(0, RoundingMode.DOWN)  // 토스 요청액과 같은 원 단위
}

internal fun calcGroupCancelAmounts(
    creatorId: Int,
    pointsUsed: BigDecimal,
    orderItems: List<OrderItemDao>,
    products: Map<Int, ProductDao>,
    shipmentsBefore: List<OrderShipmentDao>
): GroupCancelAmounts {
    val shipmentsByCreator = shipmentsBefore.associateBy { it.creatorId }
    val gross = calcGroupGross(creatorId, orderItems, products, shipmentsByCreator)
    // 이 그룹에 귀속된 쿠폰 할인
    val couponShare = shipmentsByCreator[creatorId]?.couponDiscount ?: BigDecimal.ZERO
    val net = (gross - couponShare).coerceAtLeast(BigDecimal.ZERO)
    // 포인트는 순액 비율로 배분
    val activeNet = shipmentsBefore
        .filter { it.status != OrderStatus.CANCELLED }
        .sumOf { shipment ->
            (calcGroupGross(shipment.creatorId, orderItems, products, shipmentsByCreator) - shipment.couponDiscount)
                .coerceAtLeast(BigDecimal.ZERO)
        }

    return GroupCancelAmounts(
        gross = gross,
        couponShare = couponShare,
        net = net,
        pointShare = splitDiscount(pointsUsed, net, activeNet)
    )
}

private fun calcGroupGross(
    creatorId: Int,
    orderItems: List<OrderItemDao>,
    products: Map<Int, ProductDao>,
    shipmentsByCreator: Map<Int, OrderShipmentDao>
): BigDecimal {
    val itemSubtotal = orderItems
        .filter { item -> products[item.productId]?.creatorId == creatorId }
        .sumOf { it.price.multiply(BigDecimal(it.quantity)) }

    val shippingFee = shipmentsByCreator[creatorId]?.shippingFee ?: BigDecimal.ZERO
    return itemSubtotal.add(shippingFee)
}

private fun splitDiscount(
    totalDiscount: BigDecimal,
    targetGross: BigDecimal,
    totalGross: BigDecimal
): BigDecimal {
    if (totalDiscount <= BigDecimal.ZERO || targetGross <= BigDecimal.ZERO || totalGross <= BigDecimal.ZERO) {
        return BigDecimal.ZERO
    }

    // 1P 단위, 끝자리는 마지막 남은 그룹이 잔액째 받음
    return totalDiscount
        .multiply(targetGross)
        .divide(totalGross, 0, RoundingMode.HALF_UP)
        .coerceAtMost(totalDiscount)
}

// ===== 배송 상태 병합 =====

internal fun mergeOrderState(
    order: OrderDao,
    shipments: List<OrderShipmentDao>
) {
    val activeShipments = shipments.filter { it.status != OrderStatus.CANCELLED }
    val activeStates = activeShipments.map { FulfillmentState(it.status, it.shippingStatus, it.trackingNumber) }
    order.status = mergeActiveStatus(activeStates)
    order.shippingStatus = mergeActiveShippingStatus(activeStates)

    val singleActiveShipment = activeShipments.singleOrNull()
    order.trackingNumber = singleActiveShipment?.trackingNumber
    order.carrier = singleActiveShipment?.carrier
    order.estimatedDeliveryDate = singleActiveShipment?.estimatedDeliveryDate
    order.actualDeliveryDate = singleActiveShipment?.actualDeliveryDate
}

internal fun mergeOrderStatus(
    order: OrderDao,
    creatorGroups: List<OrderCreatorGroupResponse>
): OrderStatus =
    if (creatorGroups.isEmpty()) order.status else mergeActiveStatus(creatorGroups.activeStates())

internal fun mergeShippingStatus(
    creatorGroups: List<OrderCreatorGroupResponse>
): ShippingStatus = mergeActiveShippingStatus(creatorGroups.activeStates())

/** 배송과 판매자 그룹에서 상태 병합에 쓰는 값 */
private data class FulfillmentState(
    val status: OrderStatus,
    val shippingStatus: ShippingStatus,
    val trackingNumber: String?
)

private fun List<OrderCreatorGroupResponse>.activeStates(): List<FulfillmentState> =
    filter { it.status != OrderStatus.CANCELLED }
        .map { FulfillmentState(it.status, it.shippingStatus, it.trackingNumber) }

private fun mergeActiveStatus(states: List<FulfillmentState>): OrderStatus = when {
    states.isEmpty() -> OrderStatus.CANCELLED
    states.all { it.status == OrderStatus.DELIVERED } -> OrderStatus.DELIVERED
    states.any {
        it.status == OrderStatus.CONFIRMED ||
            it.status == OrderStatus.DELIVERED ||
            !it.trackingNumber.isNullOrBlank() ||
            it.shippingStatus != ShippingStatus.PREPARING
    } -> OrderStatus.CONFIRMED
    else -> OrderStatus.PENDING
}

private fun mergeActiveShippingStatus(states: List<FulfillmentState>): ShippingStatus = when {
    states.isEmpty() -> ShippingStatus.PREPARING
    states.all { it.shippingStatus == ShippingStatus.DELIVERED } -> ShippingStatus.DELIVERED
    states.any { it.shippingStatus == ShippingStatus.OUT_FOR_DELIVERY } -> ShippingStatus.OUT_FOR_DELIVERY
    states.any { it.shippingStatus == ShippingStatus.IN_TRANSIT } -> ShippingStatus.IN_TRANSIT
    states.any { it.shippingStatus == ShippingStatus.SHIPPED } -> ShippingStatus.SHIPPED
    else -> ShippingStatus.PREPARING
}

// ===== 주문 생성 보조 =====

internal fun deserializeSubscriptionTiers(json: String?): Map<Int, SubscriptionPlanTier> {
    if (json.isNullOrBlank()) return emptyMap()
    return try {
        Json.decodeFromString<Map<Int, SubscriptionPlanTier>>(json)
    } catch (_: Exception) {
        emptyMap()
    }
}

/** 날짜8 + 난수8 주문번호 */
internal fun generateOrderNumber(): String {
    val now = nowUtc()  // 충돌 시 DB unique 제약 가드
    val datePart = now.date.format(LocalDate.Formats.ISO_BASIC)
    val randomPart = (10_000_000..99_999_999).random()
    return "$datePart$randomPart"
}

internal fun calcEstimatedDeliveryDate(carrier: String): LocalDateTime {
    val deliveryDays = Carrier.find(carrier)?.deliveryDays ?: Constants.Commerce.DELIVERY_DAYS_DEFAULT
    return utcFromNow(deliveryDays.days)
}

// ===== 접근 판정 =====

internal suspend fun requireCreatorRole(userRepository: UserRepository, creatorId: Int) {
    val user = userRepository.findUserById(creatorId)
        ?: throw UserNotFoundException(Errors.User.USER_INFO_NOT_FOUND)
    if (!user.role.isCreatorOrAdmin) {
        throw ForbiddenException(Errors.Commerce.Order.CREATOR_PERMISSION_REQUIRED)
    }
}

internal suspend fun requirePaid(paymentRepository: PaymentRepository, orderId: Int) {
    if (paymentRepository.findByOrderId(orderId)?.status != PaymentStatus.COMPLETED) {
        throw ConflictException(Errors.Commerce.Order.ORDER_NOT_PAID)
    }
}
