package dexagg.app.web

import com.fasterxml.jackson.annotation.JsonPropertyOrder
import dexagg.solana.rpc.ProviderStatistics
import dexagg.solana.rpc.RpcStatistics
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.math.BigDecimal
import java.time.Instant

/**
 * `GET /api/v1/rpc-providers/stats` (architecture.md 8.4, F-07): the provider statistics of [RpcStatistics], counted
 * from the start of the service. Providers come in settings order. The answer never holds a provider URL or a credit
 * count (FX-16). Any failure is an unexpected error and gives `INTERNAL_ERROR` (architecture.md 8.1).
 */
@RestController
@RequestMapping("/api/v1/rpc-providers")
class RpcProviderStatsController(
    private val rpcStatistics: RpcStatistics,
) {
    @GetMapping("/stats")
    fun stats(): RpcProviderStatsResponse {
        val snapshot = rpcStatistics.snapshot()
        return RpcProviderStatsResponse(
            startedAt = snapshot.startedAt,
            providers = snapshot.providers.map { it.toResponse() },
        )
    }

    private fun ProviderStatistics.toResponse(): RpcProviderStatsEntry =
        RpcProviderStatsEntry(
            name = name,
            kind = kind.name,
            requests = requests,
            errors = errors,
            responseTimeMs = ResponseTimeMs(p80 = p80, p90 = p90, p95 = p95, p99 = p99),
            dataDelaySeconds = dataDelaySeconds,
        )
}

/** The body of `GET /api/v1/rpc-providers/stats` (architecture.md 8.4). */
@JsonPropertyOrder("startedAt", "providers")
data class RpcProviderStatsResponse(
    val startedAt: Instant,
    val providers: List<RpcProviderStatsEntry>,
)

/** One provider in the statistics answer. `dataDelaySeconds` is `null` while not known (PD-16). */
@JsonPropertyOrder("name", "kind", "requests", "errors", "responseTimeMs", "dataDelaySeconds")
data class RpcProviderStatsEntry(
    val name: String,
    val kind: String,
    val requests: Long,
    val errors: Long,
    val responseTimeMs: ResponseTimeMs,
    val dataDelaySeconds: BigDecimal?,
)

/** Response time percentiles of one provider, in whole milliseconds. */
@JsonPropertyOrder("p80", "p90", "p95", "p99")
data class ResponseTimeMs(
    val p80: Long,
    val p90: Long,
    val p95: Long,
    val p99: Long,
)
