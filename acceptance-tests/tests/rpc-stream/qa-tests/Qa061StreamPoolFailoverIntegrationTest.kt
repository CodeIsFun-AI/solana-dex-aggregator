package dexagg.solana.rpc.qa061

// QA acceptance tests for SOLANADEXA-61: the stream pool with failover to the paid stream (architecture.md 4.7
// rules 1 to 9, PD-21, SOLANADEXA-11 AC 10 stream part). QA wrote the scenarios from the task's acceptance criteria
// before reading the implementation. The tests use only the public API of `solana-rpc` (`PoolChangeStream`,
// `StreamPool`, `StreamProvider`, `LiveStreamSession`, `ProgramSubscription`), the fake RPC server stream
// (architecture.md 4.4), and the `LogCapture` helper that technical standards 8 names for log checks.
//
// Scenarios (from the task's acceptance criteria):
//   Q-061-1  F-11 AC 10: F1 and F2 live -> P has no connection; both CLOSED -> P live; F1 UP -> after the probe
//            interval F1 is live and P's connection is closed; all three CLOSED -> status has no live session.
//   Q-061-2  PD-21: never more than two free sessions at once; with F1, F2, F3 and F1 lost, F3 takes its place.
//   Q-061-3  A change sent by both sessions reaches the listener once; an older slot after a newer one is dropped.
//   Q-061-4  A session opened while its fake stream is SILENT is lost stream-silence-limit after it was opened and
//            is closed; the next free provider takes its place.
//   Q-061-5  A subscription answered with an error is lost the same way while its slot subscription is confirmed
//            and Slot events come; it is closed stream-silence-limit after it opened, its provider waits the probe
//            interval, and status never lists it. This test fails when the pool looks at slots instead of isLive.
//   Q-061-6  The paid session closed by rule 3 is not a loss: when F1 and F2 are lost right after, P opens again at
//            once, without a probe-interval wait (the clock does not move).
//   Q-061-7  A session lost by silence and closed by the pool is lost once: one wait and one INFO line, also after
//            its Closed(CLOSED_BY_CLIENT) arrives.
//   Q-061-8  close(): every fake stream counts 0 connections afterwards, and no session opens again, also when the
//            clock moves past the probe interval.
//   Q-061-9  The INFO lines of rule 7 are there (a session live, a session lost, the paid session opened and
//            closed); each names the provider; none holds a ws-url.
//   Q-061-12 Rule 9: the pool opens no session before start().
//   Q-061-13 Rule 6: status(now) gives name, kind, liveSince, and the last slot time of a live session.
//   Q-061-14 Rule 1: only providers with a ws-url take part, in settings order.
//
// The isLive KDoc criterion (Q-061-10) and the "moved clock, no fixed sleeps" criterion (Q-061-11) are written
// checks; this class itself uses a moved clock and waits for conditions with a time limit.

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
import dexagg.testsupport.fakerpc.StreamMode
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
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@Timeout(value = 60, unit = TimeUnit.SECONDS)
class Qa061StreamPoolFailoverIntegrationTest {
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

    private val start = Instant.parse("2026-11-10T10:00:00Z")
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
    }

    private val f1 = FakeProvider("F1", RpcProviderKind.FREE)
    private val f2 = FakeProvider("F2", RpcProviderKind.FREE)
    private val f3 = FakeProvider("F3", RpcProviderKind.FREE)
    private val paid = FakeProvider("P", RpcProviderKind.PAID)

    private var pool: StreamPool? = null

    private fun newPool(
        providers: List<StreamProvider>,
        programs: List<ProgramSubscription> = subscriptions,
    ): StreamPool =
        StreamPool(
            providers,
            programs,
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

    /** Sends one slot from [provider] once its session sent its `slotSubscribe`. */
    private fun sendSlot(provider: FakeProvider) {
        waitFor("the slot subscription of ${provider.name}") {
            provider.server.streamSubscriptionCount("slotSubscribe") >= 1
        }
        provider.server.slot = nextSlot.getAndIncrement()
    }

    private fun putAccount(
        provider: FakeProvider,
        slot: Long,
    ) {
        provider.server.slot = slot
        provider.server.putAccount(FakeAccount(accountAddress, program, 1, false, accountData))
    }

    /** Moves the clock in steps shorter than the silence limit; optionally sends one slot from each named provider. */
    private fun moveClock(
        by: Duration,
        slotsTo: List<FakeProvider> = emptyList(),
    ) {
        val step = silenceLimit.dividedBy(4)
        var moved = Duration.ZERO
        while (moved < by) {
            val chunk = minOf(step, by - moved)
            clock.advance(chunk)
            moved += chunk
            slotsTo.forEach { it.server.slot = nextSlot.getAndIncrement() }
        }
    }

    /**
     * Moves the clock forward in steps shorter than the silence limit. After each step it sends one slot from every
     * provider in [keepLive] and waits until that session saw it, so only the sessions meant to be lost become stale.
     */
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

    private fun lostLines(
        logs: LogCapture,
        providerName: String,
    ): List<String> = logs.texts.filter { it.contains("'$providerName'") && it.contains("lost") }

    private fun nextAccountChange(): StreamEvent.AccountChanged =
        events.poll(20, TimeUnit.SECONDS) ?: throw AssertionError("No account change came within 20 seconds")

    // ---------- Q-061-1: F-11 AC 10 ----------

    @Test
    fun `Q-061-1 F-11 AC 10 the free streams live and the paid stream only while no free stream is live`() {
        val pool = newPool(listOf(f1.forPool, f2.forPool, paid.forPool))
        pool.start()
        waitFor("F1 and F2 subscribed") {
            f1.server.streamSubscriptionCount("slotSubscribe") == 1 && f2.server.streamSubscriptionCount("slotSubscribe") == 1
        }
        sendSlot(f1)
        sendSlot(f2)
        waitFor("F1 and F2 live") { liveNames() == setOf("F1", "F2") }
        // The paid session opens at start, while no free session is live yet (4.7 rule 3, PD-41). Its close never
        // waits (4.5), so the fake counts its connection for a short time after the product closes it. Wait for
        // the count with a time limit instead of checking it once (technical-standards.md 8).
        waitFor("the paid connection is closed") { paid.connections() == 0 }
        assertTrue(live().none { it.providerName == "P" }, "the paid session is listed while free sessions are live")

        // Both free streams close: the paid session opens and becomes live.
        f1.server.streamMode = StreamMode.CLOSED
        f2.server.streamMode = StreamMode.CLOSED
        waitFor("the paid session is opened") { paid.connections() == 1 }
        sendSlot(paid)
        waitFor("the paid session is live") { liveNames() == setOf("P") }

        // F1 works again: after the probe interval it is live and the paid connection is closed.
        f1.server.streamMode = StreamMode.UP
        moveClockKeepingLive(probeInterval, listOf(paid))
        waitFor("F1 takes its place again") { f1.connections() == 1 }
        sendSlot(f1)
        waitFor("F1 live and the paid session closed") { liveNames() == setOf("F1") && paid.connections() == 0 }

        // All three close: no live session is left.
        paid.server.streamMode = StreamMode.CLOSED
        f1.server.streamMode = StreamMode.CLOSED
        waitFor("no live session") { live().isEmpty() }
    }

    // ---------- Q-061-2: PD-21 ----------

    @Test
    fun `Q-061-2 PD-21 never more than two free sessions and F3 takes the place of a lost F1`() {
        val pool = newPool(listOf(f1.forPool, f2.forPool, f3.forPool))
        pool.start()
        waitFor("F1 and F2 subscribed") {
            f1.server.streamSubscriptionCount("slotSubscribe") == 1 && f2.server.streamSubscriptionCount("slotSubscribe") == 1
        }
        sendSlot(f1)
        sendSlot(f2)
        waitFor("F1 and F2 live") { liveNames() == setOf("F1", "F2") }
        assertEquals(0, f3.connections(), "a third free session is open while two are live")

        f1.server.streamMode = StreamMode.CLOSED
        waitFor("F3 takes F1's place") { f3.connections() == 1 && f1.connections() == 0 }
        sendSlot(f3)
        waitFor("F3 is live and F1 is gone") { liveNames() == setOf("F2", "F3") }

        val freeConnections = f1.connections() + f2.connections() + f3.connections()
        assertEquals(2, freeConnections, "more than two free sessions are open")
    }

    // ---------- Q-061-3: merging ----------

    @Test
    fun `Q-061-3 a change sent by both sessions reaches the listener once and an older slot is dropped`() {
        val pool = newPool(listOf(f1.forPool, f2.forPool))
        pool.start()
        waitFor("F1 and F2 subscribed") {
            f1.server.streamSubscriptionCount("slotSubscribe") == 1 && f2.server.streamSubscriptionCount("slotSubscribe") == 1
        }
        sendSlot(f1)
        sendSlot(f2)
        waitFor("both sessions live") { liveNames() == setOf("F1", "F2") }

        // The first session sends slot 100: the listener gets it.
        putAccount(f1, 100)
        assertEquals(100, nextAccountChange().slot)

        // The same slot from the other session, and an older one: both are dropped.
        putAccount(f2, 100)
        putAccount(f2, 90)
        // A newer slot from the second session is passed on, after the two dropped ones.
        putAccount(f2, 110)
        assertEquals(110, nextAccountChange().slot)

        staysTrueFor(300, "a repeated or older change reached the listener: ${events.toList()}") { events.isEmpty() }
    }

    // ---------- Q-061-4: a silent session ----------

    @Test
    fun `Q-061-4 a silent session is lost after the silence limit and the next free provider takes its place`() {
        f1.server.streamMode = StreamMode.SILENT
        val pool = newPool(listOf(f1.forPool, f2.forPool, f3.forPool))
        pool.start()
        waitFor("F2 subscribed and F1 has an open connection") {
            f2.server.streamSubscriptionCount("slotSubscribe") == 1 && f1.connections() == 1
        }
        sendSlot(f2)
        waitFor("F2 is live") { liveNames() == setOf("F2") }
        assertTrue(live().none { it.providerName == "F1" }, "the silent session is listed as live")

        moveClockKeepingLive(silenceLimit.plusMillis(500), listOf(f2))

        waitFor("F1 is closed and F3 is opened") { f1.connections() == 0 && f3.connections() == 1 }
        sendSlot(f3)
        waitFor("F3 is live next to F2") { liveNames() == setOf("F2", "F3") }
        assertTrue(live().none { it.providerName == "F1" }, "the lost silent session is still listed")
    }

    // ---------- Q-061-5: a subscription answered with an error ----------

    @Test
    fun `Q-061-5 a subscription answered with an error is never live and is lost by silence`() {
        val programs = subscriptions + ProgramSubscription("not-an-address")
        val pool = newPool(listOf(f1.forPool, f2.forPool), programs)
        pool.start()
        waitFor("both slot subscriptions are confirmed") {
            f1.server.streamSubscriptionCount("slotSubscribe") == 1 && f2.server.streamSubscriptionCount("slotSubscribe") == 1
        }
        // Slot messages come, so only the missing program confirmation can keep the sessions from being live.
        f1.server.slot = nextSlot.getAndIncrement()
        f2.server.slot = nextSlot.getAndIncrement()
        staysTrueFor(300, "a session with an unanswered subscription is listed as live") { live().isEmpty() }

        moveClock(silenceLimit.plusMillis(500), listOf(f1, f2))
        waitFor("both sessions are closed") { f1.connections() == 0 && f2.connections() == 0 }
        assertTrue(live().isEmpty(), "a session that was never live is listed")

        // Each provider waits the probe interval before a new try.
        moveClock(probeInterval.dividedBy(2))
        staysTrueFor(300, "a provider was tried before its wait ended") { f1.connections() == 0 && f2.connections() == 0 }
        moveClock(probeInterval.dividedBy(2).plusSeconds(1))
        waitFor("both providers are tried again") { f1.connections() == 1 && f2.connections() == 1 }
        assertTrue(live().isEmpty(), "a retried session with an unanswered subscription is listed")
    }

    // ---------- Q-061-6: the paid session closed by rule 3 ----------

    @Test
    fun `Q-061-6 a paid session closed by rule 3 is not a loss and opens again at once`() {
        f1.server.streamMode = StreamMode.CLOSED
        f2.server.streamMode = StreamMode.CLOSED
        val pool = newPool(listOf(f1.forPool, f2.forPool, paid.forPool))
        pool.start()
        waitFor("the paid session is opened") { paid.connections() == 1 }
        sendSlot(paid)
        waitFor("the paid session is live") { liveNames() == setOf("P") }

        // F1 works again: it becomes live and the paid session is closed by rule 3.
        f1.server.streamMode = StreamMode.UP
        moveClockKeepingLive(probeInterval, listOf(paid))
        waitFor("F1 takes its place") { f1.connections() == 1 }
        sendSlot(f1)
        waitFor("F1 live and the paid session closed") { liveNames() == setOf("F1") && paid.connections() == 0 }

        // F1 and F2 are lost right after: the closed paid provider does not wait, so P opens at once.
        val clockWhenClosed = clock.instant()
        f1.server.streamMode = StreamMode.CLOSED
        waitFor("the paid session is opened again") { paid.connections() == 1 }
        assertEquals(clockWhenClosed, clock.instant(), "the clock moved before the paid session opened again")
        sendSlot(paid)
        waitFor("the paid session is live again") { liveNames() == setOf("P") }
        assertEquals(clockWhenClosed, clock.instant(), "the clock moved before the paid session was live again")
    }

    // ---------- Q-061-7: a session is lost at most once ----------

    @Test
    fun `Q-061-7 a session lost by silence is lost once also after its Closed arrives`() {
        val pool = newPool(listOf(f1.forPool, f2.forPool))
        pool.start()
        waitFor("both subscriptions") {
            f1.server.streamSubscriptionCount("slotSubscribe") == 1 && f2.server.streamSubscriptionCount("slotSubscribe") == 1
        }
        sendSlot(f1)
        sendSlot(f2)
        waitFor("both sessions live") { liveNames() == setOf("F1", "F2") }

        LogCapture.of(StreamPool::class.java).use { logs ->
            // F1 sends no slot on its own any more, so it stops being live; F2 stays live.
            moveClockKeepingLive(silenceLimit.plusSeconds(1), listOf(f2))
            waitFor("F1 is lost once") { lostLines(logs, "F1").size == 1 && f1.connections() == 0 }

            // Its wait is one probe interval. The late Closed(CLOSED_BY_CLIENT) must not start another one.
            moveClockKeepingLive(probeInterval.dividedBy(2), listOf(f2))
            staysTrueFor(300, "F1 was tried again before its one wait ended") { f1.connections() == 0 }
            assertEquals(1, lostLines(logs, "F1").size, "the late Closed of the closed session logged a second loss: ${logs.texts}")

            moveClockKeepingLive(probeInterval.dividedBy(2).plusSeconds(1), listOf(f2))
            waitFor("F1 is tried again after its one wait") { f1.connections() == 1 }
            sendSlot(f1)
            waitFor("F1 is live again") { liveNames() == setOf("F1", "F2") }
            assertEquals(1, lostLines(logs, "F1").size, "a second loss was logged: ${logs.texts}")
        }
    }

    // ---------- Q-061-8: close() ----------

    @Test
    fun `Q-061-8 close closes every session and opens no session again`() {
        val pool = newPool(listOf(f1.forPool, f2.forPool))
        pool.start()
        waitFor("both subscriptions") {
            f1.server.streamSubscriptionCount("slotSubscribe") == 1 && f2.server.streamSubscriptionCount("slotSubscribe") == 1
        }
        sendSlot(f1)
        sendSlot(f2)
        waitFor("both sessions live") { liveNames() == setOf("F1", "F2") }

        pool.close()
        waitFor("every fake stream counts 0 connections") { f1.connections() == 0 && f2.connections() == 0 }
        assertTrue(pool.status(clock.instant()).isEmpty(), "close() left a live session in status")

        clock.advance(probeInterval.plusSeconds(5))
        staysTrueFor(300, "a session opened after close()") { f1.connections() == 0 && f2.connections() == 0 }
        assertTrue(pool.status(clock.instant()).isEmpty(), "a session appeared in status after close()")
    }

    // ---------- Q-061-9: the INFO lines of rule 7 ----------

    @Test
    fun `Q-061-9 the INFO lines of rule 7 name the provider and never the ws-url`() {
        LogCapture.of(StreamPool::class.java).use { logs ->
            f1.server.streamMode = StreamMode.CLOSED
            f2.server.streamMode = StreamMode.CLOSED
            val pool = newPool(listOf(f1.forPool, f2.forPool, paid.forPool))
            pool.start()
            waitFor("the paid session is opened") { paid.connections() == 1 }
            sendSlot(paid)
            waitFor("the paid session is live") { liveNames() == setOf("P") }
            waitFor("the paid opened line") {
                logs.texts.any { it.contains("'P'") && it.contains("paid stream session is opened") }
            }

            f1.server.streamMode = StreamMode.UP
            moveClockKeepingLive(probeInterval, listOf(paid))
            waitFor("F1 takes its place") { f1.connections() == 1 }
            sendSlot(f1)
            waitFor("F1 live and the paid session closed") { liveNames() == setOf("F1") && paid.connections() == 0 }
            waitFor("the paid closed line") {
                logs.texts.any { it.contains("'P'") && it.contains("paid stream session is closed") }
            }
            waitFor("the F1 live line") { logs.texts.any { it.contains("'F1'") && it.contains("is live") } }

            // F1 stops sending slots: it is lost, and the line comes.
            moveClock(silenceLimit.multipliedBy(3))
            waitFor("the F1 lost line") { lostLines(logs, "F1").isNotEmpty() }

            val texts = logs.texts
            assertTrue(texts.any { it.contains("'F1'") && it.contains("is live") }, "no session-live line: $texts")
            assertTrue(texts.any { it.contains("'F1'") && it.contains("lost") }, "no session-lost line: $texts")
            assertTrue(texts.any { it.contains("'P'") && it.contains("paid stream session is opened") }, "no paid-opened line: $texts")
            assertTrue(texts.any { it.contains("'P'") && it.contains("paid stream session is closed") }, "no paid-closed line: $texts")
            assertTrue(texts.none { it.contains("ws://") }, "a line holds a ws-url: $texts")
            assertTrue(texts.none { it.contains("127.0.0.1") }, "a line holds the host: $texts")
            assertTrue(texts.none { it.contains(f1.server.wsUrl.toString()) }, "a line holds a ws-url: $texts")
            assertTrue(texts.none { it.contains(paid.server.wsUrl.toString()) }, "a line holds a ws-url: $texts")
        }
    }

    // ---------- Q-061-12: rule 9, no session before start() ----------

    @Test
    fun `Q-061-12 the pool opens no session before it is started`() {
        val pool = newPool(listOf(f1.forPool, f2.forPool))
        clock.advance(probeInterval.plusSeconds(5))
        staysTrueFor(300, "a session opened before start()") { f1.connections() == 0 && f2.connections() == 0 }
        assertTrue(pool.status(clock.instant()).isEmpty(), "a session is listed before start()")

        pool.start()
        waitFor("both subscriptions after start") {
            f1.server.streamSubscriptionCount("slotSubscribe") == 1 && f2.server.streamSubscriptionCount("slotSubscribe") == 1
        }
        sendSlot(f1)
        sendSlot(f2)
        waitFor("both sessions live after start") { liveNames() == setOf("F1", "F2") }
    }

    // ---------- Q-061-13: rule 6, status(now) ----------

    @Test
    fun `Q-061-13 status gives name, kind, liveSince and the last slot time of a live session`() {
        val pool = newPool(listOf(f1.forPool))
        pool.start()
        waitFor("the slot subscription") { f1.server.streamSubscriptionCount("slotSubscribe") == 1 }
        val slotTime = clock.instant()
        f1.server.slot = nextSlot.getAndIncrement()
        waitFor("F1 is live") { liveNames() == setOf("F1") }

        val entry = live().single()
        assertEquals("F1", entry.providerName)
        assertEquals(RpcProviderKind.FREE, entry.kind)
        assertEquals(slotTime, entry.lastSlotAt, "the last slot received time is missing")
        val liveSince = entry.liveSince
        assertNotNull(liveSince, "liveSince is missing")
        assertTrue(!liveSince.isAfter(entry.lastSlotAt), "liveSince is later than the last slot: $liveSince")
    }

    // ---------- Q-061-14: rule 1, only providers with a ws-url, in settings order ----------

    @Test
    fun `Q-061-14 only providers with a ws-url take part in settings order`() {
        val noStream = StreamProvider("N", RpcProviderKind.FREE, null)
        val pool = newPool(listOf(noStream, f3.forPool, f1.forPool, f2.forPool))
        pool.start()
        waitFor("F3 and F1 subscribed") {
            f3.server.streamSubscriptionCount("slotSubscribe") == 1 && f1.server.streamSubscriptionCount("slotSubscribe") == 1
        }
        sendSlot(f3)
        sendSlot(f1)
        waitFor("F3 and F1 live") { liveNames() == setOf("F3", "F1") }
        assertEquals(0, f2.connections(), "a third free provider got a connection")
        assertTrue(live().none { it.providerName == "N" }, "a provider without a ws-url is listed")
    }
}
