package dexagg.solana.rpc

import dexagg.testsupport.fakerpc.FakeRpcServer
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Integration tests of `close()` (SOLANADEXA-84, architecture.md 4.5): it never waits for the listener, the listener
 * is never called inside another call, and `Closed(CLOSED_BY_CLIENT)` comes once as the last event.
 */
class WebSocketStreamSessionCloseIntegrationTest {
    private val start = Instant.parse("2026-11-03T10:00:00Z")
    private val clock = Clock.fixed(start, ZoneOffset.UTC)
    private val silenceLimit = Duration.ofSeconds(2)
    private val server = FakeRpcServer.start()
    private val sessions = mutableListOf<WebSocketStreamSession>()
    private val program = address(1)

    @AfterTest
    fun tearDown() {
        sessions.forEach { runCatching { it.close() } }
        server.stop()
    }

    private fun session(): WebSocketStreamSession =
        WebSocketStreamSession("close-provider", server.wsUrl, clock, silenceLimit).also { sessions += it }

    private fun await(
        what: String,
        condition: () -> Boolean,
    ) {
        val limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!condition()) {
            if (System.nanoTime() > limit) fail("Did not happen in time: $what")
            Thread.onSpinWait()
        }
    }

    /** A listener that records its calls and can tell when one call starts while another one is still running. */
    private class RecordingListener(
        private val onEventCall: (StreamEvent) -> Unit = {},
    ) : StreamListener {
        val events = CopyOnWriteArrayList<StreamEvent>()
        val nestedCalls = AtomicInteger()
        private val inCall = AtomicBoolean(false)

        override fun onEvent(event: StreamEvent) {
            if (!inCall.compareAndSet(false, true)) nestedCalls.incrementAndGet()
            try {
                events += event
                onEventCall(event)
            } finally {
                inCall.set(false)
            }
        }

        fun closed(): List<StreamEvent.Closed> = events.filterIsInstance<StreamEvent.Closed>()

        fun subscribedCount(): Int = events.count { it is StreamEvent.Subscribed }
    }

    private fun open(
        listener: StreamListener,
        session: WebSocketStreamSession = session(),
    ): WebSocketStreamSession {
        session.open(listOf(ProgramSubscription(program)), listener)
        await("the subscriptions are confirmed") {
            (listener as? RecordingListener)?.subscribedCount() == 2
        }
        return session
    }

    private fun assertOneClosedByClientAsLastEvent(listener: RecordingListener) {
        await("Closed") { listener.closed().isNotEmpty() }
        assertEquals(1, listener.closed().size, "Closed came more than once: ${listener.events}")
        assertEquals(StreamClosedReason.CLOSED_BY_CLIENT, listener.closed().single().reason)
        assertIs<StreamEvent.Closed>(listener.events.last(), "Closed is not the last event: ${listener.events}")
        assertEquals(0, listener.nestedCalls.get(), "a listener call started inside another one: ${listener.events}")
    }

    @Test
    fun `a close during a blocked listener call returns within 2 seconds and Closed comes after that call`() {
        val session = session()
        val callRunning = CountDownLatch(1)
        val releaseCall = CountDownLatch(1)
        val slotCallEnded = AtomicBoolean(false)
        val listener =
            RecordingListener { event ->
                if (event is StreamEvent.Slot) {
                    callRunning.countDown()
                    releaseCall.await(10, TimeUnit.SECONDS)
                    slotCallEnded.set(true)
                }
            }
        open(listener, session)
        server.slot = 10
        assertTrue(callRunning.await(10, TimeUnit.SECONDS), "the listener call did not start")

        val began = System.nanoTime()
        session.close()
        val tookMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began)

        assertTrue(tookMs < 2_000, "close() took $tookMs ms while the listener was blocked")
        assertFalse(session.isLive(clock.instant()), "the session is still live after close()")
        assertEquals(0, listener.closed().size, "Closed came while the listener call was still running")

        releaseCall.countDown()
        assertOneClosedByClientAsLastEvent(listener)
        assertTrue(slotCallEnded.get(), "Closed came before the blocked call ended")
        val events = listener.events.toList()
        val blockedSlot = events.indexOfLast { it is StreamEvent.Slot }
        assertEquals(events.size - 1, blockedSlot + 1, "an event came between the blocked call and Closed: $events")
    }

    @Test
    fun `a listener waiting for a lock held by the thread that calls close does not block close`() {
        val session = session()
        val probeLock = ReentrantLock()
        val callWaitingForLock = CountDownLatch(1)
        val callEnded = CountDownLatch(1)
        val listener =
            RecordingListener { event ->
                if (event is StreamEvent.Slot) {
                    callWaitingForLock.countDown()
                    probeLock.lock()
                    probeLock.unlock()
                    callEnded.countDown()
                }
            }
        open(listener, session)

        probeLock.lock() // this thread holds the lock the listener waits for
        try {
            server.slot = 11
            assertTrue(callWaitingForLock.await(10, TimeUnit.SECONDS), "the listener call did not wait for the lock")

            val began = System.nanoTime()
            session.close()
            val tookMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began)

            assertTrue(tookMs < 2_000, "close() took $tookMs ms while the listener waited for the lock")
            assertFalse(session.isLive(clock.instant()), "the session is still live after close()")
        } finally {
            probeLock.unlock() // the thread lets the lock go
        }

        assertTrue(callEnded.await(10, TimeUnit.SECONDS), "the listener call stayed blocked")
        assertOneClosedByClientAsLastEvent(listener)
    }

    @Test
    fun `close called inside the listener sends Closed after that call returns`() {
        val session = session()
        val closeReturned = CountDownLatch(1)
        val slotCallRunning = AtomicBoolean(false)
        val closedInsideCall = AtomicBoolean(false)
        val closeTook = AtomicLong(-1)
        val listener =
            RecordingListener { event ->
                when {
                    event is StreamEvent.Slot -> {
                        slotCallRunning.set(true)
                        val began = System.nanoTime()
                        session.close()
                        closeTook.set(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began))
                        slotCallRunning.set(false)
                        closeReturned.countDown()
                    }

                    event is StreamEvent.Closed && slotCallRunning.get() -> {
                        closedInsideCall.set(true)
                    }
                }
            }
        open(listener, session)
        server.slot = 12
        assertTrue(closeReturned.await(10, TimeUnit.SECONDS), "close() inside the listener did not return")
        assertTrue(closeTook.get() < 2_000, "close() inside the listener took ${closeTook.get()} ms")

        assertOneClosedByClientAsLastEvent(listener)
        assertFalse(closedInsideCall.get(), "Closed was sent inside the listener call")
    }

    @Test
    fun `several threads close at the same time while events arrive give one Closed and no nested call`() {
        val session = session()
        val listener = RecordingListener()
        open(listener, session)
        server.slot = 20
        await("the first slot") { listener.events.any { it is StreamEvent.Slot } }

        val closerCount = 5
        val startTogether = CyclicBarrier(closerCount)
        val allReturned = CountDownLatch(closerCount)
        val slowCloses = AtomicInteger()
        val closers =
            (1..closerCount).map {
                thread {
                    startTogether.await(10, TimeUnit.SECONDS)
                    val began = System.nanoTime()
                    session.close()
                    if (TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began) >= 2_000) slowCloses.incrementAndGet()
                    allReturned.countDown()
                }
            }
        // Events arrive while the threads call close().
        server.slot = 21
        server.slot = 22

        assertTrue(allReturned.await(10, TimeUnit.SECONDS), "a thread stayed blocked in close()")
        closers.forEach { it.join(10_000) }
        assertEquals(0, slowCloses.get(), "close() waited for the listener")

        assertOneClosedByClientAsLastEvent(listener)
        val eventsAfterClosed = listener.events.toList().takeLastWhile { it !is StreamEvent.Closed }
        assertTrue(
            listener.events.count { it is StreamEvent.Closed } == 1 && eventsAfterClosed.isEmpty(),
            "an event came after Closed: ${listener.events}",
        )
        assertFalse(session.isLive(clock.instant()), "the session is still live after close()")
    }
}
