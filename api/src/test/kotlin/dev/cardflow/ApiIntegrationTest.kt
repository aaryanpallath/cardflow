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

@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfig::class)
class ApiIntegrationTest {
    @Autowired lateinit var mvc: MockMvc

    private fun postJson(url: String, body: String = "{}"): ResultActions =
        mvc.perform(post(url).contentType(MediaType.APPLICATION_JSON).content(body))

    private fun newCard(limitCents: Long = 100_00): String {
        val res = postJson("/api/cards", """{"holder":"Ada","creditLimitCents":$limitCents}""")
            .andExpect(status().isCreated).andReturn().response.contentAsString
        return JsonPath.read(res, "$.id")
    }

    private fun authorize(card: String, amount: Long, mcc: String = "5411", key: String = UUID.randomUUID().toString()) =
        postJson(
            "/api/authorizations",
            """{"cardId":"$card","idempotencyKey":"$key","amountCents":$amount,"merchant":"Corner Market","mcc":"$mcc"}""",
        )

    private fun available(card: String): Long {
        val res = mvc.perform(get("/api/cards/$card")).andExpect(status().isOk).andReturn().response.contentAsString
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
        mvc.perform(get("/api/authorizations/${UUID.randomUUID()}")).andExpect(status().isNotFound)
    }

    @Test
    fun `history lists newest first`() {
        val card = newCard()
        authorize(card, 1_00, key = "h-1")
        authorize(card, 2_00, key = "h-2")
        mvc.perform(get("/api/cards/$card/authorizations"))
            .andExpect(jsonPath("$.length()").value(2))
            .andExpect(jsonPath("$[0].idempotencyKey").value("h-2"))
    }

    @Test
    fun `readiness and liveness probes are up`() {
        mvc.perform(get("/actuator/health/readiness")).andExpect(status().isOk)
        mvc.perform(get("/actuator/health/liveness")).andExpect(status().isOk)
    }
}
