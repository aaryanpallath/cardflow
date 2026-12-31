package dev.cardflow

import jakarta.validation.Valid
import jakarta.validation.constraints.Max
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Positive
import jakarta.validation.constraints.Size
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.HttpStatus
import org.springframework.http.ProblemDetail
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.MethodArgumentNotValidException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.bind.annotation.RestControllerAdvice
import java.util.UUID

data class CreateCardRequest(
    @field:NotBlank @field:Size(max = 100) val holder: String,
    @field:Positive @field:Max(100_000_000) val creditLimitCents: Long,
)

data class AuthorizeRequest(
    val cardId: UUID,
    @field:NotBlank @field:Size(max = 100) val idempotencyKey: String,
    @field:Positive @field:Max(100_000_000) val amountCents: Long,
    @field:NotBlank @field:Size(max = 100) val merchant: String,
    @field:Pattern(regexp = "\\d{4}", message = "must be a 4-digit merchant category code") val mcc: String,
)

@RestController
@RequestMapping("/api")
class CardflowController(
    private val service: AuthorizationService,
    @Value("\${cardflow.version:dev}") private val version: String,
) {
    @GetMapping("/version")
    fun version() = mapOf("version" to version)

    @PostMapping("/cards")
    fun createCard(@Valid @RequestBody req: CreateCardRequest): ResponseEntity<Card> =
        ResponseEntity.status(HttpStatus.CREATED).body(service.createCard(req.holder, req.creditLimitCents))

    @GetMapping("/cards/{id}")
    fun getCard(@PathVariable id: UUID) = service.getCard(id)

    @PostMapping("/cards/{id}/freeze")
    fun freeze(@PathVariable id: UUID) = service.setFrozen(id, true)

    @PostMapping("/cards/{id}/unfreeze")
    fun unfreeze(@PathVariable id: UUID) = service.setFrozen(id, false)

    @GetMapping("/cards/{id}/authorizations")
    fun history(@PathVariable id: UUID, @RequestParam(defaultValue = "50") limit: Int) = service.history(id, limit)

    @PostMapping("/authorizations")
    fun authorize(@Valid @RequestBody req: AuthorizeRequest): ResponseEntity<Authorization> {
        val result = service.authorize(AuthorizeCommand(req.cardId, req.idempotencyKey, req.amountCents, req.merchant, req.mcc))
        val status = if (result.replayed) HttpStatus.OK else HttpStatus.CREATED
        return ResponseEntity.status(status).body(result.authorization)
    }

    @GetMapping("/authorizations/{id}")
    fun getAuthorization(@PathVariable id: UUID) = service.getAuthorization(id)

    @PostMapping("/authorizations/{id}/reversal")
    fun reverse(@PathVariable id: UUID) = service.reverse(id)
}

@RestControllerAdvice
class ErrorHandler {
    @ExceptionHandler(NotFoundException::class)
    fun notFound(e: NotFoundException) = problem(HttpStatus.NOT_FOUND, e.message)

    @ExceptionHandler(ConflictException::class)
    fun conflict(e: ConflictException) = problem(HttpStatus.CONFLICT, e.message)

    @ExceptionHandler(MethodArgumentNotValidException::class)
    fun invalid(e: MethodArgumentNotValidException) =
        problem(HttpStatus.BAD_REQUEST, e.bindingResult.fieldErrors.joinToString("; ") { "${it.field} ${it.defaultMessage}" })

    private fun problem(status: HttpStatus, detail: String?): ResponseEntity<ProblemDetail> =
        ResponseEntity.status(status).body(ProblemDetail.forStatusAndDetail(status, detail ?: status.reasonPhrase))
}
