package dexagg.core.market

import java.time.Clock
import java.time.Duration
import java.time.Instant

/** Data age and freshness of pools (architecture.md 5.4, FR-6). */
object Freshness {
    /** `now − dataTime` of the pool, or `null` if the pool has no [Pool.dataTime]. */
    fun age(
        pool: Pool,
        now: Instant,
    ): Duration? = pool.dataTime?.let { Duration.between(it, now) }

    /** The age of the pool at the time of [clock], or `null` if the pool has no [Pool.dataTime]. */
    fun age(
        pool: Pool,
        clock: Clock,
    ): Duration? = age(pool, clock.instant())

    /** True when the pool has a [Pool.dataTime] and its age at [now] is at most [freshnessLimit]. */
    fun isFresh(
        pool: Pool,
        now: Instant,
        freshnessLimit: Duration,
    ): Boolean {
        val age = age(pool, now) ?: return false
        return age <= freshnessLimit
    }

    /** True when the pool has a [Pool.dataTime] and its age at the time of [clock] is at most [freshnessLimit]. */
    fun isFresh(
        pool: Pool,
        clock: Clock,
        freshnessLimit: Duration,
    ): Boolean = isFresh(pool, clock.instant(), freshnessLimit)

    /**
     * The data age of a route: the largest age of its [pools] at [now] (FR-6).
     * `null` if [pools] is empty or a pool has no [Pool.dataTime].
     */
    fun dataAge(
        pools: Collection<Pool>,
        now: Instant,
    ): Duration? {
        if (pools.isEmpty()) return null
        var largest: Duration? = null
        for (pool in pools) {
            val age = age(pool, now) ?: return null
            if (largest == null || age > largest) largest = age
        }
        return largest
    }
}
