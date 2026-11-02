package dexagg.solana.rpc

import java.math.BigDecimal
import java.time.Instant

/** Gives the provider statistics, counted in memory from the start of the service (architecture.md 4.3, FR-11). */
interface RpcStatistics {
    /** The numbers of now: every provider, in settings order. */
    fun snapshot(): RpcStatisticsSnapshot
}

/** The kind of an RPC provider, from the settings. */
enum class RpcProviderKind { FREE, PAID }

/** One provider as the statistics know it: its [name] and [kind] from the settings. Never its URL. */
data class RpcProviderInfo(
    val name: String,
    val kind: RpcProviderKind,
)

/** The statistics at one moment: when they started ([startedAt]), and one entry per provider in settings order. */
data class RpcStatisticsSnapshot(
    val startedAt: Instant,
    val providers: List<ProviderStatistics>,
)

/**
 * The numbers of one provider (architecture.md 4.3).
 *
 * @property requests every call sent to this provider, failed calls too.
 * @property errors every call that failed, whatever the kind.
 * @property p80 response time of all calls at the 80th percentile, in whole milliseconds; 0 when there are no calls.
 * @property dataDelaySeconds how far the provider's highest slot is behind the highest slot of all providers, at 0.4 s
 *   per slot, with one decimal place; `null` until the provider gave its first slot.
 */
data class ProviderStatistics(
    val name: String,
    val kind: RpcProviderKind,
    val requests: Long,
    val errors: Long,
    val p80: Long,
    val p90: Long,
    val p95: Long,
    val p99: Long,
    val dataDelaySeconds: BigDecimal?,
)
