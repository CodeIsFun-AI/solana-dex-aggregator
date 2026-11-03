package dexagg.app.web

import jakarta.servlet.http.HttpServletRequest
import org.slf4j.LoggerFactory
import org.springframework.beans.TypeMismatchException
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.web.ErrorResponse
import org.springframework.web.HttpRequestMethodNotSupportedException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.web.context.request.async.AsyncRequestNotUsableException
import org.springframework.web.servlet.NoHandlerFoundException
import org.springframework.web.servlet.resource.NoResourceFoundException
import java.io.IOException

/**
 * Turns exceptions of a request into the error form of architecture.md 8.1.
 *
 * * Request errors found by Spring, for a path under `/api`, are client errors: `NOT_FOUND`,
 *   `METHOD_NOT_ALLOWED`, or `REQUEST_NOT_VALID`. They are logged at `DEBUG` only.
 * * A client that closed the connection gets no answer; it is logged at `DEBUG`.
 * * Every other exception gives `INTERNAL_ERROR`, logged at `ERROR` with the stack trace in the log only.
 *
 * A path that is not under `/api` belongs to the web UI (9.1): Spring's own errors go on to Spring's
 * normal handling there.
 */
@RestControllerAdvice
class UnexpectedErrorHandler {
    private val log = LoggerFactory.getLogger(UnexpectedErrorHandler::class.java)

    @ExceptionHandler(Exception::class)
    fun handle(
        exception: Exception,
        request: HttpServletRequest,
    ): ResponseEntity<ApiErrorBody>? {
        val path = request.requestURI.orEmpty()
        if (isClientDisconnect(exception)) {
            log.debug("Client closed the connection: {} {}", exception.javaClass.name, path)
            return null
        }
        if (isApiPath(path)) {
            clientError(exception)?.let { answer ->
                log.debug("Request error: {} {}", exception.javaClass.name, path)
                return answer
            }
        }
        if (exception is ErrorResponse) throw exception
        log.error("Unexpected error in request {} {}", request.method, path, exception)
        return ApiErrorCode.INTERNAL_ERROR.toResponse()
    }

    private fun isApiPath(path: String): Boolean = path == "/api" || path.startsWith("/api/")

    private fun clientError(exception: Exception): ResponseEntity<ApiErrorBody>? =
        when {
            exception is NoResourceFoundException || exception is NoHandlerFoundException -> {
                ApiErrorCode.NOT_FOUND.toResponse()
            }

            exception is HttpRequestMethodNotSupportedException -> {
                ResponseEntity
                    .status(ApiErrorCode.METHOD_NOT_ALLOWED.status)
                    .headers(exception.headers)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(ApiErrorBody(ApiError(ApiErrorCode.METHOD_NOT_ALLOWED.name, ApiErrorCode.METHOD_NOT_ALLOWED.message)))
            }

            exception is TypeMismatchException || exception is HttpMessageNotReadableException -> {
                ApiErrorCode.REQUEST_NOT_VALID.toResponse()
            }

            exception is ErrorResponse && exception.statusCode.is4xxClientError -> {
                ResponseEntity
                    .status(exception.statusCode)
                    .headers(exception.headers)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(ApiErrorBody(ApiError(ApiErrorCode.REQUEST_NOT_VALID.name, ApiErrorCode.REQUEST_NOT_VALID.message)))
            }

            else -> {
                null
            }
        }

    private fun isClientDisconnect(exception: Throwable): Boolean {
        var current: Throwable? = exception
        var depth = 0
        while (current != null && depth < 10) {
            if (current is AsyncRequestNotUsableException || current.javaClass.simpleName == "ClientAbortException") return true
            if (current is IOException) {
                val text = current.message.orEmpty()
                if ("Broken pipe" in text || "Connection reset by peer" in text) return true
            }
            current = current.cause
            depth++
        }
        return false
    }
}
