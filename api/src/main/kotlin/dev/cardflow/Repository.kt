package dev.cardflow

import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.sql.ResultSet
import java.time.Instant
import java.util.UUID

@Repository
class CardflowRepository(private val jdbc: JdbcClient) {

    fun insertCard(card: Card) {
        jdbc.sql(
            """INSERT INTO cards (id, holder, credit_limit_cents, available_cents, status, created_at)
               VALUES (:id, :holder, :limit, :available, :status, :createdAt)""",
        )
            .param("id", card.id).param("holder", card.holder)
            .param("limit", card.creditLimitCents).param("available", card.availableCents)
            .param("status", card.status.name).param("createdAt", java.sql.Timestamp.from(card.createdAt))
            .update()
    }

    fun findCard(id: UUID): Card? =
        jdbc.sql("SELECT * FROM cards WHERE id = :id").param("id", id).query(::mapCard).optional().orElse(null)

    /** Locks the card row until the surrounding transaction ends. */
    fun lockCard(id: UUID): Card? =
        jdbc.sql("SELECT * FROM cards WHERE id = :id FOR UPDATE").param("id", id).query(::mapCard).optional().orElse(null)

    fun setStatus(id: UUID, status: CardStatus): Int =
        jdbc.sql("UPDATE cards SET status = :status WHERE id = :id").param("status", status.name).param("id", id).update()

    fun adjustAvailable(id: UUID, deltaCents: Long) {
        jdbc.sql("UPDATE cards SET available_cents = available_cents + :delta WHERE id = :id")
            .param("delta", deltaCents).param("id", id).update()
    }

    fun countApprovalsSince(cardId: UUID, since: Instant): Int =
        jdbc.sql(
            """SELECT count(*) FROM authorizations
               WHERE card_id = :cardId AND status = 'APPROVED' AND created_at >= :since""",
        ).param("cardId", cardId).param("since", java.sql.Timestamp.from(since)).query(Int::class.java).single()

    fun insertAuthorization(a: Authorization) {
        jdbc.sql(
            """INSERT INTO authorizations
                 (id, card_id, idempotency_key, amount_cents, merchant, mcc, status, decline_reason, created_at)
               VALUES (:id, :cardId, :key, :amount, :merchant, :mcc, :status, :reason, :createdAt)""",
        )
            .param("id", a.id).param("cardId", a.cardId).param("key", a.idempotencyKey)
            .param("amount", a.amountCents).param("merchant", a.merchant).param("mcc", a.mcc)
            .param("status", a.status.name).param("reason", a.declineReason?.name)
            .param("createdAt", java.sql.Timestamp.from(a.createdAt))
            .update()
    }

    fun findAuthorization(id: UUID): Authorization? =
        jdbc.sql("SELECT * FROM authorizations WHERE id = :id").param("id", id).query(::mapAuth).optional().orElse(null)

    fun lockAuthorization(id: UUID): Authorization? =
        jdbc.sql("SELECT * FROM authorizations WHERE id = :id FOR UPDATE").param("id", id).query(::mapAuth).optional().orElse(null)

    fun findByIdempotencyKey(key: String): Authorization? =
        jdbc.sql("SELECT * FROM authorizations WHERE idempotency_key = :key").param("key", key).query(::mapAuth).optional().orElse(null)

    fun markReversed(id: UUID, at: Instant) {
        jdbc.sql("UPDATE authorizations SET reversed_at = :at WHERE id = :id")
            .param("at", java.sql.Timestamp.from(at)).param("id", id).update()
    }

    fun listForCard(cardId: UUID, limit: Int): List<Authorization> =
        jdbc.sql("SELECT * FROM authorizations WHERE card_id = :cardId ORDER BY created_at DESC LIMIT :limit")
            .param("cardId", cardId).param("limit", limit).query(::mapAuth).list()

    private fun mapCard(rs: ResultSet, @Suppress("UNUSED_PARAMETER") row: Int) = Card(
        id = rs.getObject("id", UUID::class.java),
        holder = rs.getString("holder"),
        creditLimitCents = rs.getLong("credit_limit_cents"),
        availableCents = rs.getLong("available_cents"),
        status = CardStatus.valueOf(rs.getString("status")),
        createdAt = rs.getTimestamp("created_at").toInstant(),
    )

    private fun mapAuth(rs: ResultSet, @Suppress("UNUSED_PARAMETER") row: Int) = Authorization(
        id = rs.getObject("id", UUID::class.java),
        cardId = rs.getObject("card_id", UUID::class.java),
        idempotencyKey = rs.getString("idempotency_key"),
        amountCents = rs.getLong("amount_cents"),
        merchant = rs.getString("merchant"),
        mcc = rs.getString("mcc"),
        status = AuthStatus.valueOf(rs.getString("status")),
        declineReason = rs.getString("decline_reason")?.let(DeclineReason::valueOf),
        createdAt = rs.getTimestamp("created_at").toInstant(),
        reversedAt = rs.getTimestamp("reversed_at")?.toInstant(),
    )
}
