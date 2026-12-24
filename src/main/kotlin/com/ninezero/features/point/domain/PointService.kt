package com.ninezero.features.point.domain

import com.ninezero.core.common.config.Constants
import com.ninezero.core.common.config.PointType
import com.ninezero.core.common.exception.Errors
import com.ninezero.core.common.exception.InvalidPointException
import com.ninezero.core.common.exception.NotFoundException
import com.ninezero.core.common.util.*
import com.ninezero.core.database.entities.point.PointDao
import com.ninezero.core.database.entities.point.PointHistoryDao
import com.ninezero.core.database.entities.point.PointHistoryTable
import com.ninezero.core.database.entities.point.PointTable
import com.ninezero.features.notification.domain.NotificationSender
import com.ninezero.features.point.data.PointHistoryRepository
import com.ninezero.features.point.data.PointRepository
import com.ninezero.features.point.presentation.models.response.PointBalanceResponse
import com.ninezero.features.point.presentation.models.response.PointHistoryListResponse
import com.ninezero.features.point.toPointHistoryResponse
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.plus
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.neq
import java.math.BigDecimal
import kotlin.time.Duration.Companion.days

class PointService(
    private val pointRepository: PointRepository,
    private val pointHistoryRepository: PointHistoryRepository,
    private val notificationSender: NotificationSender,
    private val coroutineScope: CoroutineScope
) {
    private val logger = logger()

    /** 가입과 같은 트랜잭션에서 계정 생성 */
    suspend fun createPointAccountInTransaction(userId: Int): PointDao =
        pointRepository.findByUserId(userId) ?: pointRepository.createPointAccount(userId)

    // ===== 잔액 =====

    suspend fun getBalance(userId: Int): PointBalanceResponse {
        return query {
            val point = pointRepository.findByUserId(userId)
                ?: throw NotFoundException(Errors.Point.POINT_ACCOUNT_NOT_FOUND)

            val (expiringPoints, expiresAt) =
                nextExpiring(point.balance, pointHistoryRepository.findActiveEarns(userId, nowUtc()))

            PointBalanceResponse(
                balance = point.balance.toAmountString(),
                totalEarned = point.totalEarned.toAmountString(),
                totalUsed = point.totalUsed.toAmountString(),
                totalExpired = point.totalExpired.toAmountString(),
                expiringPoints = expiringPoints.toAmountString(),
                expiresAt = expiresAt
            )
        }
    }

    /** 먼저 만료될 금액과 시각, 먼저 받은 것부터 사용 */
    private fun nextExpiring(
        balance: BigDecimal,
        earnsLatestFirst: List<PointHistoryDao>
    ): Pair<BigDecimal, LocalDateTime?> {
        var left = balance
        var next: Pair<BigDecimal, LocalDateTime?> = BigDecimal.ZERO to null
        for (earn in earnsLatestFirst) {
            if (left <= BigDecimal.ZERO) break
            val remaining = earn.amount.min(left)
            next = remaining to earn.expiresAt
            left -= remaining
        }
        return next
    }

    // ===== 내역 =====

    suspend fun getHistory(
        userId: Int,
        page: Int,
        limit: Int,
        startDate: LocalDateTime? = null,
        endDate: LocalDateTime? = null,
        type: PointType? = null
    ): PointHistoryListResponse {
        val (validPage, validLimit) = validatePaginationParams(page, limit)
        // 업무 시간대 날짜를 UTC 조회 구간으로 변환
        val rangeStart = startDate?.date?.startOfBusinessDayUtc()
        val rangeEnd = endDate?.date?.plus(DatePeriod(days = 1))?.startOfBusinessDayUtc()

        return query {
            val histories = pointHistoryRepository.findByUserId(userId, validPage, validLimit, rangeStart, rangeEnd, type)
            val totalCount = pointHistoryRepository.countByUserId(userId, rangeStart, rangeEnd, type)

            val pagination = PaginationInfo(
                page = validPage,
                limit = validLimit,
                totalCount = totalCount.toInt()
            )

            createPagedResponse(
                items = histories.map { it.toPointHistoryResponse() },
                pagination = pagination
            )
        }
    }

    // ===== 적립 =====

    fun earnPointsInTransaction(
        userId: Int,
        amount: BigDecimal,
        orderId: Int,
        description: String
    ): BigDecimal {
        PointValidation.validatePointAmount(amount)
        PointValidation.validatePointReason(description)

        // 같은 사용자의 동시 적립을 직렬화한 뒤 멱등 판정
        val point = PointDao.find { PointTable.userId eq userId }.forUpdate().singleOrNull()
            ?.also { it.refresh(flush = false) }
            ?: PointDao.new { this.userId = userId }

        // 멱등 가드
        val alreadyEarned = PointHistoryDao.find { PointHistoryTable.orderId eq orderId }
            .any { it.type == PointType.EARN }
        if (alreadyEarned) return BigDecimal.ZERO

        val balanceBefore = point.balance
        val balanceAfter = balanceBefore.add(amount)
        val expiresAt = AppClock.clock.now()
            .plus(Constants.Point.EXPIRATION_DAYS.days)
            .toLocalDateTime(TimeZone.UTC)

        point.balance = balanceAfter
        point.totalEarned = point.totalEarned.add(amount)

        PointHistoryDao.new {
            this.userId = userId
            this.type = PointType.EARN
            this.amount = amount
            this.balanceBefore = balanceBefore
            this.balanceAfter = balanceAfter
            this.orderId = orderId
            this.description = description
            this.expiresAt = expiresAt
        }

        return amount
    }

    // ===== 사용 =====

    fun usePointsInTransaction(
        userId: Int,
        amount: BigDecimal,
        orderId: Int,
        orderAmount: BigDecimal
    ) {
        PointValidation.validatePointAmount(amount)

        val point = PointDao.find { PointTable.userId eq userId }.forUpdate().singleOrNull()
            ?.also { it.refresh(flush = false) }
            ?: throw NotFoundException(Errors.Point.POINT_ACCOUNT_NOT_FOUND)

        pointAmountError(amount, point.balance, orderAmount)?.let { throw InvalidPointException(it) }

        val balanceBefore = point.balance
        val balanceAfter = balanceBefore.subtract(amount)

        point.balance = balanceAfter
        point.totalUsed = point.totalUsed.add(amount)

        PointHistoryDao.new {
            this.userId = userId
            this.type = PointType.USE
            this.amount = amount
            this.balanceBefore = balanceBefore
            this.balanceAfter = balanceAfter
            this.orderId = orderId
            this.description = "주문 결제 시 포인트 사용"
        }
    }

    // ===== 환불 =====

    fun refundPointsInTransaction(
        userId: Int,
        amount: BigDecimal,
        orderId: Int
    ) {
        PointValidation.validatePointAmount(amount)

        val point = PointDao.find { PointTable.userId eq userId }.forUpdate().singleOrNull()
            ?.also { it.refresh(flush = false) }
            ?: throw NotFoundException(Errors.Point.POINT_ACCOUNT_NOT_FOUND)

        val balanceBefore = point.balance
        val balanceAfter = balanceBefore.add(amount)

        point.balance = balanceAfter

        PointHistoryDao.new {
            this.userId = userId
            this.type = PointType.REFUND
            this.amount = amount
            this.balanceBefore = balanceBefore
            this.balanceAfter = balanceAfter
            this.orderId = orderId
            this.description = "주문 취소로 인한 포인트 환불"
        }

        val expired = expiredRefundAmount(userId, orderId, balanceBefore, balanceAfter)
        if (expired > BigDecimal.ZERO) deductExpired(point, expired)
    }

    /** 돌려준 포인트 중 사용한 뒤 만료일이 지난 금액 */
    private fun expiredRefundAmount(
        userId: Int,
        orderId: Int,
        balanceBefore: BigDecimal,
        balanceAfter: BigDecimal
    ): BigDecimal {
        val usedAt = PointHistoryDao.find {
            (PointHistoryTable.userId eq userId) and
                    (PointHistoryTable.orderId eq orderId) and
                    (PointHistoryTable.type eq PointType.USE)
        }.firstOrNull()?.createdAt ?: return BigDecimal.ZERO

        val earnedAfter = usedAt.toInstant(TimeZone.UTC)
            .minus(Constants.Point.EXPIRATION_DAYS.days)
            .toLocalDateTime(TimeZone.UTC)
        val (expiredEarns, activeEarns) = PointHistoryDao.find {
            (PointHistoryTable.userId eq userId) and (PointHistoryTable.type eq PointType.EARN)
        }.partition { it.expiresAt == null }

        // 만료 전 적립분에 들어가지 못한 만큼이 만료분
        val active = activeEarns.sumOf { it.amount }
        val overflow = (balanceAfter - active).max(BigDecimal.ZERO) - (balanceBefore - active).max(BigDecimal.ZERO)
        val expiredSinceUse = expiredEarns.filter { it.createdAt > earnedAfter }.sumOf { it.amount }
        return overflow.min(expiredSinceUse)
    }

    // ===== 만료 =====

    suspend fun expirePoints(): Int {
        val now = nowUtc()
        val batchSize = 100
        var expiredCount = 0
        val processedNotifications = mutableListOf<Pair<Int, BigDecimal>>()

        while (true) {
            val batch = query {
                pointHistoryRepository.findExpiredPoints(now, batchSize).map { it.id.value }
            }

            if (batch.isEmpty()) break

            var clearedCount = 0
            for (historyId in batch) {
                // 하나가 실패해도 나머지가 막히지 않게 내역마다 트랜잭션 분리
                val expired = try {
                    query { expireHistory(historyId) }
                } catch (e: Exception) {
                    logger.error("포인트 만료 처리 실패 - historyId: {}, error: {}", historyId, e.message, e)
                    continue
                }

                clearedCount++
                expired?.let {
                    processedNotifications.add(it)
                    expiredCount++
                }
            }

            // 처리 못 한 내역만 남으면 중단
            if (clearedCount == 0) {
                logger.error("포인트 만료 처리 중단 - 처리 못 한 내역 {}건", batch.size)
                break
            }
        }

        coroutineScope.launch {  // 커밋 후 알림 발송
            // 분 단위 중복 제거에 합쳐지지 않게 사용자별 합산
            val expiredByUser = processedNotifications
                .groupBy({ it.first }, { it.second })
                .mapValues { (_, amounts) -> amounts.fold(BigDecimal.ZERO, BigDecimal::add) }
            expiredByUser.forEach { (userId, amount) ->
                try {
                    notificationSender.sendPointExpiredNotification(
                        userId = userId,
                        amount = amount
                    )
                } catch (e: Exception) {
                    logger.error("포인트 만료 알림 전송 실패 - userId: {}, error: {}", userId, e.message, e)
                }
            }
        }

        return expiredCount
    }

    /** 만료 내역 차감 결과, 차감했을 때만 사용자와 금액 */
    private fun expireHistory(historyId: Int): Pair<Int, BigDecimal>? {
        // 겹친 만료 처리가 이미 차감한 내역은 건너뜀
        val history = PointHistoryDao.find { PointHistoryTable.id eq historyId }.forUpdate().singleOrNull()
            ?.also { it.refresh(flush = false) } ?: return null
        val expiresAt = history.expiresAt ?: return null

        // 사용·환불과 같은 잠금으로 동시 변경 유실 방지
        val point = PointDao.find { PointTable.userId eq history.userId }.forUpdate().singleOrNull()
            ?.also { it.refresh(flush = false) }
        if (point == null) {
            // 잔액 없으면 만료일만 비움
            history.expiresAt = null
            return null
        }

        // 먼저 받은 것부터 쓴 것으로 보고 남은 만큼 차감
        val laterEarned = PointHistoryDao.find {
            (PointHistoryTable.userId eq history.userId) and
                    (PointHistoryTable.type eq PointType.EARN) and
                    (PointHistoryTable.expiresAt greaterEq expiresAt) and
                    (PointHistoryTable.id neq history.id)
        }.sumOf { it.amount }
        val remaining = (point.balance - laterEarned).min(history.amount)

        history.expiresAt = null
        if (remaining <= BigDecimal.ZERO) return null

        deductExpired(point, remaining)
        return history.userId to remaining
    }

    private fun deductExpired(point: PointDao, amount: BigDecimal) {
        val balanceBefore = point.balance
        val balanceAfter = balanceBefore.subtract(amount)

        point.balance = balanceAfter
        point.totalExpired = point.totalExpired.add(amount)

        PointHistoryDao.new {
            this.userId = point.userId
            this.type = PointType.EXPIRE
            this.amount = amount
            this.balanceBefore = balanceBefore
            this.balanceAfter = balanceAfter
            this.description = "포인트 유효기간 만료"
        }
    }
}
