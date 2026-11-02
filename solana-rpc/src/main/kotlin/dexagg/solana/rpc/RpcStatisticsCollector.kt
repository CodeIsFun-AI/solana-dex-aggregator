package dexagg.solana.rpc

import org.HdrHistogram.Histogram
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant

/**
 * Collects the provider statistics from the client observer (architecture.md 4.1, 4.3), in memory only.
 *
 * It knows every provider of [providers] from the start, so a provider with no calls is in the snapshot with zeros.
 * Events of a provider it does not know are not counted. A new collector starts from zero; [clock] gives `startedAt`.
 * Safe for many threads.
 */
class RpcStatisticsCollector(
    providers: List<RpcProviderInfo>,
    clock: Clock,
) : RpcObserver,
    RpcStatistics {
    private val startedAt: Instant = clock.instant()
    private val counters: List<ProviderCounter>
    private val countersByName: Map<String, ProviderCounter>

    init {
        val names = providers.map { it.name }
        require(names.size == names.toSet().size) { "provider names must be unique: $names" }
        counters = providers.map { ProviderCounter(it) }
        countersByName = counters.associateBy { it.info.name }
    }

    override fun onCall(event: RpcCallEvent) {
        countersByName[event.providerName]?.record(event)
    }

    override fun snapshot(): RpcStatisticsSnapshot {
        val copies = counters.map { it.copy() }
        val maxSlot = copies.mapNotNull { it.highestSlot }.maxOrNull()
        return RpcStatisticsSnapshot(
            startedAt = startedAt,
            providers =
                copies.map { copy ->
                    ProviderStatistics(
                        name = copy.info.name,
                        kind = copy.info.kind,
                        requests = copy.requests,
                        errors = copy.errors,
                        p80 = copy.percentile(80.0),
                        p90 = copy.percentile(90.0),
                        p95 = copy.percentile(95.0),
                        p99 = copy.percentile(99.0),
                        dataDelaySeconds = copy.highestSlot?.let { dataDelay(maxSlot!!, it) },
                    )
                },
        )
    }

    /** The counts of one provider. Every read and write holds the lock of this object. */
    private class ProviderCounter(
        val info: RpcProviderInfo,
    ) {
        private val histogram = Histogram(LOWEST_MILLIS, HIGHEST_MILLIS, SIGNIFICANT_DIGITS)
        private var requests = 0L
        private var errors = 0L
        private var highestSlot: Long? = null

        @Synchronized
        fun record(event: RpcCallEvent) {
            requests++
            histogram.recordValue(event.duration.toMillis().coerceIn(LOWEST_MILLIS, HIGHEST_MILLIS))
            when (val outcome = event.outcome) {
                is RpcOutcome.Success -> highestSlot = maxOf(highestSlot ?: outcome.slot, outcome.slot)
                is RpcOutcome.Failure -> errors++
            }
        }

        @Synchronized
        fun copy(): CounterCopy = CounterCopy(info, requests, errors, highestSlot, histogram.copy())
    }

    private class CounterCopy(
        val info: RpcProviderInfo,
        val requests: Long,
        val errors: Long,
        val highestSlot: Long?,
        private val histogram: Histogram,
    ) {
        fun percentile(percentile: Double): Long = if (histogram.totalCount == 0L) 0 else histogram.getValueAtPercentile(percentile)
    }

    private companion object {
        /** Durations are recorded in whole milliseconds, from 1 ms to 1 hour; shorter or longer ones count as the limit. */
        const val LOWEST_MILLIS = 1L
        const val HIGHEST_MILLIS = 3_600_000L

        /** Three significant digits: every value up to 2047 ms is kept exactly. */
        const val SIGNIFICANT_DIGITS = 3

        /** One slot is 0.4 seconds, so the delay in tenths of a second is 4 per slot (exact, one decimal place). */
        const val TENTHS_OF_A_SECOND_PER_SLOT = 4L

        fun dataDelay(
            maxSlot: Long,
            providerSlot: Long,
        ): BigDecimal = BigDecimal.valueOf(Math.multiplyExact(maxSlot - providerSlot, TENTHS_OF_A_SECOND_PER_SLOT), 1)
    }
}
