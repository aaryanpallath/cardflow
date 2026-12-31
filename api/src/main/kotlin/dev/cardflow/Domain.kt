package dev.cardflow

import java.time.Instant
import java.util.UUID

enum class CardStatus { ACTIVE, FROZEN }

enum class AuthStatus { APPROVED, DECLINED }

enum class DeclineReason { CARD_FROZEN, BLOCKED_MERCHANT_CATEGORY, VELOCITY_LIMIT, INSUFFICIENT_CREDIT }

data class Card(
    val id: UUID,
    val holder: String,
    val creditLimitCents: Long,
    val availableCents: Long,
    val status: CardStatus,
    val createdAt: Instant,
)

data class Authorization(
    val id: UUID,
    val cardId: UUID,
    val idempotencyKey: String,
    val amountCents: Long,
    val merchant: String,
    val mcc: String,
    val status: AuthStatus,
    val declineReason: DeclineReason?,
    val createdAt: Instant,
    val reversedAt: Instant?,
)

class NotFoundException(message: String) : RuntimeException(message)

class ConflictException(message: String) : RuntimeException(message)
