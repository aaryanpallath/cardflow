package dev.cardflow

import org.springframework.dao.DuplicateKeyException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.Instant
import java.util.UUID

data class AuthorizeCommand(
    val cardId: UUID,
    val idempotencyKey: String,
    val amountCents: Long,
    val merchant: String,
    val mcc: String,
)

/** [replayed] is true when the idempotency key was seen before and the stored result is returned. */
data class AuthorizeResult(val authorization: Authorization, val replayed: Boolean)

@Service
class AuthorizationService(
    private val repo: CardflowRepository,
    private val settings: RuleSettings,
    private val clock: Clock,
) {
    @Transactional
    fun createCard(holder: String, creditLimitCents: Long): Card {
        val card = Card(UUID.randomUUID(), holder, creditLimitCents, creditLimitCents, CardStatus.ACTIVE, now())
        repo.insertCard(card)
        return card
    }

    fun getCard(id: UUID): Card = repo.findCard(id) ?: throw NotFoundException("card $id not found")

    @Transactional
    fun setFrozen(id: UUID, frozen: Boolean): Card {
        if (repo.setStatus(id, if (frozen) CardStatus.FROZEN else CardStatus.ACTIVE) == 0) {
            throw NotFoundException("card $id not found")
        }
        return getCard(id)
    }

    /**
     * Authorizes a purchase. The card row is locked first, so all authorizations for a card are
     * serialized: the credit check, velocity count and idempotency lookup all see committed state,
     * and the available balance can never go negative or be spent twice.
     */
    @Transactional
    fun authorize(cmd: AuthorizeCommand): AuthorizeResult {
        val card = repo.lockCard(cmd.cardId) ?: throw NotFoundException("card ${cmd.cardId} not found")

        repo.findByIdempotencyKey(cmd.idempotencyKey)?.let { existing ->
            if (existing.cardId != cmd.cardId || existing.amountCents != cmd.amountCents) {
                throw ConflictException("idempotency key ${cmd.idempotencyKey} was used for a different request")
            }
            return AuthorizeResult(existing, replayed = true)
        }

        val at = now()
        val recent = repo.countApprovalsSince(card.id, at.minusSeconds(settings.velocityWindowSeconds))
        val reason = AuthorizationRules.decide(card, cmd.amountCents, cmd.mcc, recent, settings)
        val auth = Authorization(
            id = UUID.randomUUID(),
            cardId = card.id,
            idempotencyKey = cmd.idempotencyKey,
            amountCents = cmd.amountCents,
            merchant = cmd.merchant,
            mcc = cmd.mcc,
            status = if (reason == null) AuthStatus.APPROVED else AuthStatus.DECLINED,
            declineReason = reason,
            createdAt = at,
            reversedAt = null,
        )
        try {
            repo.insertAuthorization(auth)
        } catch (e: DuplicateKeyException) {
            // Same key used concurrently for a different card (different row lock); reject, nothing was held.
            throw ConflictException("idempotency key ${cmd.idempotencyKey} was used for a different request")
        }
        if (reason == null) repo.adjustAvailable(card.id, -cmd.amountCents)
        return AuthorizeResult(auth, replayed = false)
    }

    fun getAuthorization(id: UUID): Authorization =
        repo.findAuthorization(id) ?: throw NotFoundException("authorization $id not found")

    /** Releases the hold of an approved authorization. Calling it again is a no-op. */
    @Transactional
    fun reverse(id: UUID): Authorization {
        val auth = repo.findAuthorization(id) ?: throw NotFoundException("authorization $id not found")
        if (auth.status != AuthStatus.APPROVED) throw ConflictException("only approved authorizations can be reversed")
        // Lock order is card then authorization, the same as authorize(), so the two cannot deadlock.
        repo.lockCard(auth.cardId)
        val locked = repo.lockAuthorization(id)!!
        if (locked.reversedAt != null) return locked
        val at = now()
        repo.markReversed(id, at)
        repo.adjustAvailable(locked.cardId, locked.amountCents)
        return locked.copy(reversedAt = at)
    }

    fun history(cardId: UUID, limit: Int): List<Authorization> {
        getCard(cardId)
        return repo.listForCard(cardId, limit.coerceIn(1, 500))
    }

    private fun now(): Instant = clock.instant()
}
