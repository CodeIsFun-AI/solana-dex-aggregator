package dexagg.solana.rpc

import dexagg.testsupport.fakerpc.FakeAccount
import dexagg.testsupport.fakerpc.FakeRpcServer
import java.time.Duration
import java.time.Instant
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Integration tests of the merge window of [StreamPool] (architecture.md 4.7 rule 5, ADR-023, SOLANADEXA-102), with
 * the fake stream and a moved clock.
 */
class StreamPoolMergeWindowIntegrationTest {
    /** One fake provider for the pool: its name, its kind, and its fake server with the stream. */
    private class FakeProvider(
        val name: String,
        val kind: RpcProviderKind,
        val server: FakeRpcServer,
    ) {
        val forPool: StreamProvider get() = StreamProvider(name, kind, server.wsUrl)
    }

    private val start = Instant.parse("2026-11-10T10:00:00Z")
    private val clock = MovableClock(start)
    private val silenceLimit = Duration.ofSeconds(60)
    private val probeInterval = Duration.ofSeconds(60)
    private val program = address(1)
    private val addressA = address(9)
    private val addressB = address(10)
    private val addressC = address(11)
    private val accountData = ByteArray(8) { (it + 1).toByte() }
    private val subscriptions = listOf(ProgramSubscription(program, listOf(AccountFilter.DataSize(8))))
    private val events = LinkedBlockingQueue<StreamEvent>()
    private val nextSlot = AtomicLong(1_000_000)

    private val f1 = FakeProvider("F1", RpcProviderKind.FREE, FakeRpcServer.start())
    private val f2 = FakeProvider("F2", RpcProviderKind.FREE, FakeRpcServer.start())
    private val servers = listOf(f1, f2)

    private var pool: StreamPool? = null

    @AfterTest
    fun tearDown() {
        pool?.close()
        servers.forEach { runCatching { it.server.stop() } }
    }

    // ---- helpers

    private fun newPool(listener: (StreamEvent) -> Unit = { event -> events += event }): StreamPool =
        StreamPool(
            servers.map { it.forPool },
            subscriptions,
            listener,
            clock,
            probeInterval,
            silenceLimit,
        ).also { pool = it }

    /** Starts the pool, makes both sessions live, and returns the start time. */
    private fun startLive(listener: (StreamEvent) -> Unit = { event -> events += event }): StreamPool {
        val pool = newPool(listener)
        pool.start()
        await("both sessions have their slot subscription") {
            f1.server.streamSubscriptionCount("slotSubscribe") == 1 && f2.server.streamSubscriptionCount("slotSubscribe") == 1
        }
        markLive()
        await("both sessions live") {
            pool.status(clock.instant()).map { it.providerName }.toSet() == setOf("F1", "F2")
        }
        return pool
    }

    /** Sends one slot to each provider and waits until its session saw it at the current clock time. */
    private fun markLive() {
        val now = clock.instant()
        servers.forEach { it.server.slot = nextSlot.getAndIncrement() }
        await("the sessions are live at $now") {
            val live = pool!!.status(now)
            servers.all { provider -> live.any { it.providerName == provider.name && it.lastSlotAt == now } }
        }
    }

    /** Moves the clock forward in steps shorter than the silence limit, keeping both sessions live. */
    private fun advanceClock(by: Duration) {
        val step = silenceLimit.dividedBy(2)
        var moved = Duration.ZERO
        while (moved < by) {
            clock.advance(minOf(step, by - moved))
            moved += minOf(step, by - moved)
            markLive()
        }
    }

    /** Puts [address] on [provider] at [slot], so that its subscription sends one account change. */
    private fun putAccount(
        provider: FakeProvider,
        address: String,
        slot: Long,
    ) {
        provider.server.slot = slot
        provider.server.putAccount(FakeAccount(address, program, 1, false, accountData))
    }

    private fun nextAccountChange(): StreamEvent.AccountChanged =
        events.poll(15, TimeUnit.SECONDS) as? StreamEvent.AccountChanged
            ?: fail("No account change came within 15 seconds")

    private fun await(
        what: String,
        condition: () -> Boolean,
    ) {
        val limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (!condition()) {
            if (System.nanoTime() > limit) fail("Did not happen in time: $what")
            Thread.onSpinWait()
        }
    }

    private fun poolThreads(): Int = Thread.getAllStackTraces().keys.count { it.isAlive && it.name.startsWith("stream-pool") }

    // ---- technical criteria

    @Test
    fun `a change inside the 10 minute window is merged and at 10 minutes the address is forgotten`() {
        startLive()

        // t0: a change of A with slot 100 is passed on.
        putAccount(f1, addressA, 100)
        assertEquals(100, nextAccountChange().slot)

        // t0 + 9 min 59 s: an older slot of A is still dropped.
        advanceClock(Duration.ofMinutes(9).plusSeconds(59))
        putAccount(f1, addressA, 90)
        // B is a new address, so its change comes right after the dropped A change. If A were passed on, it would
        // come first.
        putAccount(f1, addressB, 200)
        val afterDropped = nextAccountChange()
        assertEquals(addressB, afterDropped.address, "the older slot of A was not dropped inside the window")
        assertEquals(200, afterDropped.slot)

        // t0 + 10 min: A was forgotten, so even an older slot is passed on.
        advanceClock(Duration.ofSeconds(1))
        putAccount(f1, addressA, 90)
        val afterWindow = nextAccountChange()
        assertEquals(addressA, afterWindow.address)
        assertEquals(90, afterWindow.slot, "an older slot of A was dropped after the window ended")

        assertTrue(events.isEmpty(), "an extra change reached the listener: ${events.toList()}")
    }

    @Test
    fun `a newer change renews the address and moves the end of its window`() {
        startLive()

        putAccount(f1, addressA, 100)
        assertEquals(100, nextAccountChange().slot)

        // t0 + 6 min: a newer slot renews A, so its window now ends at t0 + 16 min.
        advanceClock(Duration.ofMinutes(6))
        putAccount(f1, addressA, 110)
        assertEquals(110, nextAccountChange().slot)

        // t0 + 12 min: inside the renewed window, so an older slot is dropped.
        advanceClock(Duration.ofMinutes(6))
        putAccount(f1, addressA, 105)
        putAccount(f1, addressB, 200)
        assertEquals(addressB, nextAccountChange().address, "the older slot of A was not dropped inside the renewed window")

        // t0 + 16 min: the renewed window ended, so even an older slot is passed on.
        advanceClock(Duration.ofMinutes(4))
        putAccount(f1, addressA, 105)
        val afterWindow = nextAccountChange()
        assertEquals(addressA, afterWindow.address)
        assertEquals(105, afterWindow.slot)

        assertTrue(events.isEmpty(), "an extra change reached the listener: ${events.toList()}")
    }

    @Test
    fun `the pool remembers only the addresses of the last 11 minutes and starts no thread for it`() {
        val pool = startLive()
        val threadsBefore = poolThreads()

        putAccount(f1, addressA, 100)
        assertEquals(100, nextAccountChange().slot)
        putAccount(f1, addressB, 100)
        assertEquals(100, nextAccountChange().slot)
        advanceClock(Duration.ofMinutes(6))
        putAccount(f1, addressC, 100)
        assertEquals(100, nextAccountChange().slot)
        await("three remembered addresses") { pool.rememberedAddressCount == 3 }

        // t0 + 11 min: A and B are forgotten, C is still inside its window. No change arrives; only the clock moves.
        advanceClock(Duration.ofMinutes(5))
        await("only C is remembered") { pool.rememberedAddressCount == 1 }

        // The removal runs on the existing check thread: no thread of the pool was added for it.
        assertEquals(threadsBefore, poolThreads(), "the merge window removal started a thread of its own")
    }

    @Test
    fun `the listener is never called while the pool's lock is held`() {
        val executor = Executors.newVirtualThreadPerTaskExecutor()
        val statusAnsweredInsideListener = AtomicBoolean(false)
        val listener: (StreamEvent) -> Unit = { event ->
            if (event is StreamEvent.AccountChanged) {
                // status(now) takes the pool's lock. It can only answer inside the listener call when the listener
                // is not called while that lock is held (architecture.md 4.7 rule 8).
                val future = executor.submit<Unit> { pool!!.status(clock.instant()) }
                statusAnsweredInsideListener.set(runCatching { future.get(5, TimeUnit.SECONDS) }.isSuccess)
            }
            events += event
        }
        try {
            startLive(listener)
            putAccount(f1, addressA, 100)
            assertEquals(100, nextAccountChange().slot)
            assertTrue(
                statusAnsweredInsideListener.get(),
                "the listener was called while the pool's lock was held",
            )
        } finally {
            executor.shutdownNow()
        }
    }
}
