package dexagg.solana.indexer.price

import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.indexer.registry.PoolRegistry
import dexagg.solana.indexer.store.InMemoryIndexStore
import dexagg.solana.indexer.store.Saver
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Unit tests of the price runner's schedule (SOLANADEXA-109, architecture.md 7.1): a `start()` after a `stop()`
 * starts nothing, and `stop()` leaves no run behind. The interval is short, so several periods pass while a test
 * looks for a run.
 */
class PriceRunnerTest {
    private val clock = Clock.fixed(Instant.parse("2026-11-24T10:00:00Z"), ZoneOffset.UTC)
    private val registry = PoolRegistry()
    private val saver = Saver(registry, InMemoryIndexStore(), clock)

    /** Counts the finished price rounds; its latch opens at the next run. */
    private class Runs {
        val count = AtomicInteger()

        @Volatile
        private var latch = CountDownLatch(1)

        fun record() {
            count.incrementAndGet()
            latch.countDown()
        }

        /** A fresh latch, opened by any run after this call. */
        fun watch(): CountDownLatch = CountDownLatch(1).also { latch = it }
    }

    private fun runner(runs: Runs): PriceRunner {
        val runner =
            PriceRunner(
                registry,
                saver,
                clock,
                setOf(hexKey("01")),
                BigDecimal(10_000),
                Duration.ofMillis(INTERVAL_MILLIS),
                { 6 },
            )
        runner.setRoundListener { runs.record() }
        return runner
    }

    private fun hexKey(hex: String): Pubkey {
        val bytes = ByteArray(Pubkey.LENGTH) { hex.toInt(16).toByte() }
        return Pubkey.fromBytes(bytes)
    }

    @Test
    fun `a stop before a start makes the start run nothing`() {
        val runs = Runs()
        val runner = runner(runs)
        // The rule: stop() ends every schedule, also when it comes before start().
        runner.stop()
        val afterStop = runs.watch()
        assertFailsWith<IllegalStateException> { runner.start() }
        // Several schedule periods pass. Without the stopped state, start() starts a schedule that nothing ends.
        assertFalse(afterStop.await(PERIODS_WAIT_MILLIS, TimeUnit.MILLISECONDS), "a price run happened after the stop")
        assertEquals(0, runs.count.get())
    }

    @Test
    fun `a start after a stop makes no price run in the next schedule periods`() {
        val runs = Runs()
        val runner = runner(runs)
        val afterStart = runs.watch()
        runner.start()
        assertTrue(afterStart.await(AWAIT_MILLIS, TimeUnit.MILLISECONDS), "the started schedule made no price run")
        runner.stop()
        val countAfterStop = runs.count.get()
        val afterStop = runs.watch()
        // The rule: a start() after a stop() starts nothing. Without the stopped state it would start a schedule.
        assertFailsWith<IllegalStateException> { runner.start() }
        assertFalse(afterStop.await(PERIODS_WAIT_MILLIS, TimeUnit.MILLISECONDS), "a price run happened after start() came after stop()")
        assertEquals(countAfterStop, runs.count.get())
    }

    @Test
    fun `a start on another thread after a stop leaves no schedule running`() {
        val runs = Runs()
        val runner = runner(runs)
        // A start() on another thread, at the same time as stop(): it waits for the stop to return first.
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
        runner.stop()
        // Watch for a run before the start on the other thread can make one, so none is lost.
        val afterStop = runs.watch()
        val countAfterStop = runs.count.get()
        stopReturned.countDown()
        starter.join(AWAIT_MILLIS)
        assertFalse(starter.isAlive, "start() did not end")
        // The rule: stop() ends every schedule, so the later start() starts nothing.
        val error = startError.get()
        if (error != null) assertTrue(error is IllegalStateException, "start() failed for another reason: $error")
        assertFalse(afterStop.await(PERIODS_WAIT_MILLIS, TimeUnit.MILLISECONDS), "a price run happened after the stop")
        assertEquals(countAfterStop, runs.count.get())
    }

    private companion object {
        const val INTERVAL_MILLIS = 10L

        /** Long enough for many schedule periods. */
        const val PERIODS_WAIT_MILLIS = 200L

        /** A wait for the first run of a started schedule. */
        const val AWAIT_MILLIS = 5_000L
    }
}
