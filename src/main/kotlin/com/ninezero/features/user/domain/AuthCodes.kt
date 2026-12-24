package com.ninezero.features.user.domain

import com.ninezero.core.common.config.Constants
import com.ninezero.core.common.exception.TooManyRequestsException
import com.ninezero.core.common.util.utcFromNow
import kotlinx.datetime.LocalDateTime
import java.security.SecureRandom
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours

/** 발송 실패 시 되돌릴 직전 발송 기록 */
internal data class CodeSendState(val sentCount: Int, val lastSentAt: LocalDateTime?)

/** 재전송 대기와 시간당 상한을 통과한 최근 1시간 발송 수 */
internal fun checkCodeSendLimit(
    sentCount: Int,
    lastSentAt: LocalDateTime?,
    resendWait: Duration,
    maxSendsPerHour: Int,
    tooSoonMessage: String,
    limitMessage: String
): Int {
    if (lastSentAt == null) return 0
    if (lastSentAt > utcFromNow(-resendWait)) throw TooManyRequestsException(tooSoonMessage)

    val recentCount = if (lastSentAt > utcFromNow(-1.hours)) sentCount else 0
    if (recentCount >= maxSendsPerHour) throw TooManyRequestsException(limitMessage)
    return recentCount
}

private val secureRandom = SecureRandom()

/** 혼동 문자를 뺀 이메일 인증 코드 */
internal fun generateVerificationCode(): String =
    Constants.User.VERIFICATION_CODE_CHARSET.let { charset ->
        (1..Constants.User.VERIFICATION_CODE_LENGTH)
            .map { charset[secureRandom.nextInt(charset.length)] }
            .joinToString("")
    }

/** 숫자만 이어 붙인 난수 문자열 */
internal fun randomDigits(count: Int): String =
    buildString { repeat(count) { append(secureRandom.nextInt(10)) } }
