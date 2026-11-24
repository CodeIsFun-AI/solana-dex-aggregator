package dexagg.solana.rpc.qa113

// QA acceptance tests for SOLANADEXA-113: the start case of SOLANADEXA-11 AC 10 (PD-41), architecture.md 4.7 rule 3:
// "This also holds at each start: the paid stream is used until the first free stream is live." QA wrote the
// scenarios from the task's acceptance criteria before reading the implementation. The tests use only the public API
// of `solana-rpc` (`PoolChangeStream`, `StreamPool`, `StreamProvider`, `LiveStreamSession`, `ProgramSubscription`),
// the fake RPC server stream (architecture.md 4.4), and the `LogCapture` helper that technical standards 8 names for
// log checks.
//
// Scenarios (from the task's acceptance criteria):
//   Q-113-1  F-11 AC 10 start case (PD-41): at start the paid session is opened together with the starting free
//            sessions and is used while no free session is live. `status` lists only P; F1 and F2 each have one open
//            connection with their subscriptions confirmed; the pool logged one INFO "the paid stream session is
//            opened" line for P and no "lost" line; an account change from P reaches the listener.
//   Q-113-2  F-11 AC 10 start case (PD-41): the first free session that becomes live closes the paid session, also
//            while the second free session is still not live. The paid fake counts 0 connections, `status` lists
//            only F1, and the pool logged one INFO "the paid stream session is closed" line for P.
//   Q-113-3  F-11 AC 10 start case (PD-41): once both free sessions are live, the paid session stays closed when the
//            clock moves by the probe interval; the paid fake counts 0 connections and no second "opened" line came.
//
// Time does not move before Q-113-3's last step. F1 and F2 have no slot ticks, so they cannot become live before the
// test sends their first slot (4.6); the paid session surely connects and becomes live first. The fake sends the
// answer to a subscription before any notification of it on the same connection (4.4), so a slot the test sends
// after seeing the subscription count reaches the session after its confirmations.
//
// AC 12 ("automated tests cover ... the stream failover (AC 8 to AC 10)") is checked by the spec: it runs the
// Developer's `StreamPoolIntegrationTest` too and looks for its test that names "AC 10 (PD-41)".

import dexagg.solana.rpc.AccountFilter
import dexagg.solana.rpc.LiveStreamSession
import dexagg.solana.rpc.LogCapture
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
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@Timeout(value = 60, unit = TimeUnit.SECONDS)
class Qa113StreamPoolStartIntegrationTest {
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

    private val start = Instant.parse("2026-11-24T10:00:00Z")
    private val clock = MovedClock(start)
    private val silenceLimit = Duration.ofSeconds(2)
    private val probeInterval = Duration.ofSeconds(5)
    private val program = key(1)
    private val accountAddress = key(9)
    private val accountData = ByteArray(8) { (it + 1).toByte() }
    private val subscriptions = listOf(ProgramSubscription(program, listOf(AccountFilter.DataSize(8))))
    private val events = LinkedBlockingQueue<StreamEvent.AccountChanged>()
    private val nextSlot = AtomicLong(1_000)

    /** One fake provider: its settings name and kind, and its fake server with the stream. */
    private inner class FakeProvider(
        val name: String,
        val kind: RpcProviderKind,
    ) {
        val server: FakeRpcServer =
            FakeRpcServer.start().also { server -> opened += AutoCloseable { server.stop() } }

        val forPool: StreamProvider get() = StreamProvider(name, kind, server.wsUrl)

        fun connections(): Int = server.streamConnectionCount()

        fun subscriptions(method: String): Int = server.streamSubscriptionCount(method)
    }

    private val f1 = FakeProvider("F1", RpcProviderKind.FREE)
    private val f2 = FakeProvider("F2", RpcProviderKind.FREE)
    private val paid = FakeProvider("P", RpcProviderKind.PAID)

    private var pool: StreamPool? = null

    private fun newPool(providers: List<StreamProvider> = listOf(f1.forPool, f2.forPool, paid.forPool)): StreamPool =
        StreamPool(
            providers,
            subscriptions,
            { event -> if (event is StreamEvent.AccountChanged) events += event },
            clock,
            probeInterval,
            silenceLimit,
        ).also {
            pool = it
            opened += it
        }

    private fun live(): List<LiveStreamSession> = pool!!.status(clock.instant())

    private fun liveNames(): Set<String> = live().map { it.providerName }.toSet()

    private fun waitFor(
        what: String,
        condition: () -> Boolean,
    ) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (!condition()) {
            check(System.nanoTime() < end) { "Timeout waiting for: $what" }
            Thread.sleep(5)
        }
    }

    /** Fails when [condition] becomes false within [ms]. Used to prove that nothing happens. */
    private fun staysTrueFor(
        ms: Long,
        what: String,
        condition: () -> Boolean,
    ) {
        val end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ms)
        while (System.nanoTime() < end) {
            check(condition()) { what }
            Thread.sleep(5)
        }
    }

    private fun putAccount(
        provider: FakeProvider,
        slot: Long,
    ) {
        provider.server.slot = slot
        provider.server.putAccount(FakeAccount(accountAddress, program, 1, false, accountData))
    }

    private fun nextAccountChange(): StreamEvent.AccountChanged =
        events.poll(20, TimeUnit.SECONDS) ?: throw AssertionError("No account change came within 20 seconds")

    /** Moves the clock in steps shorter than the silence limit; after each step sends a slot to every [keepLive]. */
    private fun moveClockKeepingLive(
        by: Duration,
        keepLive: List<FakeProvider>,
    ) {
        val step = silenceLimit.dividedBy(4)
        var moved = Duration.ZERO
        while (moved < by) {
            val chunk = minOf(step, by - moved)
            clock.advance(chunk)
            moved += chunk
            val now = clock.instant()
            keepLive.forEach { it.server.slot = nextSlot.getAndIncrement() }
            waitFor("the sessions that must stay live saw a slot at $now") {
                val live = live()
                keepLive.all { provider -> live.any { it.providerName == provider.name && it.lastSlotAt == now } }
            }
        }
    }

    private fun lostLines(logs: LogCapture): List<String> = logs.texts.filter { it.contains("lost") }

    private fun paidOpenedLines(logs: LogCapture): List<String> =
        logs.texts.filter { it.contains("'P'") && it.contains("paid stream session is opened") }

    private fun paidClosedLines(logs: LogCapture): List<String> =
        logs.texts.filter { it.contains("'P'") && it.contains("paid stream session is closed") }

    /** Waits until the pool started, P is live, and F1 and F2 confirmed both of their subscriptions. */
    private fun awaitStart() {
        waitFor("P is live and F1 and F2 confirmed their subscriptions") {
            liveNames() == setOf("P") &&
                listOf(f1, f2).all {
                    it.subscriptions("slotSubscribe") == 1 && it.subscriptions("programSubscribe") == 1
                }
        }
    }

    // ---------- Q-113-1: at start the paid session opens with the free sessions and is used ----------

    @Test
    fun `Q-113-1 F-11 AC 10 (PD-41) at start the paid session runs with the free sessions while no free session is live`() {
        // Only P has slot ticks. F1 and F2 confirm their subscriptions but send no slot, so they cannot become live
        // until the test sends one (architecture.md 4.6). The paid session therefore surely becomes live first.
        paid.server.setSlotTicks(SLOT_TICK_MILLIS)
        val pool = newPool()
        LogCapture.of(StreamPool::class.java).use { logs ->
            pool.start()
            awaitStart()

            // The paid stream is the only live session while the free sessions are still starting.
            assertEquals(setOf("P"), liveNames(), "status does not list only the paid session at start")

            // The paid session was opened together with the starting free sessions: both free sessions have an open
            // connection. It was not opened because of a loss: one INFO "opened" line and no "lost" line (4.7 rule 7).
            assertEquals(1, f1.connections(), "the starting free session of F1 is not open")
            assertEquals(1, f2.connections(), "the starting free session of F2 is not open")
            waitFor("the paid session opened line at start") { paidOpenedLines(logs).size == 1 }
            assertEquals(emptyList(), lostLines(logs), "a lost line came before any free session was live: ${logs.texts}")

            // The paid stream is used: an account change put on P's fake reaches the listener, and it comes from P.
            putAccount(paid, 200)
            val change = nextAccountChange()
            assertEquals(accountAddress, change.address)
            assertEquals(program, change.programId)
            assertEquals("P", change.providerName, "the account change did not come from the paid session")
        }
    }

    // ---------- Q-113-2: the first live free session closes the paid session ----------

    @Test
    fun `Q-113-2 F-11 AC 10 (PD-41) the first free session that is live closes the paid session while F2 is not live`() {
        paid.server.setSlotTicks(SLOT_TICK_MILLIS)
        val pool = newPool()
        LogCapture.of(StreamPool::class.java).use { logs ->
            pool.start()
            awaitStart()

            // One slot on F1 makes it live; F2 has no slot yet, so it is not live.
            f1.server.slot = nextSlot.getAndIncrement()
            waitFor("the paid connection is closed and only F1 is live") {
                paid.connections() == 0 && liveNames() == setOf("F1")
            }
            assertEquals(setOf("F1"), liveNames(), "the paid session is still listed while F1 is live")
            assertEquals(1, f2.connections(), "F2's starting session is not open")
            assertEquals(1, paidOpenedLines(logs).size, "the paid session opened more than once: ${logs.texts}")
            waitFor("the paid session closed line") { paidClosedLines(logs).size == 1 }

            // The clock does not move before Q-113-3's last step.
            assertEquals(start, clock.instant(), "the clock moved before the end of the scenario")
        }
    }

    // ---------- Q-113-3: once both free sessions are live the paid session stays closed ----------

    @Test
    fun `Q-113-3 F-11 AC 10 (PD-41) with both free sessions live the paid session stays closed over a probe interval`() {
        paid.server.setSlotTicks(SLOT_TICK_MILLIS)
        val pool = newPool()
        LogCapture.of(StreamPool::class.java).use { logs ->
            pool.start()
            awaitStart()

            f1.server.slot = nextSlot.getAndIncrement()
            waitFor("the paid connection is closed and only F1 is live") {
                paid.connections() == 0 && liveNames() == setOf("F1")
            }
            f2.server.slot = nextSlot.getAndIncrement()
            waitFor("F1 and F2 are live") { liveNames() == setOf("F1", "F2") }

            // Move the clock by the probe interval and keep both free sessions live.
            moveClockKeepingLive(probeInterval, listOf(f1, f2))

            assertEquals(0, paid.connections(), "the paid connection came back while free sessions are live")
            assertEquals(1, paidOpenedLines(logs).size, "a second paid session was opened: ${logs.texts}")
            staysTrueFor(300, "a second paid session was opened after the clock move: ${logs.texts}") {
                paidOpenedLines(logs).size == 1 && paid.connections() == 0
            }
        }
    }

    private companion object {
        /** A slot tick often enough that the paid session becomes live well within the silence limit. */
        const val SLOT_TICK_MILLIS = 25L
    }
}
