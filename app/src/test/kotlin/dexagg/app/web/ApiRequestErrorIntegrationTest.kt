package dexagg.app.web

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.test.json.JsonCompareMode
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.header
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.context.WebApplicationContext
import org.springframework.web.context.request.async.AsyncRequestNotUsableException
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Spring's own request errors under `/api` use the error form of architecture.md 8.1
 * (SOLANADEXA-13 AC 6, shared format). They are client errors: logged at DEBUG, never at ERROR.
 */
@SpringBootTest(
    properties = [
        "dexagg.rpc.providers[0].name=test-provider",
        "dexagg.rpc.providers[0].kind=FREE",
        "dexagg.rpc.providers[0].url=http://localhost:1",
    ],
)
@Testcontainers
@Import(ApiRequestErrorIntegrationTest.TestOnlyController::class)
class ApiRequestErrorIntegrationTest {
    companion object {
        @Container
        @ServiceConnection
        @JvmStatic
        val postgres = PostgreSQLContainer("postgres:18")

        const val SECRET_DETAIL = "detail-only-for-the-log-4712"
    }

    data class Payload(
        val name: String,
    )

    @RestController
    class TestOnlyController {
        @GetMapping("/api/test-only/get-only")
        fun getOnly(): String = "ok"

        @GetMapping("/api/test-only/number")
        fun number(
            @RequestParam value: Int,
        ): String = "ok $value"

        @PostMapping("/api/test-only/body")
        fun body(
            @RequestBody payload: Payload,
        ): String = payload.name

        @GetMapping("/api/test-only/disconnect")
        fun disconnect(): String = throw AsyncRequestNotUsableException(SECRET_DETAIL)

        @GetMapping("/api/test-only/broken-pipe")
        fun brokenPipe(): String = throw IOException("Broken pipe")

        @GetMapping("/api/test-only/provider-reset")
        fun providerReset(): String = throw IllegalStateException("provider call failed", IOException("Connection reset by peer"))

        @GetMapping("/api/test-only/throw")
        fun fail(): String = throw IllegalStateException(SECRET_DETAIL)
    }

    @Autowired
    lateinit var context: WebApplicationContext

    lateinit var mockMvc: MockMvc
    private val logger = LoggerFactory.getLogger(UnexpectedErrorHandler::class.java) as Logger
    private val appender = ListAppender<ILoggingEvent>()
    private var oldLevel: Level? = null

    @BeforeEach
    fun setUp() {
        mockMvc = MockMvcBuilders.webAppContextSetup(context).build()
        oldLevel = logger.level
        logger.level = Level.DEBUG
        appender.start()
        logger.addAppender(appender)
    }

    @AfterEach
    fun tearDown() {
        logger.detachAppender(appender)
        appender.stop()
        logger.level = oldLevel
    }

    private fun errorBody(
        code: String,
        message: String,
    ) = """{"error":{"code":"$code","message":"$message"}}"""

    private fun assertNoErrorLine() = assertFalse(appender.list.any { it.level == Level.ERROR }, "no ERROR line expected")

    private fun assertDebugOnly() {
        assertNoErrorLine()
        assertTrue(appender.list.any { it.level == Level.DEBUG }, "a DEBUG line is expected")
    }

    @Test
    fun `unknown path under api gives 404 NOT_FOUND`() {
        mockMvc
            .perform(get("/api/v1/does-not-exist"))
            .andExpect(status().isNotFound)
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
            .andExpect(content().json(errorBody("NOT_FOUND", "Not found."), JsonCompareMode.STRICT))
        assertDebugOnly()
        assertFalse(appender.list.any { "Unexpected error" in it.formattedMessage })
    }

    @Test
    fun `wrong method gives 405 METHOD_NOT_ALLOWED and keeps the Allow header`() {
        mockMvc
            .perform(post("/api/test-only/get-only"))
            .andExpect(status().isMethodNotAllowed)
            .andExpect(header().exists("Allow"))
            .andExpect(content().json(errorBody("METHOD_NOT_ALLOWED", "Method not allowed."), JsonCompareMode.STRICT))
        assertDebugOnly()
    }

    @Test
    fun `wrong parameter type gives 400 REQUEST_NOT_VALID`() {
        mockMvc
            .perform(get("/api/test-only/number").param("value", "abc"))
            .andExpect(status().isBadRequest)
            .andExpect(content().json(errorBody("REQUEST_NOT_VALID", "Request not valid."), JsonCompareMode.STRICT))
        assertDebugOnly()
        assertFalse(appender.list.any { "abc" in it.formattedMessage }, "no query text in the log")
    }

    @Test
    fun `missing required parameter gives 400 REQUEST_NOT_VALID`() {
        mockMvc
            .perform(get("/api/test-only/number"))
            .andExpect(status().isBadRequest)
            .andExpect(content().json(errorBody("REQUEST_NOT_VALID", "Request not valid."), JsonCompareMode.STRICT))
        assertNoErrorLine()
    }

    @Test
    fun `body that is not JSON gives 400 REQUEST_NOT_VALID`() {
        mockMvc
            .perform(post("/api/test-only/body").contentType(MediaType.APPLICATION_JSON).content("this is not json"))
            .andExpect(status().isBadRequest)
            .andExpect(content().json(errorBody("REQUEST_NOT_VALID", "Request not valid."), JsonCompareMode.STRICT))
        assertNoErrorLine()
    }

    @Test
    fun `other Spring 4xx answer keeps its status with REQUEST_NOT_VALID`() {
        mockMvc
            .perform(post("/api/test-only/body").contentType(MediaType.TEXT_PLAIN).content("x"))
            .andExpect(status().isUnsupportedMediaType)
            .andExpect(content().json(errorBody("REQUEST_NOT_VALID", "Request not valid."), JsonCompareMode.STRICT))
        assertNoErrorLine()
    }

    @Test
    fun `a plain exception still gives 500 INTERNAL_ERROR and an ERROR line`() {
        val body =
            mockMvc
                .perform(get("/api/test-only/throw"))
                .andExpect(status().isInternalServerError)
                .andExpect(content().json(errorBody("INTERNAL_ERROR", "Internal error."), JsonCompareMode.STRICT))
                .andReturn()
                .response.contentAsString
        assertFalse(SECRET_DETAIL in body)
        assertFalse("IllegalStateException" in body)
        assertEquals(1, appender.list.count { it.level == Level.ERROR })
    }

    @Test
    fun `a client disconnect gives no ERROR line and no answer body`() {
        for (path in listOf("/api/test-only/disconnect", "/api/test-only/broken-pipe")) {
            val response = mockMvc.perform(get(path)).andReturn().response
            assertEquals("", response.contentAsString, path)
        }
        assertDebugOnly()
    }

    @Test
    fun `a provider failure with a reset in its causes still gives 500 INTERNAL_ERROR and an ERROR line`() {
        val response = mockMvc.perform(get("/api/test-only/provider-reset")).andReturn().response
        assertEquals(500, response.status)
        assertEquals("""{"error":{"code":"INTERNAL_ERROR","message":"Internal error."}}""", response.contentAsString)
        assertEquals(1, appender.list.count { it.level == Level.ERROR })
    }
}
