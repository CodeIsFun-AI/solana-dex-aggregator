package dexagg.jupiter

import org.slf4j.LoggerFactory
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.concurrent.TimeUnit

/**
 * Client for Jupiter's quote API: one `GET {baseUrl}/swap/v2/build` per call (architecture.md 8.5.1, ADR-013).
 *
 * [apiKey] may be empty; then no `x-api-key` header is sent. [timeLimit] covers the whole call,
 * from sending to the end of the body. No retry, no rate limiter, no cache. No response time is measured (CN-12).
 */
class JupiterClient(
    private val baseUrl: String,
    private val apiKey: String,
    private val taker: String,
    private val timeLimit: Duration,
    private val httpClient: HttpClient,
) {
    private val logger = LoggerFactory.getLogger(JupiterClient::class.java)

    /** Asks Jupiter for a quote. Gives a good [Quote], or [NotAvailable] for anything else, also for every exception. */
    fun quote(
        inputMint: String,
        outputMint: String,
        amount: BigInteger,
    ): JupiterResult =
        try {
            val body = fetch(inputMint, outputMint, amount)
            if (body == null) NotAvailable else parse(body, inputMint, outputMint, amount)
        } catch (exception: InterruptedException) {
            Thread.currentThread().interrupt()
            notAvailable("exception ${exception.javaClass.simpleName}")
        } catch (exception: Exception) {
            notAvailable("exception ${exception.javaClass.simpleName}")
        }

    private fun fetch(
        inputMint: String,
        outputMint: String,
        amount: BigInteger,
    ): String? {
        val query =
            listOf(
                "inputMint" to inputMint,
                "outputMint" to outputMint,
                "amount" to amount.toString(),
                "taker" to taker,
                "mode" to "fast",
                "dexes" to FR1_LABELS.joinToString(","),
            ).joinToString("&") { (name, value) -> "$name=${URLEncoder.encode(value, StandardCharsets.UTF_8)}" }
        val builder = HttpRequest.newBuilder(URI.create("${baseUrl.trimEnd('/')}/swap/v2/build?$query")).GET()
        if (apiKey.isNotEmpty()) builder.header("x-api-key", apiKey)
        // The future ends when the body is read, so the limit covers the whole call (rule 1).
        val future = httpClient.sendAsync(builder.build(), HttpResponse.BodyHandlers.ofString())
        val response =
            try {
                future.get(timeLimit.toNanos(), TimeUnit.NANOSECONDS)
            } catch (exception: Exception) {
                future.cancel(true)
                throw exception
            }
        if (response.statusCode() != HTTP_OK) {
            notAvailable("HTTP status ${response.statusCode()}")
            return null
        }
        return response.body()
    }

    private fun parse(
        body: String,
        inputMint: String,
        outputMint: String,
        amount: BigInteger,
    ): JupiterResult {
        val root = MAPPER.readTree(body)
        if (!root.isObject) return notAvailable("body is not a JSON object")
        if (root.text("inputMint") != inputMint || root.text("outputMint") != outputMint) {
            return notAvailable("mints differ from the request")
        }
        val inAmount = root.digits("inAmount")
        if (inAmount == null || inAmount != amount) return notAvailable("inAmount differs from the request")
        val outAmount = root.digits("outAmount")
        if (outAmount == null || outAmount > MAX_AMOUNT) return notAvailable("outAmount is not valid")
        val plan = root.get("routePlan")
        if (plan == null || !plan.isArray || plan.isEmpty) return notAvailable("routePlan is not valid")
        val steps = mutableListOf<RouteStep>()
        for (node in plan) {
            steps += parseStep(node) ?: return notAvailable("a route step is not valid")
        }
        return Quote(inAmount, outAmount, steps)
    }

    private fun parseStep(step: JsonNode): RouteStep? {
        if (!step.isObject) return null
        val info = step.get("swapInfo")
        if (info == null || !info.isObject) return null
        val bps = shareBps(step) ?: return null
        return RouteStep(
            label = info.text("label") ?: return null,
            pool = info.text("ammKey") ?: return null,
            inputMint = info.text("inputMint") ?: return null,
            outputMint = info.text("outputMint") ?: return null,
            inAmount = info.digits("inAmount") ?: return null,
            outAmount = info.digits("outAmount") ?: return null,
            bps = bps,
        )
    }

    /** Rule 6: `bps` when present and not null, else `percent` × 100 rounded to a whole number. */
    private fun shareBps(step: JsonNode): Int? {
        val bps = step.get("bps")
        if (bps != null && !bps.isNull) {
            if (!bps.isIntegralNumber || !bps.canConvertToInt()) return null
            return bps.intValue().takeIf { it in 0..FULL_SHARE_BPS }
        }
        val percent = step.get("percent")
        if (percent == null || !percent.isNumber) return null
        val value = percent.decimalValue()
        if (value < BigDecimal.ZERO || value > BigDecimal(PERCENT_MAX)) return null
        return value.multiply(BigDecimal(PERCENT_MAX)).setScale(0, RoundingMode.HALF_UP).intValueExact()
    }

    private fun JsonNode.text(field: String): String? = get(field)?.takeIf { it.isString }?.stringValue()

    private fun JsonNode.digits(field: String): BigInteger? = text(field)?.takeIf { DIGITS.matches(it) }?.let { BigInteger(it) }

    private fun notAvailable(reason: String): NotAvailable {
        // Only the HTTP status or the exception type: never the key, never a time (CN-12).
        logger.debug("Jupiter quote not available: {}", reason)
        return NotAvailable
    }

    private companion object {
        const val HTTP_OK = 200
        const val PERCENT_MAX = 100
        val DIGITS = Regex("[0-9]+")

        /** The largest 64-bit unsigned number (technical standards 13). */
        val MAX_AMOUNT: BigInteger = BigInteger.TWO.pow(64) - BigInteger.ONE
        val MAPPER: JsonMapper = JsonMapper.builder().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build()
    }
}
