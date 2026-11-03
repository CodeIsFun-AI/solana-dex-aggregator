package dexagg.app.web

import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.test.json.JsonCompareMode
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.context.WebApplicationContext
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The shared error format of architecture.md 8.1, the handling of unexpected exceptions,
 * and the API JSON rules, shown with a test-only controller in the real Spring context.
 */
@SpringBootTest(
    properties = [
        "dexagg.rpc.providers[0].name=test-provider",
        "dexagg.rpc.providers[0].kind=FREE",
        "dexagg.rpc.providers[0].url=http://localhost:1",
    ],
)
@Testcontainers
@Import(ApiErrorFormatIntegrationTest.TestOnlyController::class)
@ExtendWith(OutputCaptureExtension::class)
class ApiErrorFormatIntegrationTest {
    companion object {
        @Container
        @ServiceConnection
        @JvmStatic
        val postgres = PostgreSQLContainer("postgres:18")

        const val SECRET_DETAIL = "detail-only-for-the-log-4711"
    }

    /** A failure that no controller expects; its message must never reach the client. */
    class TestOnlyFailure : RuntimeException(SECRET_DETAIL)

    /** The JSON rules: a duration, a `null` field, and two points in time. */
    data class JsonSample(
        val dataAgeMs: Long,
        val missingValue: String?,
        val seenAt: Instant,
        val seenAtWithOffset: OffsetDateTime,
    )

    @RestController
    class TestOnlyController {
        @GetMapping("/test-only/errors/{code}")
        fun error(
            @PathVariable code: String,
        ): ResponseEntity<ApiErrorBody> = ApiErrorCode.valueOf(code).toResponse()

        @GetMapping("/test-only/throw")
        fun fail(): String = throw TestOnlyFailure()

        @GetMapping("/test-only/json")
        fun json(): JsonSample =
            JsonSample(
                dataAgeMs = 1500,
                missingValue = null,
                seenAt = Instant.parse("2026-11-01T10:15:30.123Z"),
                seenAtWithOffset = OffsetDateTime.of(2026, 11, 1, 12, 15, 30, 0, ZoneOffset.ofHours(2)),
            )
    }

    @Autowired
    lateinit var context: WebApplicationContext

    lateinit var mockMvc: MockMvc

    @BeforeEach
    fun setUp() {
        mockMvc = MockMvcBuilders.webAppContextSetup(context).build()
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            "AMOUNT_NOT_VALID     | 400 | Amount not valid.",
            "SAME_TOKEN           | 400 | Input and output token are the same.",
            "TOKEN_NOT_FOUND      | 404 | Token not found.",
            "NO_ROUTE_FOUND       | 422 | No route found between these tokens.",
            "NOT_ENOUGH_LIQUIDITY | 422 | Not enough liquidity for this amount. A smaller amount may work.",
            "DATA_TOO_OLD         | 503 | Pool data is too old. Try again in a few seconds.",
            "INTERNAL_ERROR       | 500 | Internal error.",
            "NOT_FOUND            | 404 | Not found.",
            "METHOD_NOT_ALLOWED   | 405 | Method not allowed.",
            "REQUEST_NOT_VALID    | 400 | Request not valid.",
        ],
    )
    fun `each error code gives its status and the shared body`(
        code: String,
        httpStatus: Int,
        message: String,
    ) {
        mockMvc
            .perform(get("/test-only/errors/$code"))
            .andExpect(status().`is`(httpStatus))
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
            .andExpect(content().json("""{"error":{"code":"$code","message":"$message"}}""", JsonCompareMode.STRICT))
    }

    @Test
    fun `the error code type has exactly the ten codes of architecture 8_1`() {
        assertEquals(
            listOf(
                "AMOUNT_NOT_VALID",
                "SAME_TOKEN",
                "TOKEN_NOT_FOUND",
                "NO_ROUTE_FOUND",
                "NOT_ENOUGH_LIQUIDITY",
                "DATA_TOO_OLD",
                "INTERNAL_ERROR",
                "NOT_FOUND",
                "METHOD_NOT_ALLOWED",
                "REQUEST_NOT_VALID",
            ),
            ApiErrorCode.entries.map { it.name },
        )
    }

    @Test
    fun `an unexpected exception gives 500 INTERNAL_ERROR with no stack trace or exception text`(output: CapturedOutput) {
        val body =
            mockMvc
                .perform(get("/test-only/throw"))
                .andExpect(status().isInternalServerError)
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(content().json("""{"error":{"code":"INTERNAL_ERROR","message":"Internal error."}}""", JsonCompareMode.STRICT))
                .andReturn()
                .response.contentAsString

        assertFalse(SECRET_DETAIL in body, "the exception text must not be in the body")
        assertFalse("TestOnlyFailure" in body, "the exception type must not be in the body")
        assertFalse("at dexagg." in body, "no stack trace in the body")

        val logLine = output.out.lines().single { "Unexpected error in request GET /test-only/throw" in it }
        assertTrue(" ERROR " in logLine, "logged at ERROR: $logLine")
        assertTrue(SECRET_DETAIL in output.out, "the exception text is in the log")
        assertTrue("at dexagg.app.web.ApiErrorFormatIntegrationTest\$TestOnlyController.fail" in output.out, "stack trace in the log")
    }

    @Test
    fun `a request to an unknown path is not an unexpected error`(output: CapturedOutput) {
        // Under /api: other unknown paths belong to the web UI and give index.html (architecture.md 9.1).
        mockMvc.perform(get("/api/test-only/no-such-path")).andExpect(status().isNotFound)
        assertFalse("Unexpected error in request" in output.out)
    }

    @Test
    fun `API JSON uses camelCase, keeps null fields, and writes times as ISO-8601 UTC`() {
        mockMvc
            .perform(get("/test-only/json"))
            .andExpect(status().isOk)
            .andExpect(
                content().json(
                    """
                    {
                      "dataAgeMs": 1500,
                      "missingValue": null,
                      "seenAt": "2026-11-01T10:15:30.123Z",
                      "seenAtWithOffset": "2026-11-01T10:15:30Z"
                    }
                    """,
                    JsonCompareMode.STRICT,
                ),
            ).andExpect(jsonPath("$.missingValue").value(null as Any?))
            .andExpect(jsonPath("$.seenAtWithOffset").value("2026-11-01T10:15:30Z"))
    }
}
