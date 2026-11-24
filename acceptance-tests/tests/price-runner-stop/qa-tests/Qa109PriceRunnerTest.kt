package dexagg.solana.indexer.qa109

// QA acceptance tests for SOLANADEXA-109: a price runner's start() after its stop() starts nothing
// (architecture.md 7.1, 7.8; What to Build of the task). The price runner has no HTTP API, so QA keeps this Kotlin
// test class in acceptance-tests/ and the spec `solanadexa-109-price-runner-stop.spec.ts` copies it into a clean clone
// of the commit under test and runs it with Gradle. The clone is thrown away.
//
// Everything goes through the public PriceRunner API (start, stop, close, runOnce, lastRunAt), the public
// IndexedSetListener, and the public PoolRegistry/Saver. The tests never call an inner function. The injected clock
// moves on every read, so lastRunAt changes with every price run: that is the run count of the criteria. A run also
// changes the indexed set of the registry, which is the outside effect the tests check.
//
// Each test name starts with its scenario ID, Q-109-n.

import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.pool.PoolKeys
import dexagg.solana.indexer.price.IndexedSetListener
import dexagg.solana.indexer.price.PriceRunner
import dexagg.solana.indexer.registry.PoolRegistry
import dexagg.solana.indexer.store.InMemoryIndexStore
import dexagg.solana.indexer.store.Saver
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.math.BigInteger
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Qa109PriceRunnerTest {
    private val usdc = key(1)
    private val now = Instant.parse("2026-11-24T10:00:00Z")
    private val registry = PoolRegistry()
    private val saver = Saver(registry, InMemoryIndexStore(), Clock.fixed(now, ZoneOffset.UTC))
    private val runners = mutableListOf<PriceRunner>()
    private var next = 1_000L

    @AfterEach
    fun tearDown() {
        runners.forEach { it.close() }
        saver.close()
    }

    // Q-109-1: stop() before start() counts, and the later start() starts nothing (Technical AC 1, What to Build 1).
    @Test
    fun `Q-109-1 Technical a stop then a start makes no price run in the next schedule periods`() {
        val indexedPool = pool(20_000)
        val signals = Signals()
        val runner = runner(listener = { _, _ -> signals.signal() })
        // The rule: stop() ends every schedule, also when it comes before start().
        runner.stop()
        val latch = signals.watch()
        val startError = runCatching { runner.start() }.exceptionOrNull()
        // The runner refuses the start as the other parts of solana-indexer do.
        assertTrue(startError is IllegalStateException, "start() after stop() must refuse, not return: $startError")
        // Several schedule periods pass (200 ms with a 10 ms interval). A schedule that wrongly started would run
        // at once and index the pool.
        assertFalse(latch.await(PERIODS_WAIT_MILLIS, TimeUnit.MILLISECONDS), "a price run happened after the stop")
        assertNull(runner.lastRunAt, "a price run ended after the stop")
        assertFalse(registry.get(indexedPool)!!.indexed, "a price run indexed a pool after the stop")
    }

    // Q-109-2: start() then stop(): no price run after stop() returns (Technical AC 2).
    @Test
    fun `Q-109-2 Technical a start then a stop makes no price run after the stop returns`() {
        val indexedPool = pool(20_000)
        val signals = Signals()
        val runner = runner(listener = { _, _ -> signals.signal() })
        runner.start()
        waitFor("the first price run") { runner.lastRunAt != null }
        assertTrue(registry.get(indexedPool)!!.indexed, "the first run must index the pool")
        val latch = signals.watch()
        runner.stop()
        val lastRunAt = runner.lastRunAt
        assertNotNull(lastRunAt, "a run ended before the stop")
        // A run now would take the pool below the limit, so a run after the stop shows in the indexed flag too.
        registry.setAmounts(indexedPool, BigInteger.ONE, null, now)
        // Several schedule periods pass. No run may end after stop() returned.
        assertFalse(latch.await(PERIODS_WAIT_MILLIS, TimeUnit.MILLISECONDS), "a price run happened after stop() returned")
        assertEquals(lastRunAt, runner.lastRunAt, "a price run ended after stop() returned")
        assertTrue(registry.get(indexedPool)!!.indexed, "a price run changed the indexed set after stop() returned")
    }

    // Q-109-3: stop() while start() runs on another thread leaves no schedule running (What to Build 2).
    @Test
    fun `Q-109-3 Technical a stop while a start on another thread runs leaves no schedule running`() {
        // Part 1, the interleaving the task names: stop() is in effect while start() runs on another thread.
        val indexedPool = pool(20_000)
        val signals = Signals()
        val runner = runner(listener = { _, _ -> signals.signal() })
        val stopReturned = CountDownLatch(1)
        val startError = AtomicReference<Throwable?>()
        val starter =
            Thread {
                stopReturned.await(AWAIT_MILLIS, TimeUnit.MILLISECONDS)
                try {
                    runner.start()
                } catch (e: Throwable) {
                    startError.set(e)
                }
            }
        starter.start()
        val latch = signals.watch()
        runner.stop()
        stopReturned.countDown()
        starter.join(AWAIT_MILLIS)
        assertFalse(starter.isAlive, "start() on the other thread did not end")
        val error = startError.get()
        assertTrue(error is IllegalStateException, "start() on the other thread after stop() must refuse: $error")
        assertFalse(latch.await(PERIODS_WAIT_MILLIS, TimeUnit.MILLISECONDS), "a price run happened after the stop")
        assertNull(runner.lastRunAt, "a price run ended after the stop")
        assertFalse(registry.get(indexedPool)!!.indexed, "a price run indexed a pool after the stop")

        // Part 2, the race itself: stop() and start() on another thread start at the same moment, several times.
        // Whichever call wins the lock, no run may follow stop(), and start() may fail only by refusing.
        repeat(RACES) { race ->
            val raceSignals = Signals()
            val raceRunner = runner(listener = { _, _ -> raceSignals.signal() })
            val barrier = CyclicBarrier(2)
            val raceError = AtomicReference<Throwable?>()
            val racer =
                Thread {
                    barrier.await(AWAIT_MILLIS, TimeUnit.MILLISECONDS)
                    try {
                        raceRunner.start()
                    } catch (e: Throwable) {
                        raceError.set(e)
                    }
                }
            racer.start()
            barrier.await(AWAIT_MILLIS, TimeUnit.MILLISECONDS)
            raceRunner.stop()
            racer.join(AWAIT_MILLIS)
            assertFalse(racer.isAlive, "start() on the other thread did not end in race $race")
            val raceStartError = raceError.get()
            assertTrue(raceStartError == null || raceStartError is IllegalStateException, "start() failed for another reason in race $race: $raceStartError")
            val lastRunAt = raceRunner.lastRunAt
            val raceLatch = raceSignals.watch()
            assertFalse(raceLatch.await(RACE_WAIT_MILLIS, TimeUnit.MILLISECONDS), "a price run happened after stop() in race $race")
            assertEquals(lastRunAt, raceRunner.lastRunAt, "a price run ended after stop() in race $race")
        }
    }

    // Q-109-4: a start() after a stop() of a runner that had started also starts nothing (What to Build 1).
    @Test
    fun `Q-109-4 Technical a start after a stop of a started runner starts nothing`() {
        val indexedPool = pool(20_000)
        val signals = Signals()
        val runner = runner(listener = { _, _ -> signals.signal() })
        runner.start()
        waitFor("the first price run") { runner.lastRunAt != null }
        runner.stop()
        val lastRunAt = runner.lastRunAt
        assertNotNull(lastRunAt, "a run ended before the stop")
        // The runner remembers the stop, also after a real schedule existed.
        val startError = runCatching { runner.start() }.exceptionOrNull()
        assertTrue(startError is IllegalStateException, "start() after stop() must refuse, not return: $startError")
        val latch = signals.watch()
        registry.setAmounts(indexedPool, BigInteger.ONE, null, now)
        // Several schedule periods pass. No run may happen after the second start().
        assertFalse(latch.await(PERIODS_WAIT_MILLIS, TimeUnit.MILLISECONDS), "a price run happened after the second start()")
        assertEquals(lastRunAt, runner.lastRunAt, "a price run ended after the second start()")
        assertTrue(registry.get(indexedPool)!!.indexed, "a price run changed the indexed set after the second start()")
    }

    // Q-109-5: runOnce() stays as it is: a direct call still computes the indexed set, with no schedule.
    @Test
    fun `Q-109-5 Technical runOnce still computes the indexed set as it is`() {
        val indexedPool = pool(20_000)
        val runner = runner()
        val result = runner.runOnce()
        assertEquals(listOf(indexedPool), result.joined, "a direct run must index the pool above the limit")
        assertEquals(1, result.indexedCount)
        assertTrue(registry.get(indexedPool)!!.indexed, "a direct run must set the indexed flag")
        assertNotNull(runner.lastRunAt, "a direct run must note its end time")
    }

    private fun runner(
        clock: Clock = AdvancingClock(now),
        interval: Duration = Duration.ofMillis(INTERVAL_MILLIS),
        listener: IndexedSetListener = IndexedSetListener.NONE,
    ): PriceRunner =
        PriceRunner(registry, saver, clock, setOf(usdc), BigDecimal("10000"), interval, { 6 }, listener)
            .also { runners += it }

    /** A pool worth [usdcUnits] USDC units (6 decimals, 1 USD each) and an unpriced token: 20,000 USD is above the limit. */
    private fun pool(usdcUnits: Long): Pubkey {
        val address = key(next++)
        registry.add(PoolKeys(address, "Raydium AMM v4", usdc, key(next++), key(next++), key(next++)))
        registry.setAmounts(address, BigInteger.valueOf(usdcUnits).multiply(BigInteger.valueOf(1_000_000)), null, now)
        return address
    }

    private fun key(n: Long): Pubkey {
        val bytes = ByteArray(Pubkey.LENGTH)
        var v = (n + 1) * -0x61c8864680b583ebL
        for (i in 0 until 4) {
            v = (v xor (v ushr 29)) * -0x40a7b892e31b1a47L + i
            for (j in 0 until 8) bytes[i * 8 + j] = (v ushr (8 * j)).toByte()
        }
        return Pubkey.fromBytes(bytes)
    }

    private fun waitFor(
        what: String,
        condition: () -> Boolean,
    ) {
        val limit = System.nanoTime() + Duration.ofSeconds(20).toNanos()
        while (!condition()) {
            check(System.nanoTime() < limit) { "$what did not happen in 20 s" }
            Thread.onSpinWait()
            Thread.yield()
        }
    }

    /** A fresh latch that any price run opens; the tests wait on it for a bounded window to look for a run. */
    private class Signals {
        @Volatile
        private var latch = CountDownLatch(1)

        fun signal() = latch.countDown()

        fun watch(): CountDownLatch = CountDownLatch(1).also { latch = it }
    }

    /** A clock that moves on every read, so lastRunAt changes with every price run and gives the run count. */
    private class AdvancingClock(private val base: Instant) : Clock() {
        private val reads = AtomicInteger()

        override fun instant(): Instant = base.plusMillis(reads.incrementAndGet().toLong())

        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId): Clock = this
    }

    private companion object {
        const val INTERVAL_MILLIS = 10L

        /** Several schedule periods with the 10 ms interval: the window in which no run may happen. */
        const val PERIODS_WAIT_MILLIS = 200L

        /** The window in which no run may follow stop() in one race. */
        const val RACE_WAIT_MILLIS = 100L

        /** How many times stop() and start() race for the lock. */
        const val RACES = 5

        /** A wait for the first run of a started schedule, or for another thread to end. */
        const val AWAIT_MILLIS = 5_000L
    }
}
