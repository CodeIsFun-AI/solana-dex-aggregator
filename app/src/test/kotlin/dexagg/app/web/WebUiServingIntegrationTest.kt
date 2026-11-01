package dexagg.app.web

import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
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
import kotlin.test.assertTrue

/**
 * The backend serves the web UI files, and gives `index.html` for page addresses
 * (architecture.md 9.1). It runs a real server, so the answers are the ones a browser gets.
 * The test `static/index.html` holds the marker `test-index-page`.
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
class WebUiServingIntegrationTest {
    companion object {
        @Container
        @ServiceConnection
        @JvmStatic
        val postgres = PostgreSQLContainer("postgres:18")

        const val INDEX_MARKER = "test-index-page"
        val client: HttpClient = HttpClient.newHttpClient()
    }

    @LocalServerPort
    var port: Int = 0

    private fun get(path: String): HttpResponse<String> =
        client.send(
            HttpRequest.newBuilder(URI.create("http://localhost:$port$path")).GET().build(),
            HttpResponse.BodyHandlers.ofString(),
        )

    @ParameterizedTest
    @ValueSource(strings = ["/", "/stats", "/compare", "/some/unknown/page", "/index.html", "/apiary", "/missing.js"])
    fun `a GET path that is not under api and is not a file gives index html`(path: String) {
        val response = get(path)

        assertEquals(200, response.statusCode())
        assertTrue(
            response
                .headers()
                .firstValue("Content-Type")
                .orElse("")
                .startsWith("text/html"),
        )
        assertTrue(response.body().contains(INDEX_MARKER))
    }

    @Test
    fun `a file is served as it is`() {
        val response = get("/test-file.txt")

        assertEquals(200, response.statusCode())
        assertEquals("test-static-file\n", response.body())
    }

    @ParameterizedTest
    @ValueSource(strings = ["/api", "/api/unknown", "/api/v1/unknown/path", "/api/index.html"])
    fun `a path under api that does not exist gives 404, not index html`(path: String) {
        val response = get(path)

        assertEquals(404, response.statusCode())
        assertFalse(response.body().contains(INDEX_MARKER))
    }
}
