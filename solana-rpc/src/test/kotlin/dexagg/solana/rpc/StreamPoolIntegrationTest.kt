package dexagg.solana.rpc

import ch.qos.logback.classic.Level
import dexagg.testsupport.fakerpc.FakeAccount
import dexagg.testsupport.fakerpc.FakeRpcServer
import dexagg.testsupport.fakerpc.StreamMode
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/** Integration tests of [StreamPool] with the fake stream (architecture.md 4.7, PD-21). SOLANADEXA-61. */
class StreamPoolIntegrationTest {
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
    private val silenceLimit = Duration.ofSeconds(2)
    private val probeInterval = Duration.ofSeconds(5)
    private val program = address(1)
    private val accountAddress = address(9)
    private val accountData = ByteArray(8) { (it + 1).toByte() }
    private val subscriptions = listOf(ProgramSubscription(program, listOf(AccountFilter.DataSize(8))))
    private val events = LinkedBlockingQueue<StreamEvent>()
    private val nextSlot = AtomicLong(1_000)

    private val f1 = FakeProvider("F1", RpcProviderKind.FREE, FakeRpcServer.start())
    private val f2 = FakeProvider("F2", RpcProviderKind.FREE, FakeRpcServer.start())
    private val f3 = FakeProvider("F3", RpcProviderKind.FREE, FakeRpcServer.start())
    private val paid = FakeProvider("P", RpcProviderKind.PAID, FakeRpcServer.start())
    private val servers = listOf(f1, f2, f3, paid)

    private var pool: StreamPool? = null

    @AfterTest
    fun tearDown() {
        pool?.close()
        servers.forEach { runCatching { it.server.stop() } }
    }

    // ---- helpers

    private fun newPool(
        providers: List<FakeProvider> = listOf(f1, f2),
        programs: List<ProgramSubscription> = subscriptions,
    ): StreamPool =
        StreamPool(
            providers.map { it.forPool },
            programs,
            { event: StreamEvent -> events += event },
            clock,
            probeInterval,
            silenceLimit,
        ).also { pool = it }

    private fun ticksOn(vararg providers: FakeProvider) = providers.forEach { it.server.setSlotTicks(SLOT_TICK_MILLIS) }

    private fun liveNames(): List<String> = pool!!.status(clock.instant()).map { it.providerName }

    private fun await(
        what: String,
        condition: () -> Boolean,
    ) {
        val limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        while (!condition()) {
            if (System.nanoTime() > limit) fail("Did not happen in time: $what")
            Thread.onSpinWait()
        }
    }

    private fun awaitLive(vararg names: String) = await("sessions live: ${names.toList()}") { liveNames().containsAll(names.toList()) }

    /**
     * Moves the clock forward in small steps, each one shorter than the silence limit, so that only the sessions
     * that are meant to be lost stop being live. After each step it sends one slot to every [keepLive] provider and
     * waits until its session saw it. No fixed sleep is used.
     */
    private fun advanceClock(
        by: Duration,
        keepLive: List<FakeProvider> = emptyList(),
    ) {
        val step = silenceLimit.dividedBy(2)
        var moved = Duration.ZERO
        while (moved < by) {
            val chunk = minOf(step, by - moved)
            clock.advance(chunk)
            moved += chunk
            if (keepLive.isEmpty()) continue
            val now = clock.instant()
            keepLive.forEach { it.server.slot = nextSlot.getAndIncrement() }
            await("the sessions that must stay live received a slot at $now") {
                val live = pool!!.status(now)
                keepLive.all { provider -> live.any { it.providerName == provider.name && it.lastSlotAt == now } }
            }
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
        events.poll(10, TimeUnit.SECONDS) as? StreamEvent.AccountChanged
            ?: fail("No account change came within 10 seconds")

    private fun lostLines(
        logs: LogCapture,
        providerName: String,
    ): List<String> = logs.texts.filter { it.contains("'$providerName'") && it.contains("lost") }

    /** The INFO lines of rule 7 that say the paid session of [providerName] opened. */
    private fun paidOpenedLines(
        logs: LogCapture,
        providerName: String = "P",
    ): Int = logs.texts.count { it.contains("'$providerName'") && it.contains("paid stream session is opened") }

    // ---- product behaviour

    @Test
    fun `F-11 AC 10 the free sessions live, the paid session only while no free session is live`() {
        ticksOn(f1, f2, paid)
        val pool = newPool(providers = listOf(f1, f2, paid))
        LogCapture.of(StreamPool::class.java).use { logs ->
            pool.start()
            awaitLive("F1", "F2")
            // The paid session opens at start, while no free session is live yet (architecture.md 4.7 rule 3,
            // PD-41). Its close never waits (4.5), so the fake still counts its connection for a short time
            // after the product closed it. Wait for the count with the test's time limit; never check it once
            // (technical-standards.md 8, "Closed connections in stream tests").
            await("the paid connection is closed") { paid.server.streamConnectionCount() == 0 }
            assertTrue(liveNames().none { it == "P" })

            // The pool does not open the paid session again while F1 and F2 stay live: neither the fake's
            // connection count nor the INFO line of rule 7 changes when the clock moves by the probe interval.
            await("the paid session opened line at start") { paidOpenedLines(logs) >= 1 }
            val paidOpenedBefore = paidOpenedLines(logs)
            advanceClock(probeInterval, keepLive = listOf(f1, f2))
            assertEquals(0, paid.server.streamConnectionCount(), "the paid session was opened again while free sessions are live")
            assertEquals(
                paidOpenedBefore,
                paidOpenedLines(logs),
                "a new paid session was opened while free sessions are live: ${logs.texts}",
            )

            // Both free streams close: the paid session opens and becomes live.
            f1.server.streamMode = StreamMode.CLOSED
            f2.server.streamMode = StreamMode.CLOSED
            await("the paid session is live") { liveNames() == listOf("P") }
            assertEquals(1, paid.server.streamConnectionCount())

            // F1 works again: after the probe interval it is live and the paid connection is closed.
            f1.server.streamMode = StreamMode.UP
            advanceClock(probeInterval, keepLive = listOf(paid))
            awaitLive("F1")
            await("the paid connection is closed") { paid.server.streamConnectionCount() == 0 }
            assertTrue(liveNames().none { it == "P" })

            // All three close: no live session is left.
            f1.server.streamMode = StreamMode.CLOSED
            paid.server.streamMode = StreamMode.CLOSED
            await("no live session") { pool.status(clock.instant()).isEmpty() }
        }
    }

    /**
     * SOLANADEXA-11 AC 10, the start case (PD-41): at each start the paid stream is used until the first free
     * stream is live. The pool opens the paid session together with the starting free sessions, uses it while no
     * free session is live, and closes it as soon as the first free session is live (architecture.md 4.7 rule 3).
     *
     * This test does not depend on timing: F1 and F2 cannot become live before the test sends their first slot
     * (4.6), so the paid session surely connects and becomes live first. The fake sends the answer to a
     * subscription before any notification of it on the same connection (4.4), so the slot that the test sends to
     * F1 reaches it after its confirmations.
     */
    @Test
    fun `F-11 AC 10 (PD-41) at start the paid session runs with the free sessions and closes when the first is live`() {
        // Only P has slot ticks: F1 and F2 confirm their subscriptions but send no slot, so they cannot become
        // live until the test sends one (architecture.md 4.6).
        ticksOn(paid)
        val pool = newPool(providers = listOf(f1, f2, paid))
        LogCapture.of(StreamPool::class.java).use { logs ->
            pool.start()

            // P is live while F1 and F2 keep their connections open, each with its two subscriptions confirmed.
            await("P is live and F1 and F2 confirmed their subscriptions") {
                liveNames() == listOf("P") &&
                    listOf(f1, f2).all {
                        it.server.streamSubscriptionCount("slotSubscribe") == 1 &&
                            it.server.streamSubscriptionCount("programSubscribe") == 1
                    }
            }
            assertEquals(listOf("P"), liveNames())

            // The paid session was opened together with the starting free sessions, not because of a loss: both
            // free sessions have an open connection, and the one INFO line of rule 7 is there with no lost line.
            listOf(f1, f2).forEach {
                assertEquals(1, it.server.streamConnectionCount(), "the starting free session of ${it.name} is not open")
            }
            await("the paid session opened line at start") { paidOpenedLines(logs) == 1 }
            assertTrue(logs.texts.none { it.contains("lost") }, "a lost line came before any free session was live: ${logs.texts}")

            // The paid stream is used: an account change from P reaches the listener.
            putAccount(paid, 200)
            val change = nextAccountChange()
            assertEquals(accountAddress, change.address)
            assertEquals("P", change.providerName)

            // The first slot on F1 makes it live, so the paid session is closed. F2 is still not live, and the
            // first live free session is enough.
            f1.server.slot = nextSlot.getAndIncrement()
            await("the paid connection is closed") { paid.server.streamConnectionCount() == 0 }
            await("only F1 is live") { liveNames() == listOf("F1") }
            await("the paid session closed line") {
                logs.texts.count { it.contains("'P'") && it.contains("paid stream session is closed") } == 1
            }

            // F2 is live too; after the probe interval the paid session stays closed and no second one opens.
            f2.server.slot = nextSlot.getAndIncrement()
            advanceClock(probeInterval, keepLive = listOf(f1, f2))
            assertEquals(0, paid.server.streamConnectionCount(), "the paid connection came back while free sessions are live")
            assertEquals(1, paidOpenedLines(logs), "a second paid session was opened: ${logs.texts}")
        }
    }

    @Test
    fun `PD-21 never more than two free sessions and a third takes the place of a lost one`() {
        ticksOn(f1, f2, f3)
        val pool = newPool(providers = listOf(f1, f2, f3))
        pool.start()
        awaitLive("F1", "F2")
        assertEquals(0, f3.server.streamConnectionCount(), "the third free provider has a connection while two are live")

        f1.server.streamMode = StreamMode.CLOSED
        await("F3 takes F1's place") { liveNames().toSet() == setOf("F2", "F3") }
        assertEquals(0, f1.server.streamConnectionCount())

        val freeConnections = f1.server.streamConnectionCount() + f2.server.streamConnectionCount() + f3.server.streamConnectionCount()
        assertEquals(2, freeConnections, "more than two free sessions are open")
    }

    // ---- merging

    @Test
    fun `a change sent by both sessions reaches the listener once and an older slot is dropped`() {
        val pool = newPool()
        pool.start()
        await("both sessions have their subscriptions") {
            f1.server.streamSubscriptionCount("slotSubscribe") == 1 && f2.server.streamSubscriptionCount("slotSubscribe") == 1
        }
        // One slot per session makes them live; the clock does not move, so they stay live.
        f1.server.slot = 1_000
        f2.server.slot = 1_000
        awaitLive("F1", "F2")

        putAccount(f1, 100)
        assertEquals(100, nextAccountChange().slot)

        // The same slot from the other session, then an older one: both are dropped.
        putAccount(f2, 100)
        putAccount(f2, 90)
        // A newer slot on the same session is passed on, after the two dropped ones.
        putAccount(f2, 110)
        assertEquals(110, nextAccountChange().slot)

        assertTrue(events.isEmpty(), "an older or repeated change reached the listener: ${events.toList()}")
    }

    // ---- a session that never becomes live

    @Test
    fun `a silent session is lost after the silence limit and the next free provider takes its place`() {
        f1.server.streamMode = StreamMode.SILENT
        ticksOn(f2, f3)
        val pool = newPool(providers = listOf(f1, f2, f3))
        pool.start()
        await("F2 is live and F1 has an open connection") {
            liveNames() == listOf("F2") && f1.server.streamConnectionCount() == 1
        }

        advanceClock(silenceLimit.plusMillis(300), keepLive = listOf(f2))

        await("F1 is closed and F3 is live") {
            f1.server.streamConnectionCount() == 0 && liveNames().toSet() == setOf("F2", "F3")
        }
        assertTrue(pool.status(clock.instant()).none { it.providerName == "F1" })
    }

    @Test
    fun `a subscription answered with an error is never live and is lost by silence`() {
        ticksOn(f1, f2)
        val programs = subscriptions + ProgramSubscription("not-an-address")
        val pool = newPool(providers = listOf(f1, f2), programs = programs)
        pool.start()
        await("the slot subscription of F1 was confirmed") { f1.server.streamSubscriptionCount("slotSubscribe") == 1 }

        // Slot messages come, so only the missing confirmation keeps the session from being live.
        assertTrue(pool.status(clock.instant()).isEmpty(), "a session with an unanswered subscription is listed as live")

        advanceClock(silenceLimit.plusMillis(300))
        await("both sessions are closed") {
            f1.server.streamConnectionCount() == 0 && f2.server.streamConnectionCount() == 0
        }
        assertTrue(pool.status(clock.instant()).isEmpty())

        // Each provider waits the probe interval before a new try.
        advanceClock(Duration.ofSeconds(2))
        assertEquals(0, f1.server.streamConnectionCount(), "a provider was tried before its wait ended")
        advanceClock(probeInterval)
        await("both providers are tried again") {
            f1.server.streamConnectionCount() == 1 && f2.server.streamConnectionCount() == 1
        }
    }

    // ---- the paid session

    @Test
    fun `a paid session closed by rule 3 is not a loss and opens again at once`() {
        f1.server.streamMode = StreamMode.CLOSED
        f2.server.streamMode = StreamMode.CLOSED
        ticksOn(paid)
        val pool = newPool(providers = listOf(f1, f2, paid))
        pool.start()
        await("the paid session is live") { liveNames() == listOf("P") }

        // F1 works again: it becomes live and the paid session is closed by rule 3.
        f1.server.streamMode = StreamMode.UP
        ticksOn(f1)
        advanceClock(probeInterval, keepLive = listOf(paid))
        awaitLive("F1")
        await("the paid connection is closed") { paid.server.streamConnectionCount() == 0 }
        assertTrue(liveNames().none { it == "P" })

        // F1 is lost right after. The closed paid provider does not wait, so the paid session opens at once.
        val clockWhenClosed = clock.instant()
        f1.server.streamMode = StreamMode.CLOSED
        await("the paid session is opened again") { paid.server.streamConnectionCount() == 1 }
        await("the paid session is live again") { liveNames() == listOf("P") }
        assertEquals(clockWhenClosed, clock.instant(), "the clock moved before the paid session opened again")
    }

    // ---- a session is lost at most once

    @Test
    fun `a session lost by silence is lost once also after its Closed arrives`() {
        ticksOn(f1, f2)
        val created = CopyOnWriteArrayList<RecordingSession>()
        val pool = newPool()
        pool.sessionFactory = { provider ->
            RecordingSession(WebSocketStreamSession(provider.name, provider.wsUrl!!, clock, silenceLimit))
                .also { created += it }
        }
        LogCapture.of(StreamPool::class.java).use { logs ->
            pool.start()
            awaitLive("F1", "F2")
            f1.server.setSlotTicks(null)

            advanceClock(silenceLimit.multipliedBy(3), keepLive = listOf(f2))
            await("F1 is lost once") { lostLines(logs, "F1").size == 1 }

            // The late Closed(CLOSED_BY_CLIENT) of the session that the pool closed must change nothing.
            val lostF1 = created.first { it.providerName == "F1" }
            await("the Closed of the closed session") { lostF1.closedReason == StreamClosedReason.CLOSED_BY_CLIENT }
            assertEquals(1, lostLines(logs, "F1").size, "the late Closed of the closed session started a new loss: ${logs.texts}")

            // The one wait ends after the probe interval, and the line count stays at one.
            f1.server.setSlotTicks(SLOT_TICK_MILLIS)
            advanceClock(probeInterval, keepLive = listOf(f2))
            awaitLive("F1")
            assertEquals(1, lostLines(logs, "F1").size, "a second loss was logged: ${logs.texts}")
        }
    }

    // ---- log lines

    @Test
    fun `the INFO lines of rule 7 name the provider and never the ws-url`() {
        LogCapture.of(StreamPool::class.java).use { logs ->
            f1.server.streamMode = StreamMode.CLOSED
            f2.server.streamMode = StreamMode.CLOSED
            ticksOn(paid)
            val pool = newPool(providers = listOf(f1, f2, paid))
            pool.start()
            await("the paid session is live") { liveNames() == listOf("P") }
            await("the paid session opened line") {
                logs.texts.any { it.contains("'P'") && it.contains("paid stream session is opened") }
            }

            f1.server.streamMode = StreamMode.UP
            ticksOn(f1)
            advanceClock(probeInterval, keepLive = listOf(paid))
            awaitLive("F1")
            await("the paid session closed line") {
                logs.texts.any { it.contains("'P'") && it.contains("paid stream session is closed") }
            }
            await("the F1 live line") { logs.texts.any { it.contains("'F1'") && it.contains("is live") } }

            f1.server.setSlotTicks(null)
            advanceClock(silenceLimit.multipliedBy(3))
            await("the F1 lost line") { lostLines(logs, "F1").isNotEmpty() }

            assertTrue(logs.lines.any { it.level == Level.INFO && it.text.contains("'P'") }, "no paid INFO line: ${logs.texts}")
            assertTrue(logs.texts.none { it.contains("127.0.0.1") }, "a line holds the host: ${logs.texts}")
            assertTrue(logs.texts.none { it.contains("ws://") }, "a line holds the ws-url: ${logs.texts}")
            assertTrue(logs.texts.none { it.contains(f1.server.wsUrl.toString()) }, "a line holds a ws-url: ${logs.texts}")
        }
    }

    // ---- stop

    @Test
    fun `close closes every session and opens no session again`() {
        ticksOn(f1, f2)
        val pool = newPool()
        pool.start()
        awaitLive("F1", "F2")

        pool.close()
        await("every fake stream counts 0 connections") {
            f1.server.streamConnectionCount() == 0 && f2.server.streamConnectionCount() == 0
        }
        assertTrue(pool.status(clock.instant()).isEmpty())

        clock.advance(probeInterval.plusSeconds(1))
        assertEquals(0, f1.server.streamConnectionCount(), "a session opened after close()")
        assertEquals(0, f2.server.streamConnectionCount(), "a session opened after close()")
        assertTrue(pool.status(clock.instant()).isEmpty())
    }

    /** A session that tells the test when its `Closed` came (architecture.md 4.5). */
    private class RecordingSession(
        private val delegate: StreamSession,
    ) : StreamSession {
        @Volatile
        var closedReason: StreamClosedReason? = null

        override val providerName: String get() = delegate.providerName

        override val liveSince: Instant? get() = delegate.liveSince

        override fun isLive(now: Instant): Boolean = delegate.isLive(now)

        override fun close() = delegate.close()

        override fun open(
            subscriptions: List<ProgramSubscription>,
            listener: StreamListener,
        ) {
            delegate.open(subscriptions) { event ->
                if (event is StreamEvent.Closed) closedReason = event.reason
                listener.onEvent(event)
            }
        }
    }

    private companion object {
        const val SLOT_TICK_MILLIS = 25L
    }
}
