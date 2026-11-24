package dexagg.solana.indexer.price

import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.pool.PoolKeys
import dexagg.solana.dex.pool.PriceFraction
import dexagg.solana.indexer.registry.PoolRegistry
import dexagg.solana.indexer.store.InMemoryIndexStore
import dexagg.solana.indexer.store.Saver
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.math.BigInteger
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
 * Unit tests of the price runner: its schedule (SOLANADEXA-109, architecture.md 7.1), and the newly priced tokens of a
 * run, in particular the step-3 run of a restart (SOLANADEXA-110, architecture.md 7.5, 7.8, ADR-025).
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

    // ---- The newly priced tokens of a run (SOLANADEXA-110, ADR-025) ----

    private val anchor = hexKey("01")
    private val pricedToken = hexKey("02")
    private val laterToken = hexKey("03")
    private val missingToken = hexKey("04")

    /** A pool of [mintA] and [mintB] with an amount for A, and its spot price when [spot] is not `null`. */
    private fun addPool(
        address: String,
        mintA: Pubkey,
        mintB: Pubkey,
        spot: PriceFraction?,
    ): Pubkey {
        val pool = hexKey(address)
        registry.add(PoolKeys(pool, "Fake DEX", mintA, mintB, hexKey("a$address"), hexKey("b$address")))
        registry.setAmounts(pool, BigInteger.valueOf(2_000_000_000L), null, clock.instant())
        if (spot != null) registry.setSpotPrice(pool, spot)
        return pool
    }

    /** A registry with a priced token, a token priced later, and a token whose decimals are missing. */
    private fun priceRunnerWithPools(): Pair<PriceRunner, Pubkey> {
        addPool("10", anchor, pricedToken, ONE)
        val candidate = addPool("11", anchor, laterToken, null)
        addPool("12", anchor, missingToken, ONE)
        val runner =
            PriceRunner(
                registry,
                saver,
                clock,
                setOf(anchor),
                BigDecimal(10_000),
                Duration.ofSeconds(60),
                decimals = MintDecimals { mint -> if (mint == missingToken) null else 6 },
            )
        return runner to candidate
    }

    @Test
    fun `the step-3 run of a restart names no newly priced token, but its source candidates and missing decimals`() {
        val (runner, candidate) = priceRunnerWithPools()
        val summaries = ArrayList<PriceRoundSummary>()
        runner.setRoundListener { summaries.add(it) }

        val result = runner.runOnceAtRestartStep3()
        val summary = summaries.single()
        // ADR-025: the tokens priced at restart step 3 count as priced before, so none is named as newly priced.
        assertEquals(emptyList(), summary.newlyPriced, "the step-3 run named a newly priced token")
        assertTrue(summary.pricedTokens.containsAll(listOf(anchor, pricedToken)), "the step-3 run priced the saved tokens")
        // The source candidates and the missing decimals are named as usual (7.5).
        assertEquals(listOf(candidate), summary.sourceCandidates, "the source candidate is named")
        assertEquals(setOf(missingToken), summary.missingDecimals, "the missing decimals are named")
        assertEquals(setOf(missingToken), result.missingDecimals)
    }

    @Test
    fun `the run after restart step 3 names only the tokens that had no price after the step-3 run`() {
        val (runner, candidate) = priceRunnerWithPools()
        val summaries = ArrayList<PriceRoundSummary>()
        runner.setRoundListener { summaries.add(it) }
        runner.runOnceAtRestartStep3()

        // The balance reader reads the source candidate's account and sets its spot price; a later run prices the token.
        registry.setSpotPrice(candidate, ONE)
        runner.runOnce()

        val summary = summaries.last()
        assertEquals(listOf(laterToken), summary.newlyPriced, "only the token priced after step 3 is newly priced")
        assertFalse(summary.newlyPriced.contains(pricedToken), "the token priced at step 3 is not named again")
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
        val ONE = PriceFraction(BigInteger.ONE, BigInteger.ONE)
        const val INTERVAL_MILLIS = 10L

        /** Long enough for many schedule periods. */
        const val PERIODS_WAIT_MILLIS = 200L

        /** A wait for the first run of a started schedule. */
        const val AWAIT_MILLIS = 5_000L
    }
}
