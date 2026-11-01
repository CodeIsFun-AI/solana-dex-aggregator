package dexagg.app.web

/** The body of every error answer: `{"error": {"code": ..., "message": ...}}` (architecture.md 8.1). */
data class ApiErrorBody(
    val error: ApiError,
)

/** The code and the message of an error answer. */
data class ApiError(
    val code: String,
    val message: String,
)
