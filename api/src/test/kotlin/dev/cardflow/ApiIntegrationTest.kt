package dev.cardflow

import com.jayway.jsonpath.JsonPath
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActions
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals

private const val ISSUER = "test-issuer-key"
private const val MERCHANT = "test-merchant-key"

@SpringBootTest(properties = ["cardflow.security.issuer-key=$ISSUER", "cardflow.security.merchant-key=$MERCHANT"])
@AutoConfigureMockMvc
@Import(TestcontainersConfig::class)
class ApiIntegrationTest {
    @Autowired lateinit var mvc: MockMvc

    private fun postJson(url: String, body: String = "{}", key: String? = ISSUER): ResultActions {
        val req = post(url).contentType(MediaType.APPLICATION_JSON).content(body)
        if (key != null) req.header("X-Api-Key", key)
        return mvc.perform(req)
    }

    private fun getAs(url: String, key: String? = ISSUER): ResultActions {
        val req = get(url)
        if (key != null) req.header("X-Api-Key", key)
        return mvc.perform(req)
    }

    private fun newCard(limitCents: Long = 100_00): String {
        val res = postJson("/api/cards", """{"holder":"Ada","creditLimitCents":$limitCents}""")
            .andExpect(status().isCreated).andReturn().response.contentAsString
        return JsonPath.read(res, "$.id")
    }

    private fun authorize(card: String, amount: Long, mcc: String = "5411", key: String = UUID.randomUUID().toString()) =
        postJson(
            "/api/authorizations",
            """{"cardId":"$card","idempotencyKey":"$key","amountCents":$amount,"merchant":"Corner Market","mcc":"$mcc"}""",
            key = MERCHANT,
        )

    private fun available(card: String): Long {
        val res = getAs("/api/cards/$card").andExpect(status().isOk).andReturn().response.contentAsString
        return (JsonPath.read<Number>(res, "$.availableCents")).toLong()
    }

    @Test
    fun `approval places a hold and insufficient credit is declined`() {
        val card = newCard(50_00)
        authorize(card, 30_00).andExpect(status().isCreated).andExpect(jsonPath("$.status").value("APPROVED"))
        assertEquals(20_00, available(card))
        authorize(card, 20_01).andExpect(status().isCreated)
            .andExpect(jsonPath("$.status").value("DECLINED"))
            .andExpect(jsonPath("$.declineReason").value("INSUFFICIENT_CREDIT"))
        assertEquals(20_00, available(card))
    }

    @Test
    fun `replaying an idempotency key returns the original result without a second hold`() {
        val card = newCard()
        val first = authorize(card, 10_00, key = "order-1").andExpect(status().isCreated).andReturn().response.contentAsString
        val id: String = JsonPath.read(first, "$.id")
        authorize(card, 10_00, key = "order-1").andExpect(status().isOk).andExpect(jsonPath("$.id").value(id))
        assertEquals(90_00, available(card))
    }

    @Test
    fun `reusing a key for a different amount is a conflict`() {
        val card = newCard()
        authorize(card, 10_00, key = "order-2").andExpect(status().isCreated)
        authorize(card, 11_00, key = "order-2").andExpect(status().isConflict)
        assertEquals(90_00, available(card))
    }

    @Test
    fun `frozen card and blocked merchant category are declined`() {
        val card = newCard()
        authorize(card, 5_00, mcc = "7995").andExpect(jsonPath("$.declineReason").value("BLOCKED_MERCHANT_CATEGORY"))
        postJson("/api/cards/$card/freeze").andExpect(jsonPath("$.status").value("FROZEN"))
        authorize(card, 5_00).andExpect(jsonPath("$.declineReason").value("CARD_FROZEN"))
        postJson("/api/cards/$card/unfreeze").andExpect(jsonPath("$.status").value("ACTIVE"))
        authorize(card, 5_00).andExpect(jsonPath("$.status").value("APPROVED"))
    }

    @Test
    fun `sixth approval inside the window hits the velocity limit`() {
        val card = newCard()
        repeat(5) { authorize(card, 1_00).andExpect(jsonPath("$.status").value("APPROVED")) }
        authorize(card, 1_00).andExpect(jsonPath("$.declineReason").value("VELOCITY_LIMIT"))
        assertEquals(95_00, available(card))
    }

    @Test
    fun `reversal releases the hold once`() {
        val card = newCard()
        val res = authorize(card, 25_00).andReturn().response.contentAsString
        val id: String = JsonPath.read(res, "$.id")
        postJson("/api/authorizations/$id/reversal").andExpect(status().isOk).andExpect(jsonPath("$.reversedAt").exists())
        postJson("/api/authorizations/$id/reversal").andExpect(status().isOk)
        assertEquals(100_00, available(card))
    }

    @Test
    fun `declined authorizations cannot be reversed`() {
        val card = newCard(1_00)
        val res = authorize(card, 2_00).andReturn().response.contentAsString
        val id: String = JsonPath.read(res, "$.id")
        postJson("/api/authorizations/$id/reversal").andExpect(status().isConflict)
    }

    @Test
    fun `invalid input is rejected and unknown ids are 404`() {
        val card = newCard()
        authorize(card, 0).andExpect(status().isBadRequest)
        authorize(card, 1_00, mcc = "12").andExpect(status().isBadRequest)
        authorize(UUID.randomUUID().toString(), 1_00).andExpect(status().isNotFound)
        getAs("/api/authorizations/${UUID.randomUUID()}").andExpect(status().isNotFound)
    }

    @Test
    fun `history lists newest first`() {
        val card = newCard()
        authorize(card, 1_00, key = "h-1")
        authorize(card, 2_00, key = "h-2")
        getAs("/api/cards/$card/authorizations")
            .andExpect(jsonPath("$.length()").value(2))
            .andExpect(jsonPath("$[0].idempotencyKey").value("h-2"))
    }

    @Test
    fun `readiness and liveness probes are up`() {
        getAs("/actuator/health/readiness", key = null).andExpect(status().isOk)
        getAs("/actuator/health/liveness", key = null).andExpect(status().isOk)
    }

    @Test
    fun `calls without a valid key are rejected`() {
        postJson("/api/cards", """{"holder":"Eve","creditLimitCents":100}""", key = null).andExpect(status().isUnauthorized)
        postJson("/api/cards", """{"holder":"Eve","creditLimitCents":100}""", key = "wrong").andExpect(status().isUnauthorized)
        getAs("/api/cards/${UUID.randomUUID()}", key = null).andExpect(status().isUnauthorized)
        getAs("/actuator/env", key = ISSUER).andExpect(status().isForbidden)
    }

    @Test
    fun `merchants can only submit authorizations and issuers cannot submit them`() {
        val card = newCard()
        postJson("/api/cards", """{"holder":"Eve","creditLimitCents":100}""", key = MERCHANT).andExpect(status().isForbidden)
        getAs("/api/cards/$card", key = MERCHANT).andExpect(status().isForbidden)
        postJson("/api/cards/$card/unfreeze", key = MERCHANT).andExpect(status().isForbidden)
        val res = authorize(card, 5_00).andExpect(status().isCreated).andReturn().response.contentAsString
        val id: String = JsonPath.read(res, "$.id")
        postJson("/api/authorizations/$id/reversal", key = MERCHANT).andExpect(status().isForbidden)
        getAs("/api/authorizations/$id", key = MERCHANT).andExpect(status().isForbidden)
        postJson(
            "/api/authorizations",
            """{"cardId":"$card","idempotencyKey":"x","amountCents":100,"merchant":"M","mcc":"5411"}""",
            key = ISSUER,
        ).andExpect(status().isForbidden)
    }
}
