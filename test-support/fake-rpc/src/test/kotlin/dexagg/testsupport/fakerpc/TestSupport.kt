package dexagg.testsupport.fakerpc

import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.math.BigInteger
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.Base64
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

internal val mapper: JsonMapper = JsonMapper.builder().build()

internal object TestAddresses {
    const val SYSTEM_PROGRAM = "11111111111111111111111111111111"
    const val TOKEN_PROGRAM = "TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA"
    const val TOKEN_2022_PROGRAM = "TokenzQdBNbLqP5VEhdkAS6EPFLC1PHnBqCXEpPxuEb"

    /** A base58 address made of 32 bytes, all [fill] except the last one, which is [last]. */
    fun address(
        fill: Int,
        last: Int = fill,
    ): String = encodeBase58(ByteArray(32) { if (it == 31) last.toByte() else fill.toByte() })

    fun bytesOf(address: String): ByteArray = Base58.decodeAddress(address)!!
}

private const val BASE58_ALPHABET = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"

internal fun encodeBase58(bytes: ByteArray): String {
    var number = BigInteger(1, bytes)
    val text = StringBuilder()
    val base = BigInteger.valueOf(58)
    while (number.signum() > 0) {
        val (quotient, remainder) = number.divideAndRemainder(base)
        text.append(BASE58_ALPHABET[remainder.toInt()])
        number = quotient
    }
    bytes.takeWhile { it == 0.toByte() }.forEach { _ -> text.append('1') }
    return text.reverse().toString()
}

internal fun base64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

internal class Reply(
    val status: Int,
    val body: String,
) {
    val json: JsonNode by lazy { mapper.readTree(body) }
}

/** A plain HTTP client for the fake server, as an outside caller uses it. */
internal class TestHttp(
    private val baseUrl: URI,
) {
    private val client: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()

    fun rpc(
        method: String,
        params: Any? = null,
        timeout: Duration = Duration.ofSeconds(10),
    ): Reply {
        val call = mutableMapOf<String, Any?>("jsonrpc" to "2.0", "id" to 1, "method" to method)
        if (params != null) call["params"] = params
        return post("/", mapper.writeValueAsString(call), timeout)
    }

    fun post(
        path: String,
        body: String,
        timeout: Duration = Duration.ofSeconds(10),
    ): Reply = send("POST", path, body, timeout)

    fun send(
        method: String,
        path: String,
        body: String? = null,
        timeout: Duration = Duration.ofSeconds(10),
    ): Reply {
        val publisher = if (body == null) HttpRequest.BodyPublishers.noBody() else HttpRequest.BodyPublishers.ofString(body)
        val request =
            HttpRequest
                .newBuilder(baseUrl.resolve(path))
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .method(method, publisher)
                .build()
        val response = client.send(request, HttpResponse.BodyHandlers.ofString())
        return Reply(response.statusCode(), response.body())
    }
}

/**
 * Checks that [actual] has the same JSON shape as [expected]: the same field names in every object, and the
 * same kind of value (object, list, text, number, true/false, null) in every place. Each element of a list is
 * compared with the first element of the expected list.
 */
internal fun assertSameShape(
    expected: JsonNode,
    actual: JsonNode,
    path: String = "$",
) {
    when {
        expected.isObject -> {
            assertTrue(actual.isObject, "$path must be an object, but is $actual")
            assertEquals(expected.propertyNames().toSortedSet(), actual.propertyNames().toSortedSet(), "Field names of $path")
            expected.propertyNames().forEach { assertSameShape(expected.get(it), actual.get(it), "$path.$it") }
        }

        expected.isArray -> {
            assertTrue(actual.isArray, "$path must be a list, but is $actual")
            if (expected.size() > 0) {
                assertTrue(actual.size() > 0, "$path must not be empty, so that its elements can be checked")
                actual.values().forEachIndexed { index, element -> assertSameShape(expected.get(0), element, "$path[$index]") }
            }
        }

        expected.isIntegralNumber -> {
            assertTrue(actual.isIntegralNumber, "$path must be a whole number, but is $actual")
        }

        expected.isNumber -> {
            assertTrue(actual.isNumber, "$path must be a number, but is $actual")
        }

        expected.isString -> {
            assertTrue(actual.isString, "$path must be a text, but is $actual")
        }

        expected.isBoolean -> {
            assertTrue(actual.isBoolean, "$path must be true or false, but is $actual")
        }

        expected.isNull -> {
            assertTrue(actual.isNull, "$path must be null, but is $actual")
        }

        else -> {
            fail("Unexpected JSON at $path: $expected")
        }
    }
}

internal fun docsExample(method: String): JsonNode {
    val text =
        object {}.javaClass.getResourceAsStream("/solana-docs/$method.json")?.use { it.readAllBytes().decodeToString() }
            ?: fail("Fixture solana-docs/$method.json is missing")
    return mapper.readTree(text).get("response")
}
