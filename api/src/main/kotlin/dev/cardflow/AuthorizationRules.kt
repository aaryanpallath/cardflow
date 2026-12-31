package dev.cardflow

import org.springframework.boot.context.properties.ConfigurationProperties

/** Tunable rule settings, bound from `cardflow.rules.*`. */
@ConfigurationProperties("cardflow.rules")
data class RuleSettings(
    /** Merchant category codes that are always declined (7995 = betting/casino gambling). */
    val blockedMccs: Set<String> = setOf("7995"),
    /** Maximum approved authorizations per card inside the velocity window. */
    val velocityMaxApprovals: Int = 5,
    val velocityWindowSeconds: Long = 60,
)

/**
 * Pure decision logic. The caller holds a row lock on the card, so [card] and
 * [recentApprovals] cannot change underneath the decision.
 */
object AuthorizationRules {
    fun decide(card: Card, amountCents: Long, mcc: String, recentApprovals: Int, settings: RuleSettings): DeclineReason? =
        when {
            card.status == CardStatus.FROZEN -> DeclineReason.CARD_FROZEN
            mcc in settings.blockedMccs -> DeclineReason.BLOCKED_MERCHANT_CATEGORY
            recentApprovals >= settings.velocityMaxApprovals -> DeclineReason.VELOCITY_LIMIT
            amountCents > card.availableCents -> DeclineReason.INSUFFICIENT_CREDIT
            else -> null
        }
}
