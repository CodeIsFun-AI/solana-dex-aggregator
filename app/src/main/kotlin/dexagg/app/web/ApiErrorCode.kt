package dexagg.app.web

import org.springframework.http.HttpStatus
import org.springframework.http.HttpStatusCode
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity

/** The error codes of the API, each with its HTTP status and its exact message (architecture.md 8.1). */
enum class ApiErrorCode(
    val status: HttpStatus,
    val message: String,
) {
    AMOUNT_NOT_VALID(HttpStatus.BAD_REQUEST, "Amount not valid."),
    SAME_TOKEN(HttpStatus.BAD_REQUEST, "Input and output token are the same."),
    TOKEN_NOT_FOUND(HttpStatus.NOT_FOUND, "Token not found."),
    NO_ROUTE_FOUND(HttpStatus.UNPROCESSABLE_CONTENT, "No route found between these tokens."),
    NOT_ENOUGH_LIQUIDITY(
        HttpStatus.UNPROCESSABLE_CONTENT,
        "Not enough liquidity for this amount. A smaller amount may work.",
    ),
    DATA_TOO_OLD(HttpStatus.SERVICE_UNAVAILABLE, "Pool data is too old. Try again in a few seconds."),
    INTERNAL_ERROR(HttpStatus.INTERNAL_SERVER_ERROR, "Internal error."),
    NOT_FOUND(HttpStatus.NOT_FOUND, "Not found."),
    METHOD_NOT_ALLOWED(HttpStatus.METHOD_NOT_ALLOWED, "Method not allowed."),
    REQUEST_NOT_VALID(HttpStatus.BAD_REQUEST, "Request not valid."),
    ;

    /** The answer a controller gives for this code: its status and the body of architecture.md 8.1. */
    fun toResponse(): ResponseEntity<ApiErrorBody> = toResponse(status)

    /** Same body, with another HTTP status (for the "other Spring 4xx" case of 8.1). */
    fun toResponse(status: HttpStatusCode): ResponseEntity<ApiErrorBody> =
        ResponseEntity
            .status(status)
            .contentType(MediaType.APPLICATION_JSON)
            .body(ApiErrorBody(ApiError(name, message)))
}
