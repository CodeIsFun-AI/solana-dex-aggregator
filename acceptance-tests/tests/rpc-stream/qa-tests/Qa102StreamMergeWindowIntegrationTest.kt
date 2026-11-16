package dexagg.solana.rpc.qa102

// QA acceptance tests for SOLANADEXA-102: the stream pool forgets merged addresses after a 10-minute merge window
// (architecture.md 4.7 rule 5, ADR-023, NFR-2). QA wrote the scenarios from the task's acceptance criteria before
// reading the implementation. The tests use only the public API of `solana-rpc` (`PoolChangeStream`, `StreamPool`,
// `StreamProvider`, `ProgramSubscription`, `StreamEvent`), the fake RPC server stream (architecture.md 4.4), and the
// `internal` member `StreamPool.rememberedAddressCount` that the task allows tests to read, as tests set
// `sessionFactory` today.
//
// Scenarios (from the task's acceptance criteria):
//   Q-102-2  Inside the window nothing changes: a change sent by both sessions reaches the listener once, and an
//            older slot after a newer one is dropped.
//   Q-102-3  A passed on with slot 100 at t0: a change of A with slot 90 at t0 + 9 min 59 s is dropped; a change of
//            A with slot 90 at t0 + 10 min is passed on.
//   Q-102-4  A newer change renews the address: A passed on with 100 at t0 and 110 at t0 + 6 min; a change with 105
//            at t0 + 12 min is dropped; a change with 105 at t0 + 16 min is passed on.
//   Q-102-5  Memory: A and B passed on at t0, C at t0 + 6 min. With the clock at t0 + 11 min the pool remembers
//            only C (waiting with a time limit for the removal).
//   Q-102-6  The removal starts no thread of its own.
//   Q-102-7  The listener is never called while the pool's lock is held (architecture.md 4.7 rule 8).
//
// The product criterion (the existing stream pool tests pass unchanged) and the "moved clock, no fixed sleeps;
// ./gradlew build passes" criterion are checked by the Playwright spec that runs this class; this class itself uses a
// moved clock and waits for conditions with a time limit, and it never sleeps for a fixed time.

import dexagg.solana.rpc.AccountFilter
import dexagg.solana.rpc.ProgramSubscription
import dexagg.solana.rpc.RpcProviderKind
import dexagg.solana.rpc.StreamEvent
import dexagg.solana.rpc.StreamPool
import dexagg.solana.rpc.StreamProvider
import dexagg.testsupport.fakerpc.FakeAccount
import dexagg.testsupport.fakerpc.FakeRpcServer
import org.junit.jupiter.api.Timeout
import java.math.BigInteger
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@Timeout(value = 120, unit = TimeUnit.SECONDS)
class Qa102StreamMergeWindowIntegrationTest {
    private val opened = CopyOnWriteArrayList<AutoCloseable>()

    @AfterTest
    fun closeAll() {
        opened.reversed().forEach { runCatching { it.close() } }
    }

    // ---------- helpers ----------

    /** A clock whose time only the test moves (technical-standards.md 8: no wall clock, no fixed sleeps). */
    private class MovedClock(
        start: Instant,
    ) : Clock() {
        @Volatile
        var now: Instant = start

        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId?): Clock = this

        override fun instant(): Instant = now

        fun advance(by: Duration) {
            now = now.plus(by)
        }
    }

    /** A base58 address of 32 bytes, built from [seed]. */
    private fun key(seed: Int): String {
        val bytes = ByteArray(32) { index -> if (index == 0) 9 else (seed * 7 + index * 3 + 1).toByte() }
        val alphabet = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
        var number = BigInteger(1, bytes)
        val text = StringBuilder()
        val base = BigInteger.valueOf(58)
        while (number > BigInteger.ZERO) {
            val (quotient, remainder) = number.divideAndRemainder(base)
            text.append(alphabet[remainder.toInt()])
            number = quotient
        }
        return text.reverse().toString()
    }

    private val start = Instant.parse("2026-11-10T10:00:00Z")
    private val clock = MovedClock(start)
    private val silenceLimit = Duration.ofSeconds(60)
    private val probeInterval = Duration.ofSeconds(60)
    private val program = key(1)
    private val addressA = key(9)
    private val addressB = key(10)
    private val addressC = key(11)
    private val accountData = ByteArray(8) { (it + 1).toByte() }
    private val subscriptions = listOf(ProgramSubscription(program, listOf(AccountFilter.DataSize(8))))
    private val events = LinkedBlockingQueue<StreamEvent.AccountChanged>()
    private val nextSlot = AtomicLong(1_000_000)

    /** One fake provider: its settings name and kind, and its fake server with the stream. */
    private inner class FakeProvider(
        val name: String,
        val kind: RpcProviderKind,
    ) {
        val server: FakeRpcServer =
            FakeRpcServer.start().also { server -> opened += AutoCloseable { server.stop() } }

        val forPool: StreamProvider get() = StreamProvider(name, kind, server.wsUrl)
    }

    private val f1 = FakeProvider("F1", RpcProviderKind.FREE)
    private val f2 = FakeProvider("F2", RpcProviderKind.FREE)

    private var pool: StreamPool? = null

    private fun newPool(
        providers: List<StreamProvider>,
        listener: (StreamEvent) -> Unit = { event -> if (event is StreamEvent.AccountChanged) events += event },
    ): StreamPool =
        StreamPool(
            providers,
            subscriptions,
            listener,
            clock,
            probeInterval,
            silenceLimit,
        ).also {
            pool = it
            opened += it
        }

    /** Starts the pool with [providers], makes each session live, and returns the pool. */
    private fun startLive(providers: List<FakeProvider>): StreamPool {
        val pool = newPool(providers.map { it.forPool })
        pool.start()
        waitFor("every provider has its slot subscription") {
            providers.all { it.server.streamSubscriptionCount("slotSubscribe") == 1 }
        }
        providers.forEach { sendSlot(it) }
        waitFor("sessions live: ${providers.map { it.name }}") {
            pool.status(clock.instant()).map { it.providerName }.toSet() == providers.map { it.name }.toSet()
        }
        return pool
    }

    /**
     * Sends slots from [provider] until its session saw one at the current clock time. It sends again when a slot
     * message does not arrive, so that a lost message cannot make the test fail on its setup.
     */
    private fun sendSlot(provider: FakeProvider) {
        waitFor("the slot subscription of ${provider.name}") {
            provider.server.streamSubscriptionCount("slotSubscribe") >= 1
        }
        val now = clock.instant()
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (true) {
            provider.server.slot = nextSlot.getAndIncrement()
            val stepEnd = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (System.nanoTime() < stepEnd) {
                if (pool!!.status(now).any { it.providerName == provider.name && it.lastSlotAt == now }) return
                Thread.onSpinWait()
            }
            check(System.nanoTime() < end) { "Timeout waiting for: the session of ${provider.name} saw a slot at $now" }
        }
    }

    /** Moves the clock forward in steps shorter than the silence limit, keeping [keepLive] live at every step. */
    private fun advanceKeepingLive(
        by: Duration,
        keepLive: List<FakeProvider>,
    ) {
        val step = silenceLimit.dividedBy(2)
        var moved = Duration.ZERO
        while (moved < by) {
            val chunk = minOf(step, by - moved)
            clock.advance(chunk)
            moved += chunk
            keepLive.forEach { sendSlot(it) }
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
        events.poll(20, TimeUnit.SECONDS)
            ?: throw AssertionError("No account change came within 20 seconds")

    /** Waits with a time limit for [condition]; it never sleeps for a fixed time (technical-standards.md 8). */
    private fun waitFor(
        what: String,
        condition: () -> Boolean,
    ) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (!condition()) {
            check(System.nanoTime() < end) { "Timeout waiting for: $what" }
            Thread.onSpinWait()
        }
    }

    private fun poolThreads(): Int = Thread.getAllStackTraces().keys.count { it.isAlive && it.name.startsWith("stream-pool") }

    // ---------- Q-102-2: inside the window nothing changes ----------

    @Test
    fun `Q-102-2 a change sent by both sessions reaches the listener once and an older slot is dropped`() {
        startLive(listOf(f1, f2))

        // The first session sends slot 100: the listener gets it.
        putAccount(f1, addressA, 100)
        val first = nextAccountChange()
        assertEquals(addressA, first.address)
        assertEquals(100, first.slot)

        // The same change from the other session, then an older slot of A, then a change of a new address B. If
        // either A change were passed on, it would reach the listener before B, in the order the session sent them.
        putAccount(f2, addressA, 100)
        putAccount(f2, addressA, 90)
        putAccount(f2, addressB, 200)
        val second = nextAccountChange()
        assertEquals(addressB, second.address, "a repeated or older change of A reached the listener: $second")
        assertEquals(200, second.slot)
    }

    // ---------- Q-102-3: the 10-minute boundary ----------

    @Test
    fun `Q-102-3 a change at 9 minutes 59 seconds is dropped and at 10 minutes is passed on`() {
        startLive(listOf(f1))

        // t0: a change of A with slot 100 is passed on.
        putAccount(f1, addressA, 100)
        assertEquals(100, nextAccountChange().slot)

        // t0 + 9 min 59 s: an older slot of A is still dropped.
        advanceKeepingLive(Duration.ofMinutes(9).plusSeconds(59), listOf(f1))
        putAccount(f1, addressA, 90)
        putAccount(f1, addressB, 200)
        val afterDropped = nextAccountChange()
        assertEquals(addressB, afterDropped.address, "the older slot of A was not dropped inside the window")
        assertEquals(200, afterDropped.slot)

        // t0 + 10 min: A was forgotten, so even an older slot is passed on.
        advanceKeepingLive(Duration.ofSeconds(1), listOf(f1))
        putAccount(f1, addressA, 90)
        val afterWindow = nextAccountChange()
        assertEquals(addressA, afterWindow.address)
        assertEquals(90, afterWindow.slot, "an older slot of A was dropped after the window ended")
    }

    // ---------- Q-102-4: a renewal moves the end of the window ----------

    @Test
    fun `Q-102-4 a newer change renews the address and moves the end of its window`() {
        startLive(listOf(f1))

        // t0: A is passed on with slot 100.
        putAccount(f1, addressA, 100)
        assertEquals(100, nextAccountChange().slot)

        // t0 + 6 min: a newer slot renews A, so its window now ends at t0 + 16 min.
        advanceKeepingLive(Duration.ofMinutes(6), listOf(f1))
        putAccount(f1, addressA, 110)
        assertEquals(110, nextAccountChange().slot)

        // t0 + 12 min: inside the renewed window, so an older slot of A is dropped.
        advanceKeepingLive(Duration.ofMinutes(6), listOf(f1))
        putAccount(f1, addressA, 105)
        putAccount(f1, addressB, 200)
        val afterDropped = nextAccountChange()
        assertEquals(addressB, afterDropped.address, "the older slot of A was not dropped inside the renewed window")
        assertEquals(200, afterDropped.slot)

        // t0 + 16 min: the renewed window ended, so even an older slot is passed on.
        advanceKeepingLive(Duration.ofMinutes(4), listOf(f1))
        putAccount(f1, addressA, 105)
        val afterWindow = nextAccountChange()
        assertEquals(addressA, afterWindow.address)
        assertEquals(105, afterWindow.slot)
    }

    // ---------- Q-102-5: only the addresses of about the last 11 minutes stay ----------

    @Test
    fun `Q-102-5 the pool remembers only the addresses of the last 11 minutes`() {
        val pool = startLive(listOf(f1))

        putAccount(f1, addressA, 100)
        assertEquals(100, nextAccountChange().slot)
        putAccount(f1, addressB, 100)
        assertEquals(100, nextAccountChange().slot)
        advanceKeepingLive(Duration.ofMinutes(6), listOf(f1))
        putAccount(f1, addressC, 100)
        assertEquals(100, nextAccountChange().slot)
        waitFor("three remembered addresses") { pool.rememberedAddressCount == 3 }

        // t0 + 11 min: A and B were forgotten, C is still inside its window. No change arrives; only the clock moves.
        advanceKeepingLive(Duration.ofMinutes(5), listOf(f1))
        waitFor("only C is remembered, but the pool remembers ${pool.rememberedAddressCount}") {
            pool.rememberedAddressCount == 1
        }
    }

    // ---------- Q-102-6: the removal starts no thread of its own ----------

    @Test
    fun `Q-102-6 the removal starts no thread of its own`() {
        val pool = startLive(listOf(f1))
        val threadsBefore = poolThreads()

        putAccount(f1, addressA, 100)
        assertEquals(100, nextAccountChange().slot)
        putAccount(f1, addressB, 100)
        assertEquals(100, nextAccountChange().slot)
        advanceKeepingLive(Duration.ofMinutes(6), listOf(f1))
        putAccount(f1, addressC, 100)
        assertEquals(100, nextAccountChange().slot)
        waitFor("three remembered addresses") { pool.rememberedAddressCount == 3 }

        // The removal runs during the next minutes on the existing check thread.
        advanceKeepingLive(Duration.ofMinutes(5), listOf(f1))
        waitFor("only C is remembered, but the pool remembers ${pool.rememberedAddressCount}") {
            pool.rememberedAddressCount == 1
        }

        assertEquals(threadsBefore, poolThreads(), "the merge window removal started a thread of its own")
    }

    // ---------- Q-102-7: the listener is never called while the pool's lock is held ----------

    @Test
    fun `Q-102-7 the listener is never called while the pool's lock is held`() {
        val executor = Executors.newVirtualThreadPerTaskExecutor()
        val statusAnsweredInsideListener = AtomicBoolean(false)
        val listener: (StreamEvent) -> Unit = { event ->
            if (event is StreamEvent.AccountChanged) {
                // status(now) takes the pool's lock. It can only answer inside the listener call when the listener is
                // called without that lock held (architecture.md 4.7 rule 8).
                val future = executor.submit<Unit> { pool!!.status(clock.instant()) }
                statusAnsweredInsideListener.set(runCatching { future.get(5, TimeUnit.SECONDS) }.isSuccess)
                events += event
            }
        }
        try {
            val pool = newPool(listOf(f1.forPool), listener)
            pool.start()
            waitFor("the slot subscription of F1") { f1.server.streamSubscriptionCount("slotSubscribe") == 1 }
            sendSlot(f1)
            waitFor("the session of F1 is live") {
                pool.status(clock.instant()).map { it.providerName } == listOf("F1")
            }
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
