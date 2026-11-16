package dexagg.solana.rpc.qa084

// QA acceptance tests for SOLANADEXA-84: close() never waits for the listener (architecture.md 4.5, 4.6, NFR-6).
// Written by QA from the task's acceptance criteria, before reading the implementation. They use only the public API
// of `solana-rpc` (WebSocketStreamSession as StreamSession, StreamListener, events) and the fake RPC server stream.
// The spec `acceptance-tests/tests/rpc-stream/solanadexa-84-close-never-waits.spec.ts` copies this file into a clean
// clone of the commit under test and runs it there. Every test name starts with its scenario ID.
//
// Scenarios (from the task's technical acceptance criteria):
//   Q-084-1  close() during a blocked listener call returns within 2 s, isLive false, Closed once after the call,
//            with no event between the blocked event and Closed.
//   Q-084-2  Reviewer probe: the listener waits for a lock held by the thread that calls close(); close() returns,
//            the lock is let go, the call ends, Closed comes once, no thread stays blocked.
//   Q-084-3  close() called inside the listener: Closed comes after that call returns, never inside it.
//   Q-084-4  several threads call close() at the same time while events arrive: one Closed, nothing after it, no
//            nested call, no blocked thread.
//   Q-084-5  close() returns at once while the server does not answer the handshake (R1-1 of SOLANADEXA-60).
//   Q-084-6  one event at a time, in the order received; a slow listener slows reading (no call starts while one runs).
//   Q-084-7  after close() returns, no new event starts except Closed.
//   Q-084-8  close() before open() returns at once and sends no event (the task's Known Limits).

import dexagg.solana.rpc.ProgramSubscription
import dexagg.solana.rpc.StreamClosedReason
import dexagg.solana.rpc.StreamEvent
import dexagg.solana.rpc.StreamListener
import dexagg.solana.rpc.StreamSession
import dexagg.solana.rpc.WebSocketStreamSession
import dexagg.testsupport.fakerpc.FakeAccount
import dexagg.testsupport.fakerpc.FakeRpcServer
import org.junit.jupiter.api.Timeout
import java.math.BigInteger
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@Timeout(value = 60, unit = TimeUnit.SECONDS)
class Qa084StreamSessionCloseIntegrationTest {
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

        override fun withZone(zone: ZoneId?) = this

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
    private val start = Instant.parse("2026-01-01T00:00:00Z")
    private val limit = Duration.ofSeconds(2)

    private fun server(): FakeRpcServer = FakeRpcServer.start().also { toClose += AutoCloseable { it.stop() } }

    /**
     * A listener that records every event and counts the calls that run at the same time. A call that starts while
     * another one runs sets [nested]. [hook] runs inside the call, after the event is recorded.
     */
    private class Listener(
        private val hook: (StreamEvent) -> Unit = {},
    ) : StreamListener {
        val events = CopyOnWriteArrayList<StreamEvent>()
        private val inCall = AtomicInteger(0)
        val maxInCall = AtomicInteger(0)
        val nested = AtomicBoolean(false)

        override fun onEvent(event: StreamEvent) {
            val running = inCall.incrementAndGet()
            maxInCall.accumulateAndGet(running) { a, b -> maxOf(a, b) }
            if (running > 1) nested.set(true)
            try {
                events.add(event)
                hook(event)
            } finally {
                inCall.decrementAndGet()
            }
        }

        fun closed() = events.filterIsInstance<StreamEvent.Closed>()

        fun slots() = events.filterIsInstance<StreamEvent.Slot>()

        fun subscribed() = events.filterIsInstance<StreamEvent.Subscribed>()
    }

    private fun open(
        server: FakeRpcServer,
        listener: Listener,
        clock: Clock = MovingClock(start),
        url: URI = server.wsUrl,
    ): StreamSession {
        val session = WebSocketStreamSession("qa-provider", url, clock, limit)
        toClose += session
        session.open(listOf(ProgramSubscription(programA)), listener)
        return session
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

    /** Calls [session].close() on another thread and fails when it does not return within [limitMs]. */
    private fun closeWithin(
        session: StreamSession,
        limitMs: Long = 2_000,
    ): Long {
        val done = CountDownLatch(1)
        val thread =
            Thread {
                session.close()
                done.countDown()
            }
        thread.isDaemon = true
        val began = System.nanoTime()
        thread.start()
        val finished = done.await(limitMs, TimeUnit.MILLISECONDS)
        val tookMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began)
        check(finished) { "close() did not return within $limitMs ms" }
        return tookMs
    }

    /** Waits [ms] and fails when [condition] becomes true; used to prove that nothing more comes. */
    private fun assertStaysFalseFor(
        ms: Long,
        what: String,
        condition: () -> Boolean,
    ) {
        val end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ms)
        while (System.nanoTime() < end) {
            check(!condition()) { what }
            Thread.sleep(10)
        }
    }

    private fun assertOneClosedByClient(listener: Listener) {
        assertEquals(1, listener.closed().size, "exactly one Closed")
        assertEquals(StreamClosedReason.CLOSED_BY_CLIENT, listener.closed().single().reason)
        assertTrue(listener.events.last() is StreamEvent.Closed, "Closed is the last event")
        assertFalse(listener.nested.get(), "no listener call started inside another")
        assertEquals(1, listener.maxInCall.get(), "one listener call at a time")
    }

    // ---------- scenarios ----------

    @Test
    fun `Q-084-1 close during a blocked listener call returns within 2 seconds and Closed comes after that call`() {
        val server = server()
        val clock = MovingClock(start)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val callEnded = CountDownLatch(1)
        val listener =
            Listener { event ->
                if (event is StreamEvent.Slot && entered.count > 0) {
                    entered.countDown()
                    release.await(10, TimeUnit.SECONDS)
                    callEnded.countDown()
                }
            }
        val session = open(server, listener, clock)
        waitFor("subscriptions") { listener.subscribed().size >= 2 }

        server.slot = 5_000
        assertTrue(entered.await(10, TimeUnit.SECONDS), "the listener call started")

        val tookMs =
            try {
                closeWithin(session)
            } finally {
                // Let the blocked call end even when close() wrongly waited for it.
                release.countDown()
            }
        assertTrue(tookMs < 2_000, "close() took $tookMs ms while the listener was blocked")
        assertFalse(session.isLive(clock.instant()), "not live after close()")
        assertTrue(listener.closed().isEmpty(), "Closed must wait for the running listener call")

        waitFor("Closed") { listener.closed().isNotEmpty() }
        assertTrue(callEnded.await(5, TimeUnit.SECONDS), "the blocked call ended")
        assertOneClosedByClient(listener)

        val slotIndex = listener.events.indexOfFirst { it is StreamEvent.Slot }
        assertEquals(slotIndex + 1, listener.events.size - 1, "no event between the blocked call and Closed")
    }

    @Test
    fun `Q-084-2 a listener waiting for a lock held by the thread that calls close does not block close`() {
        val server = server()
        val clock = MovingClock(start)
        val lock = java.util.concurrent.locks.ReentrantLock()
        val aboutToLock = CountDownLatch(1)
        val callEnded = CountDownLatch(1)
        val listener =
            Listener { event ->
                if (event is StreamEvent.Slot && aboutToLock.count > 0) {
                    aboutToLock.countDown()
                    lock.lock()
                    try {
                        // The probe: the listener waits for a lock that the closing thread holds.
                    } finally {
                        lock.unlock()
                    }
                    callEnded.countDown()
                }
            }
        val session = open(server, listener, clock)
        waitFor("subscriptions") { listener.subscribed().size >= 2 }

        lock.lock()
        val tookMs =
            try {
                server.slot = 6_000
                assertTrue(aboutToLock.await(10, TimeUnit.SECONDS), "the listener reached the lock")
                closeWithin(session)
            } finally {
                lock.unlock()
            }
        assertTrue(tookMs < 2_000, "close() took $tookMs ms while the listener waited for the lock")
        assertFalse(session.isLive(clock.instant()), "not live after close()")

        waitFor("Closed") { listener.closed().isNotEmpty() }
        assertTrue(callEnded.await(5, TimeUnit.SECONDS), "the listener call ended after the lock was let go")
        assertOneClosedByClient(listener)
    }

    @Test
    fun `Q-084-3 close called inside the listener sends Closed after that call returns`() {
        val server = server()
        val clock = MovingClock(start)
        val closeTookMs = AtomicLong(-1)
        val callEnded = CountDownLatch(1)
        val closedAfterCallEnded = AtomicBoolean(false)
        lateinit var session: StreamSession
        val listener =
            Listener { event ->
                when {
                    event is StreamEvent.Slot && closeTookMs.get() < 0 -> {
                        val began = System.nanoTime()
                        session.close()
                        closeTookMs.set(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began))
                        callEnded.countDown()
                    }
                    event is StreamEvent.Closed -> closedAfterCallEnded.set(callEnded.count == 0L)
                }
            }
        session = open(server, listener, clock)
        waitFor("subscriptions") { listener.subscribed().size >= 2 }

        server.slot = 7_000
        waitFor("Closed") { listener.closed().isNotEmpty() }
        assertTrue(closeTookMs.get() in 0..1_999, "close() inside the listener took ${closeTookMs.get()} ms")
        assertTrue(callEnded.await(5, TimeUnit.SECONDS), "the listener call returned")
        assertTrue(closedAfterCallEnded.get(), "Closed came after the listener call returned, not inside it")
        assertOneClosedByClient(listener)
    }

    @Test
    fun `Q-084-4 several threads close at the same time while events arrive give one Closed and no nested call`() {
        val server = server()
        val clock = MovingClock(start)
        val listener = Listener()
        val session = open(server, listener, clock)
        waitFor("subscriptions") { listener.subscribed().size >= 2 }

        val threads = 8
        val barrier = CyclicBarrier(threads)
        val done = CountDownLatch(threads)
        val errors = CopyOnWriteArrayList<Throwable>()
        repeat(threads) {
            Thread {
                try {
                    barrier.await(10, TimeUnit.SECONDS)
                    session.close()
                } catch (e: Throwable) {
                    errors += e
                } finally {
                    done.countDown()
                }
            }.apply {
                isDaemon = true
                start()
            }
        }
        repeat(5) { server.slot = 8_000L + it }

        assertTrue(done.await(10, TimeUnit.SECONDS), "a close() call stayed blocked")
        assertTrue(errors.isEmpty(), "a close() call failed: $errors")
        waitFor("Closed") { listener.closed().isNotEmpty() }
        assertOneClosedByClient(listener)
        assertEquals(listener.events.size - 1, listener.events.indexOfLast { it is StreamEvent.Closed }, "nothing after Closed")
    }

    @Test
    fun `Q-084-5 close returns at once while the server does not answer the handshake`() {
        ServerSocket(0, 10, InetAddress.getLoopbackAddress()).use { silent ->
            val listener = Listener()
            val session =
                WebSocketStreamSession(
                    "qa-provider",
                    URI("ws://127.0.0.1:${silent.localPort}"),
                    MovingClock(start),
                    limit,
                    connectTimeout = Duration.ofSeconds(30),
                )
            toClose += session
            session.open(listOf(ProgramSubscription(programA)), listener)
            silent.accept() // TCP is up; the WebSocket handshake is never answered

            val tookMs = closeWithin(session)
            assertTrue(tookMs < 2_000, "close() took $tookMs ms while the handshake was not answered")
            waitFor("Closed") { listener.closed().isNotEmpty() }
            assertOneClosedByClient(listener)
            assertStaysFalseFor(300, "a second event came after Closed") { listener.events.size > 1 }
        }
    }

    @Test
    fun `Q-084-6 a slow listener slows reading and events come one at a time in the order received`() {
        val server = server()
        val clock = MovingClock(start)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val listener =
            Listener { event ->
                if (event is StreamEvent.AccountChanged && entered.count > 0) {
                    entered.countDown()
                    release.await(10, TimeUnit.SECONDS)
                }
            }
        open(server, listener, clock)
        waitFor("subscriptions") { listener.subscribed().size >= 2 }

        val addresses = listOf(key(20), key(21), key(22))
        server.putAccount(FakeAccount(addresses[0], programA, 1, false, ByteArray(4)))
        assertTrue(entered.await(10, TimeUnit.SECONDS), "the listener call started")
        server.putAccount(FakeAccount(addresses[1], programA, 1, false, ByteArray(4)))
        server.putAccount(FakeAccount(addresses[2], programA, 1, false, ByteArray(4)))

        // While the first call is blocked, no second call may start, even though more messages arrived.
        assertStaysFalseFor(300, "a second listener call started while the first one was blocked") {
            listener.events.filterIsInstance<StreamEvent.AccountChanged>().size > 1
        }
        release.countDown()

        waitFor("all three accounts") { listener.events.filterIsInstance<StreamEvent.AccountChanged>().size == 3 }
        assertEquals(addresses, listener.events.filterIsInstance<StreamEvent.AccountChanged>().map { it.address })
        assertFalse(listener.nested.get(), "no listener call started inside another")
        assertEquals(1, listener.maxInCall.get(), "one listener call at a time")
    }

    @Test
    fun `Q-084-7 after close returns no new event starts except Closed`() {
        val server = server()
        val clock = MovingClock(start)
        val listener = Listener()
        val session = open(server, listener, clock)
        waitFor("subscriptions") { listener.subscribed().size >= 2 }

        closeWithin(session)
        waitFor("Closed") { listener.closed().isNotEmpty() }
        val sizeAtClosed = listener.events.size

        server.slot = 9_000
        server.putAccount(FakeAccount(key(30), programA, 1, false, ByteArray(4)))
        assertStaysFalseFor(500, "an event came after close() returned") { listener.events.size > sizeAtClosed }
        assertOneClosedByClient(listener)
    }

    @Test
    fun `Q-084-8 close before open returns at once and sends no event`() {
        val listener = Listener()
        val session = WebSocketStreamSession("qa-provider", URI("ws://127.0.0.1:1/"), MovingClock(start), limit)
        toClose += session
        val tookMs = closeWithin(session)
        assertTrue(tookMs < 2_000, "close() before open() took $tookMs ms")
        assertStaysFalseFor(300, "an event came from a session that was never opened") { listener.events.isNotEmpty() }
    }
}
