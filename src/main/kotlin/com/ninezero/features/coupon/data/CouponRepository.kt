package com.ninezero.features.coupon.data

import com.ninezero.core.common.config.CouponDiscountTarget
import com.ninezero.core.common.config.CouponStatus
import com.ninezero.core.common.config.CouponType
import com.ninezero.core.database.entities.coupon.CouponDao
import kotlinx.datetime.LocalDateTime
import java.math.BigDecimal

interface CouponRepository {

    // 쿠폰 생성
    suspend fun create(
        creatorId: Int,
        code: String,
        name: String,
        description: String?,
        type: CouponType,
        discountTarget: CouponDiscountTarget,
        discountValue: BigDecimal,
        minOrderAmount: BigDecimal,
        maxDiscountAmount: BigDecimal?,
        totalQuantity: Int,
        maxUseCount: Int,
        targetIds: String?,
        startDate: LocalDateTime,
        endDate: LocalDateTime
    ): CouponDao

    // 쿠폰 조회
    suspend fun findById(couponId: Int): CouponDao?
    suspend fun findByIds(couponIds: Collection<Int>): List<CouponDao>
    suspend fun findByCode(code: String): CouponDao?
    suspend fun findByCreatorId(creatorId: Int, page: Int, limit: Int): List<CouponDao>

    // 카운트
    suspend fun countByCreatorId(creatorId: Int): Long

    // 유효성 검사
    suspend fun existsByCode(code: String): Boolean

    // 쿠폰 수정
    suspend fun updateCoupon(
        couponId: Int,
        name: String?,
        description: String?,
        minOrderAmount: BigDecimal?,
        maxDiscountAmount: BigDecimal?,
        totalQuantity: Int?,
        maxUseCount: Int?,
        status: CouponStatus?,
        startDate: LocalDateTime?,
        endDate: LocalDateTime?,
        clearDescription: Boolean = false,
        clearMaxDiscountAmount: Boolean = false
    ): Boolean

    suspend fun disableActiveCouponsByCreator(creatorId: Int): Int

    // 쿠폰 삭제
    suspend fun deleteCoupon(couponId: Int): Boolean

    // 쿠폰 발급
    suspend fun findByCodeForUpdate(code: String): CouponDao?
    suspend fun incrementIssuedQuantity(couponId: Int): Boolean
}
