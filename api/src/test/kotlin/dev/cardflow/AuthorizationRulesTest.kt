package dev.cardflow

import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class AuthorizationRulesTest {
    private val settings = RuleSettings(blockedMccs = setOf("7995"), velocityMaxApprovals = 5, velocityWindowSeconds = 60)
    private val card = Card(UUID.randomUUID(), "Test", 100_00, 40_00, CardStatus.ACTIVE, Instant.EPOCH)

    private fun decide(c: Card = card, amount: Long = 10_00, mcc: String = "5411", recent: Int = 0) =
        AuthorizationRules.decide(c, amount, mcc, recent, settings)

    @Test fun `approves within available credit`() = assertNull(decide())

    @Test fun `approves exactly the available balance`() = assertNull(decide(amount = 40_00))

    @Test fun `declines one cent over the available balance`() =
        assertEquals(DeclineReason.INSUFFICIENT_CREDIT, decide(amount = 40_01))

    @Test fun `declines frozen card`() =
        assertEquals(DeclineReason.CARD_FROZEN, decide(c = card.copy(status = CardStatus.FROZEN)))

    @Test fun `declines blocked merchant category`() =
        assertEquals(DeclineReason.BLOCKED_MERCHANT_CATEGORY, decide(mcc = "7995"))

    @Test fun `declines at the velocity limit but not below it`() {
        assertNull(decide(recent = 4))
        assertEquals(DeclineReason.VELOCITY_LIMIT, decide(recent = 5))
    }

    @Test fun `frozen takes precedence over every other reason`() =
        assertEquals(
            DeclineReason.CARD_FROZEN,
            decide(c = card.copy(status = CardStatus.FROZEN), amount = 999_00, mcc = "7995", recent = 9),
        )
}
