package dexagg.solana.rpc.qa060

// QA acceptance tests for SOLANADEXA-60: the pool change stream session of one provider (architecture.md 4.5, 4.6,
// ADR-010, SOLANADEXA-11 AC 8 stream part). Written by QA from the task's criteria. They use only the public API of
// `solana-rpc` (WebSocketStreamSession as StreamSession, StreamListener, events) and the fake RPC server stream.
// The spec `acceptance-tests/tests/rpc-stream/solanadexa-60-stream-session.spec.ts` copies this file into a clean
// clone of the commit under test and runs it there. Every test name starts with its scenario ID.

import dexagg.solana.rpc.AccountFilter
import dexagg.solana.rpc.ProgramSubscription
import dexagg.solana.rpc.StreamClosedReason
import dexagg.solana.rpc.StreamEvent
import dexagg.solana.rpc.StreamSession
import dexagg.solana.rpc.WebSocketStreamSession
import dexagg.testsupport.fakerpc.FakeAccount
import dexagg.testsupport.fakerpc.FakeRpcServer
import dexagg.testsupport.fakerpc.StreamMode
import java.math.BigInteger
import java.net.URI
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Qa060StreamSessionIntegrationTest {
    private val toClose = mutableListOf<AutoCloseable>()

    @AfterTest
    fun closeAll() {
        toClose.reversed().forEach { runCatching { it.close() } }
    }

    // ---------- helpers ----------

    private class MovingClock(
        var now: Instant,
    ) : Clock() {
        override fun getZone() = ZoneOffset.UTC

        override fun withZone(zone: java.time.ZoneId?) = this

        override fun instant(): Instant = now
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

    private val programA = key(1)
    private val programB = key(2)
    private val start = Instant.parse("2026-01-01T00:00:00Z")
    private val limit = Duration.ofSeconds(2)

    private fun server(): FakeRpcServer = FakeRpcServer.start().also { toClose += AutoCloseable { it.stop() } }

    private class Run(
        val session: StreamSession,
        val events: CopyOnWriteArrayList<StreamEvent>,
    )

    private fun open(
        server: FakeRpcServer,
        clock: Clock,
        subscriptions: List<ProgramSubscription> = listOf(ProgramSubscription(programA), ProgramSubscription(programB)),
        url: URI = server.wsUrl,
    ): Run {
        val session = WebSocketStreamSession("qa-provider", url, clock, limit)
        toClose += session
        val events = CopyOnWriteArrayList<StreamEvent>()
        session.open(subscriptions) { events.add(it) }
        return Run(session, events)
    }

    private fun waitFor(
        what: String,
        condition: () -> Boolean,
    ) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        while (!condition()) {
            check(System.nanoTime() < end) { "Timeout waiting for: $what" }
            Thread.sleep(10)
        }
    }

    private fun Run.slots() = events.filterIsInstance<StreamEvent.Slot>()

    private fun Run.closed() = events.filterIsInstance<StreamEvent.Closed>()

    private fun Run.subscribed() = events.filterIsInstance<StreamEvent.Subscribed>().map { it.target }

    private fun Run.waitSubscribed(count: Int) = waitFor("$count confirmations") { subscribed().size >= count }

    private var nextSlot = 1_000L

    /** Sets a new slot and waits until the session has received it. */
    private fun Run.sendSlot(server: FakeRpcServer) {
        val before = slots().size
        nextSlot += 1
        server.slot = nextSlot
        waitFor("slot $nextSlot") { slots().size > before }
    }

    // ---------- scenarios ----------

    @Test
    fun `Q-060-1 live while slots come, not live when silent longer than the limit`() {
        val server = server()
        val clock = MovingClock(start)
        val run = open(server, clock)
        run.waitSubscribed(3)
        assertFalse(run.session.isLive(clock.instant()), "no slot yet")
        run.sendSlot(server)
        assertTrue(run.session.isLive(clock.instant()))
        clock.now = start.plusSeconds(1)
        assertTrue(run.session.isLive(clock.instant()))
        run.sendSlot(server)
        clock.now = start.plusSeconds(2)
        assertTrue(run.session.isLive(clock.instant()), "1 s after the last slot")
        clock.now = start.plusSeconds(3)
        assertTrue(run.session.isLive(clock.instant()), "silent exactly the limit: at most the limit is still live")
        clock.now = start.plusSeconds(3).plusMillis(1)
        assertFalse(run.session.isLive(clock.instant()), "silent longer than the limit")
    }

    @Test
    fun `Q-060-2 a put account reaches the listener as AccountChanged with slot and data`() {
        val server = server()
        val clock = MovingClock(start)
        val run = open(server, clock)
        run.waitSubscribed(3)
        server.slot = 4_242
        val address = key(50)
        val data = ByteArray(40) { (it * 3 + 1).toByte() }
        server.putAccount(FakeAccount(address, programA, 777L, false, data))
        waitFor("account event") { run.events.any { it is StreamEvent.AccountChanged } }
        val changed = run.events.filterIsInstance<StreamEvent.AccountChanged>().single()
        assertEquals("qa-provider", changed.providerName)
        assertEquals(programA, changed.programId)
        assertEquals(address, changed.address)
        assertEquals(4_242L, changed.slot)
        assertEquals(programA, changed.account.owner)
        assertEquals(777L, changed.account.lamports)
        assertFalse(changed.account.executable)
        assertTrue(data.contentEquals(changed.account.data))
        assertEquals(start, changed.receivedAt)
    }

    @Test
    fun `Q-060-3 CLOSED on the fake server gives Closed once`() {
        val server = server()
        val clock = MovingClock(start)
        val run = open(server, clock)
        run.waitSubscribed(3)
        run.sendSlot(server)
        server.streamMode = StreamMode.CLOSED
        waitFor("Closed") { run.closed().isNotEmpty() }
        Thread.sleep(500) // only to give a second Closed time to show up wrongly
        assertEquals(1, run.closed().size)
        assertEquals("qa-provider", run.closed().single().providerName)
        assertEquals(StreamClosedReason.SERVER_CLOSED, run.closed().single().reason)
        assertTrue(run.events.last() is StreamEvent.Closed, "nothing comes after Closed")
        assertFalse(run.session.isLive(clock.instant()))
    }

    @Test
    fun `Q-060-4 a connection that cannot be opened gives Closed once`() {
        val server = server()
        val clock = MovingClock(start)
        server.streamMode = StreamMode.CLOSED // new connections are refused at the handshake
        val run = open(server, clock)
        waitFor("Closed") { run.closed().isNotEmpty() }
        Thread.sleep(500)
        assertEquals(1, run.closed().size)
        assertEquals(StreamClosedReason.REFUSED, run.closed().single().reason)
        assertFalse(run.session.isLive(clock.instant()))
        assertNull(run.session.liveSince)
        assertFalse(
            run
                .closed()
                .single()
                .detail
                .orEmpty()
                .contains("127.0.0.1"),
            "no ws-url in the reason",
        )
    }

    @Test
    fun `Q-060-5 a stopped server gives Closed once`() {
        val server = server()
        val url = server.wsUrl
        server.stop()
        val run = open(server, MovingClock(start), url = url)
        waitFor("Closed") { run.closed().isNotEmpty() }
        Thread.sleep(300)
        assertEquals(1, run.closed().size)
        assertEquals(StreamClosedReason.REFUSED, run.closed().single().reason)
    }

    @Test
    fun `Q-060-6 one subscription per program and one slot subscription, each confirmed`() {
        val server = server()
        val run = open(server, MovingClock(start))
        run.waitSubscribed(3)
        assertEquals(setOf(programA, programB, "slot"), run.subscribed().toSet())
        assertEquals(3, run.subscribed().size)
        assertEquals(2, server.streamSubscriptionCount("programSubscribe"))
        assertEquals(1, server.streamSubscriptionCount("slotSubscribe"))
        assertEquals(1, server.streamConnectionCount())
    }

    @Test
    fun `Q-060-7 liveSince is null before live and is the time it became live`() {
        val server = server()
        val clock = MovingClock(start)
        val run = open(server, clock)
        run.waitSubscribed(3)
        assertNull(run.session.liveSince)
        clock.now = start.plusSeconds(5)
        run.sendSlot(server)
        assertTrue(run.session.isLive(clock.instant()))
        assertEquals(start.plusSeconds(5), run.session.liveSince)
        assertEquals(start.plusSeconds(5), run.slots().last().receivedAt)
        assertEquals("qa-provider", run.slots().last().providerName)
        assertEquals(nextSlot, run.slots().last().slot)
    }

    @Test
    fun `Q-060-8 a session that stopped being live does not become live again`() {
        val server = server()
        val clock = MovingClock(start)
        val run = open(server, clock)
        run.waitSubscribed(3)
        run.sendSlot(server)
        assertTrue(run.session.isLive(clock.instant()))
        clock.now = start.plusSeconds(10)
        assertFalse(run.session.isLive(clock.instant()))
        run.sendSlot(server)
        assertFalse(run.session.isLive(clock.instant()), "a new slot does not revive it")
        assertNotNull(run.session.liveSince)
    }

    @Test
    fun `Q-060-9 close ends the session with one Closed and it is not live`() {
        val server = server()
        val clock = MovingClock(start)
        val run = open(server, clock)
        run.waitSubscribed(3)
        run.sendSlot(server)
        run.session.close()
        run.session.close()
        waitFor("Closed") { run.closed().isNotEmpty() }
        Thread.sleep(300)
        assertEquals(1, run.closed().size)
        assertFalse(run.session.isLive(clock.instant()))
        waitFor("fake sees the connection end") { server.streamConnectionCount() == 0 }
    }

    @Test
    fun `Q-060-10 a session is not live while a subscription is not confirmed`() {
        val server = server()
        val clock = MovingClock(start)
        val run = open(server, clock, subscriptions = listOf(ProgramSubscription(programA), ProgramSubscription("not-an-address")))
        waitFor("slot confirmation") { "slot" in run.subscribed() }
        run.sendSlot(server)
        assertFalse(run.session.isLive(clock.instant()))
        assertNull(run.session.liveSince)
    }

    @Test
    fun `Q-060-11 filters are sent, accounts of other size or program are not delivered`() {
        val server = server()
        val clock = MovingClock(start)
        val run = open(server, clock, subscriptions = listOf(ProgramSubscription(programA, listOf(AccountFilter.DataSize(10)))))
        run.waitSubscribed(2)
        server.putAccount(FakeAccount(key(60), programA, 1, false, ByteArray(11)))
        server.putAccount(FakeAccount(key(61), programB, 1, false, ByteArray(10)))
        val good = key(62)
        server.putAccount(FakeAccount(good, programA, 1, false, ByteArray(10)))
        waitFor("matching account") { run.events.any { it is StreamEvent.AccountChanged } }
        val changed = run.events.filterIsInstance<StreamEvent.AccountChanged>()
        assertEquals(listOf(good), changed.map { it.address })
    }

    @Test
    fun `Q-060-12 events keep the order received and the clock gives received times`() {
        val server = server()
        val clock = MovingClock(start)
        val run = open(server, clock)
        run.waitSubscribed(3)
        clock.now = start.plusSeconds(7)
        val a = key(70)
        server.putAccount(FakeAccount(a, programA, 1, false, ByteArray(3)))
        waitFor("account") { run.events.any { it is StreamEvent.AccountChanged } }
        clock.now = start.plusSeconds(9)
        run.sendSlot(server)
        val changed = run.events.filterIsInstance<StreamEvent.AccountChanged>().single()
        assertEquals(start.plusSeconds(7), changed.receivedAt)
        assertEquals(start.plusSeconds(9), run.slots().last().receivedAt)
        assertTrue(run.events.indexOf(changed) > run.events.indexOfFirst { it is StreamEvent.Subscribed })
    }
}
