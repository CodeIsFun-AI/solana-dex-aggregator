package dexagg.core.market

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FreshnessTest {
    private val dataTime = Instant.parse("2026-11-02T10:00:00Z")
    private val limit = Duration.ofSeconds(10)

    private fun clockAt(instant: Instant): Clock = Clock.fixed(instant, ZoneOffset.UTC)

    @Test
    fun `age is now minus dataTime`() {
        val pool = pool("p", "a", "b", dataTime)
        assertEquals(Duration.ofMillis(2_500), Freshness.age(pool, dataTime.plusMillis(2_500)))
        assertEquals(Duration.ofMillis(2_500), Freshness.age(pool, clockAt(dataTime.plusMillis(2_500))))
    }

    @Test
    fun `age is null when dataTime is null`() {
        assertNull(Freshness.age(pool("p", "a", "b", null), dataTime))
    }

    @Test
    fun `pool with null dataTime is never fresh`() {
        val pool = pool("p", "a", "b", null)
        assertFalse(Freshness.isFresh(pool, clockAt(dataTime), limit))
        assertFalse(Freshness.isFresh(pool, clockAt(Instant.EPOCH), Duration.ofDays(100_000)))
    }

    @Test
    fun `pool exactly at the limit is fresh`() {
        val pool = pool("p", "a", "b", dataTime)
        assertTrue(Freshness.isFresh(pool, clockAt(dataTime.plus(limit)), limit))
    }

    @Test
    fun `pool 1 ms over the limit is not fresh`() {
        val pool = pool("p", "a", "b", dataTime)
        assertFalse(Freshness.isFresh(pool, clockAt(dataTime.plus(limit).plusMillis(1)), limit))
    }

    @Test
    fun `pool with age 0 is fresh`() {
        assertTrue(Freshness.isFresh(pool("p", "a", "b", dataTime), clockAt(dataTime), limit))
    }

    @Test
    fun `freshness follows the given limit`() {
        val pool = pool("p", "a", "b", dataTime)
        val now = dataTime.plusSeconds(15)
        assertFalse(Freshness.isFresh(pool, now, Duration.ofSeconds(10)))
        assertTrue(Freshness.isFresh(pool, now, Duration.ofSeconds(20)))
    }

    @Test
    fun `route data age is the largest age of its pools`() {
        val now = dataTime.plusSeconds(10)
        val pools =
            listOf(
                pool("p1", "a", "b", dataTime.plusSeconds(8)),
                pool("p2", "b", "c", dataTime.plusMillis(3_250)),
                pool("p3", "c", "d", dataTime.plusSeconds(9)),
            )
        assertEquals(Duration.ofMillis(6_750), Freshness.dataAge(pools, now))
    }

    @Test
    fun `route data age is null for no pools or a pool with no dataTime`() {
        assertNull(Freshness.dataAge(emptyList(), dataTime))
        assertNull(Freshness.dataAge(listOf(pool("p1", "a", "b", dataTime), pool("p2", "b", "c", null)), dataTime))
    }
}
