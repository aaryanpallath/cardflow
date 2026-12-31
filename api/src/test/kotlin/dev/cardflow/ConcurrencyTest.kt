package dev.cardflow

import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals

/** Velocity limit lifted so only the credit limit constrains approvals. */
@SpringBootTest(properties = ["cardflow.rules.velocity-max-approvals=1000000"])
@Import(TestcontainersConfig::class)
class ConcurrencyTest {
    @Autowired lateinit var service: AuthorizationService
    @Autowired lateinit var jdbc: JdbcClient

    private fun <T> race(n: Int, task: (Int) -> T): List<Result<T>> {
        val pool = Executors.newFixedThreadPool(32)
        val start = CountDownLatch(1)
        try {
            val futures = (0 until n).map { i -> pool.submit(Callable { start.await(); runCatching { task(i) } }) }
            start.countDown()
            return futures.map { it.get() }
        } finally {
            pool.shutdown()
        }
    }

    @Test
    fun `300 concurrent purchases never overspend the credit limit`() {
        val card = service.createCard("Race", 1_000_00) // $1,000
        val results = race(300) { i ->
            service.authorize(AuthorizeCommand(card.id, "race-${card.id}-$i", 10_00, "Store", "5411")) // $10 each
        }
        val auths = results.map { it.getOrThrow().authorization }
        assertEquals(100, auths.count { it.status == AuthStatus.APPROVED })
        assertEquals(200, auths.count { it.declineReason == DeclineReason.INSUFFICIENT_CREDIT })
        assertEquals(0L, service.getCard(card.id).availableCents)
    }

    @Test
    fun `50 concurrent retries of one idempotency key create one authorization and one hold`() {
        val card = service.createCard("Retry", 100_00)
        val key = "retry-${UUID.randomUUID()}"
        val results = race(50) { service.authorize(AuthorizeCommand(card.id, key, 7_00, "Store", "5411")) }
        val ids = results.map { it.getOrThrow().authorization.id }.toSet()
        assertEquals(1, ids.size)
        assertEquals(49, results.count { it.getOrThrow().replayed })
        assertEquals(93_00, service.getCard(card.id).availableCents)
        val rows = jdbc.sql("SELECT count(*) FROM authorizations WHERE idempotency_key = :k").param("k", key)
            .query(Int::class.java).single()
        assertEquals(1, rows)
    }

    @Test
    fun `concurrent reversals of one authorization release the hold exactly once`() {
        val card = service.createCard("Reverse", 100_00)
        val auth = service.authorize(AuthorizeCommand(card.id, "rev-${card.id}", 40_00, "Store", "5411")).authorization
        race(40) { service.reverse(auth.id) }.forEach { it.getOrThrow() }
        assertEquals(100_00, service.getCard(card.id).availableCents)
    }
}
