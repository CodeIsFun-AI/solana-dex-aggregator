package dexagg.app.web

import jakarta.servlet.http.HttpServletRequest
import org.slf4j.LoggerFactory
import org.springframework.http.ResponseEntity
import org.springframework.web.ErrorResponse
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice

/**
 * Turns every unexpected exception in a request into `INTERNAL_ERROR` (architecture.md 8.1).
 * The stack trace goes only to the log, at `ERROR`; the client gets the fixed message.
 *
 * Exceptions of Spring MVC that already carry an HTTP status for a bad request (for example an
 * unknown path or a wrong method) are not unexpected. They go on to Spring's normal handling.
 */
@RestControllerAdvice
class UnexpectedErrorHandler {
    private val log = LoggerFactory.getLogger(UnexpectedErrorHandler::class.java)

    @ExceptionHandler(Exception::class)
    fun handle(
        exception: Exception,
        request: HttpServletRequest,
    ): ResponseEntity<ApiErrorBody> {
        if (exception is ErrorResponse) throw exception
        log.error("Unexpected error in request {} {}", request.method, request.requestURI, exception)
        return ApiErrorCode.INTERNAL_ERROR.toResponse()
    }
}
