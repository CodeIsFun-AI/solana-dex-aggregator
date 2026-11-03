package dexagg.app.web

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * SOLANADEXA-39 (QA Q-039-19): parameters the server cannot read give 400 `REQUEST_NOT_VALID` (8.1),
 * logged at DEBUG only. MockMvc does not decode parameters like Tomcat, so this test uses the real server.
 */
@SpringBootTest(
    webEnvironment = WebEnvironment.RANDOM_PORT,
    properties = [
        "dexagg.rpc.providers[0].name=test-provider",
        "dexagg.rpc.providers[0].kind=FREE",
        "dexagg.rpc.providers[0].url=http://localhost:1",
    ],
)
@Testcontainers
class TokenSearchUnreadableQueryIntegrationTest {
    companion object {
        @Container
        @ServiceConnection
        @JvmStatic
        val postgres = PostgreSQLContainer("postgres:18")

        const val BODY = """{"error":{"code":"REQUEST_NOT_VALID","message":"Request not valid."}}"""
    }

    @LocalServerPort
    var port: Int = 0

    private val logger = LoggerFactory.getLogger(UnexpectedErrorHandler::class.java) as Logger
    private val appender = ListAppender<ILoggingEvent>()
    private var oldLevel: Level? = null

    @BeforeEach
    fun attach() {
        oldLevel = logger.level
        logger.level = Level.DEBUG
        appender.start()
        logger.addAppender(appender)
    }

    @AfterEach
    fun detach() {
        logger.detachAppender(appender)
        appender.stop()
        logger.level = oldLevel
    }

    private fun send(rawQuery: String): HttpResponse<String> =
        HttpClient
            .newHttpClient()
            .send(
                HttpRequest.newBuilder(URI.create("http://localhost:$port/api/v1/tokens?query=$rawQuery")).GET().build(),
                HttpResponse.BodyHandlers.ofString(),
            )

    @Test
    fun `8_1 query that is not UTF-8 gives 400 REQUEST_NOT_VALID and no ERROR line`() {
        for (raw in listOf("%FF%FE", "%C3", "%E2%82")) {
            val response = send(raw)
            assertEquals(400, response.statusCode(), raw)
            assertEquals(BODY, response.body(), raw)
        }
        assertFalse(appender.list.any { it.level.isGreaterOrEqual(Level.WARN) }, "no WARN or ERROR line")
    }
}
