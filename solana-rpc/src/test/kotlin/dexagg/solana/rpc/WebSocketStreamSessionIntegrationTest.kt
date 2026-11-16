package dexagg.solana.rpc

import ch.qos.logback.classic.Level
import dexagg.testsupport.fakerpc.FakeAccount
import dexagg.testsupport.fakerpc.FakeRpcServer
import dexagg.testsupport.fakerpc.StreamMode
import java.lang.reflect.Proxy
import java.net.URI
import java.net.http.WebSocket
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/** A clock the test moves by hand. */
internal class MovableClock(
    start: Instant,
) : Clock() {
    @Volatile
    var now: Instant = start

    override fun getZone(): ZoneId = ZoneId.of("UTC")

    override fun withZone(zone: ZoneId?): Clock = this

    override fun instant(): Instant = now

    fun advance(by: Duration) {
        now = now.plus(by)
    }
}

/** Integration tests of [WebSocketStreamSession] with the fake stream (SOLANADEXA-57). SOLANADEXA-60. */
class WebSocketStreamSessionIntegrationTest {
    private val start = Instant.parse("2026-11-03T10:00:00Z")
    private val clock = MovableClock(start)
    private val silenceLimit = Duration.ofSeconds(2)
    private val server = FakeRpcServer.start()
    private val events = LinkedBlockingQueue<StreamEvent>()
    private val sessions = mutableListOf<WebSocketStreamSession>()
    private val program = address(1)
    private val otherProgram = address(2)

    @AfterTest
    fun tearDown() {
        sessions.forEach { it.close() }
        server.stop()
    }

    private fun session(url: URI = server.wsUrl): WebSocketStreamSession =
        WebSocketStreamSession("test-provider", url, clock, silenceLimit).also { sessions += it }

    private fun next(): StreamEvent = events.poll(10, TimeUnit.SECONDS) ?: fail("No event came within 10 seconds")

    private fun awaitCondition(
        what: String,
        condition: () -> Boolean,
    ) {
        val limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!condition()) {
            if (System.nanoTime() > limit) fail("Did not happen in time: $what")
            Thread.onSpinWait()
        }
    }

    private fun openAndConfirm(
        session: WebSocketStreamSession,
        subscriptions: List<ProgramSubscription> = listOf(ProgramSubscription(program, listOf(AccountFilter.DataSize(8)))),
    ) {
        session.open(subscriptions, events::add)
        repeat(subscriptions.size + 1) { assertIs<StreamEvent.Subscribed>(next()) }
    }

    @Test
    fun `sends one programSubscribe per program and one slotSubscribe and gives Subscribed for each`() {
        val session = session()
        session.open(listOf(ProgramSubscription(program), ProgramSubscription(otherProgram)), events::add)
        val targets = List(3) { assertIs<StreamEvent.Subscribed>(next()).target }
        assertEquals(setOf(program, otherProgram, "slot"), targets.toSet())
        assertEquals(2, server.streamSubscriptionCount("programSubscribe"))
        assertEquals(1, server.streamSubscriptionCount("slotSubscribe"))
        assertEquals(1, server.streamConnectionCount())
    }

    @Test
    fun `a put account reaches the listener as AccountChanged with the right slot and data`() {
        val session = session()
        openAndConfirm(session)
        server.slot = 500
        assertEquals(500, assertIs<StreamEvent.Slot>(next()).slot)
        val data = ByteArray(8) { (it + 3).toByte() }
        val key = address(9)
        server.putAccount(FakeAccount(key, program, 1_234, false, data))
        val changed = assertIs<StreamEvent.AccountChanged>(next())
        assertEquals("test-provider", changed.providerName)
        assertEquals(program, changed.programId)
        assertEquals(key, changed.address)
        assertEquals(500, changed.slot)
        assertEquals(Account(program, 1_234, false, data), changed.account)
        assertContentEquals(data, changed.account.data)
        assertEquals(start, changed.receivedAt)
    }

    @Test
    fun `an account that does not match the filter is not sent`() {
        val session = session()
        openAndConfirm(session)
        server.putAccount(FakeAccount(address(8), program, 1, false, ByteArray(5)))
        server.slot = 7
        assertEquals(7, assertIs<StreamEvent.Slot>(next()).slot) // the next event is the slot, not an account
    }

    @Test
    fun `Slot events carry the received time from the clock`() {
        val session = session()
        openAndConfirm(session)
        clock.advance(Duration.ofSeconds(1))
        server.slot = 11
        val slot = assertIs<StreamEvent.Slot>(next())
        assertEquals(StreamEvent.Slot("test-provider", 11, start.plusSeconds(1)), slot)
    }

    @Test
    fun `SOLANADEXA-11 AC 8 stream part - live while slots come and not live when silent longer than the limit`() {
        val session = session()
        assertFalse(session.isLive(clock.instant()))
        assertNull(session.liveSince)
        session.open(listOf(ProgramSubscription(program)), events::add)
        repeat(2) { assertIs<StreamEvent.Subscribed>(next()) }
        assertFalse(session.isLive(clock.instant()), "no slot yet")
        server.slot = 1
        assertIs<StreamEvent.Slot>(next())
        assertTrue(session.isLive(clock.instant()))
        assertEquals(start, session.liveSince)

        clock.advance(Duration.ofSeconds(1))
        server.slot = 2
        assertIs<StreamEvent.Slot>(next())
        clock.advance(silenceLimit)
        assertTrue(session.isLive(clock.instant()), "exactly at the limit is still live")
        clock.advance(Duration.ofMillis(1))
        assertFalse(session.isLive(clock.instant()), "silent longer than the limit")
        assertEquals(start, session.liveSince, "liveSince stays")
    }

    @Test
    fun `a session that stopped being live does not become live again`() {
        val session = session()
        openAndConfirm(session)
        server.slot = 1
        assertIs<StreamEvent.Slot>(next())
        assertTrue(session.isLive(clock.instant()))
        clock.advance(silenceLimit.plusSeconds(1))
        assertFalse(session.isLive(clock.instant()))
        server.slot = 2
        assertIs<StreamEvent.Slot>(next())
        assertFalse(session.isLive(clock.instant()))
    }

    @Test
    fun `a session is not live while a subscription is not confirmed`() {
        // The fake rejects a program that is not an address, so its confirmation never comes (4.6, first condition).
        // The slot subscription is confirmed and slots arrive, so the other two conditions hold.
        val session = session()
        session.open(listOf(ProgramSubscription("not-an-address")), events::add)
        assertEquals("slot", assertIs<StreamEvent.Subscribed>(next()).target)
        server.slot = 3
        assertEquals(3, assertIs<StreamEvent.Slot>(next()).slot)
        assertFalse(session.isLive(clock.instant()))
        assertNull(session.liveSince)
    }

    @Test
    fun `close returns at once while the server does not answer the handshake`() {
        java.net.ServerSocket(0, 10, java.net.InetAddress.getLoopbackAddress()).use { silent ->
            val session =
                WebSocketStreamSession(
                    "test-provider",
                    URI("ws://127.0.0.1:${silent.localPort}"),
                    clock,
                    silenceLimit,
                    connectTimeout = Duration.ofSeconds(30),
                )
            sessions += session
            session.open(listOf(ProgramSubscription(program)), events::add)
            val accepted = silent.accept() // TCP is up, the WebSocket handshake is never answered
            val began = System.nanoTime()
            session.close()
            val tookMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began)
            assertTrue(tookMs < 2_000, "close() took $tookMs ms")
            val closed = assertIs<StreamEvent.Closed>(next())
            assertEquals(StreamClosedReason.CLOSED_BY_CLIENT, closed.reason)
            assertNull(events.poll(300, TimeUnit.MILLISECONDS))
            accepted.close()
        }
    }

    @Test
    fun `CLOSED on the fake server gives Closed once and the session is not live`() {
        val session = session()
        openAndConfirm(session)
        server.slot = 1
        assertIs<StreamEvent.Slot>(next())
        server.streamMode = StreamMode.CLOSED
        val closed = assertIs<StreamEvent.Closed>(next())
        assertEquals("test-provider", closed.providerName)
        assertEquals(StreamClosedReason.SERVER_CLOSED, closed.reason)
        assertFalse(session.isLive(clock.instant()))
        session.close() // later close does not send a second Closed
        assertNull(events.poll(300, TimeUnit.MILLISECONDS))
    }

    @Test
    fun `a connection that cannot be opened gives Closed once with reason REFUSED`() {
        server.streamMode = StreamMode.CLOSED
        val session = session()
        session.open(listOf(ProgramSubscription(program)), events::add)
        val closed = assertIs<StreamEvent.Closed>(next())
        assertEquals(StreamClosedReason.REFUSED, closed.reason)
        assertFalse(closed.detail.orEmpty().contains("127.0.0.1"))
        assertNull(events.poll(300, TimeUnit.MILLISECONDS))
        assertFalse(session.isLive(clock.instant()))
    }

    @Test
    fun `a server that is not there gives Closed once with reason REFUSED`() {
        val port = java.net.ServerSocket(0).use { it.localPort }
        val session = session(URI.create("ws://127.0.0.1:$port/secret-key"))
        session.open(listOf(ProgramSubscription(program)), events::add)
        val closed = assertIs<StreamEvent.Closed>(next())
        assertEquals(StreamClosedReason.REFUSED, closed.reason)
        assertFalse(closed.detail.orEmpty().contains("secret-key"))
    }

    @Test
    fun `close gives Closed once with reason CLOSED_BY_CLIENT`() {
        val session = session()
        openAndConfirm(session)
        session.close()
        session.close()
        assertEquals(StreamClosedReason.CLOSED_BY_CLIENT, assertIs<StreamEvent.Closed>(next()).reason)
        assertNull(events.poll(300, TimeUnit.MILLISECONDS))
        awaitCondition("the server saw the connection close") { server.streamConnectionCount() == 0 }
    }

    @Test
    fun `a session opens only once`() {
        val session = session()
        openAndConfirm(session)
        assertFailsWith<IllegalStateException> { session.open(emptyList(), events::add) }
    }

    @Test
    fun `a message that cannot be read is skipped and the session goes on`() {
        val session = session()
        openAndConfirm(session)
        val receiver = session.Receiver(emptyList())
        val socket = stubSocket()
        listOf(
            "not json",
            "[1,2]",
            "{}",
            """{"jsonrpc":"2.0","method":"slotNotification","params":{"subscription":999,"result":{"slot":1}}}""",
        ).forEach { receiver.onText(socket, it, true) }
        assertTrue(events.isEmpty(), "events: $events")
        server.slot = 4
        assertEquals(4, assertIs<StreamEvent.Slot>(next()).slot)
        assertTrue(session.isLive(clock.instant()))
    }

    @Test
    fun `a message split over several frames is joined`() {
        val session = session()
        openAndConfirm(session)
        val socket = stubSocket()
        val receiver = session.Receiver(emptyList())
        // The subscription id of the slot subscription is the last one given by the fake server: 2.
        val text = """{"jsonrpc":"2.0","method":"slotNotification","params":{"result":{"parent":8,"root":8,"slot":9},"subscription":2}}"""
        receiver.onText(socket, text.substring(0, 40), false)
        receiver.onText(socket, text.substring(40, 90), false)
        assertTrue(events.isEmpty())
        receiver.onText(socket, text.substring(90), true)
        assertEquals(9, assertIs<StreamEvent.Slot>(next()).slot)
    }

    @Test
    fun `an unusable ws-url is refused at construction`() {
        assertFailsWith<IllegalArgumentException> { WebSocketStreamSession("p", URI.create("http://127.0.0.1/"), clock, silenceLimit) }
        assertNotNull(session())
    }

    @Test
    fun `the WARN line for an unreadable message names the provider`() {
        val session = session()
        openAndConfirm(session)
        LogCapture.of(WebSocketStreamSession::class.java).use { logs ->
            session.Receiver(emptyList()).onText(stubSocket(), "not json", true)
            assertTrue(
                logs.lines.any { it.level == Level.WARN && it.text.contains("test-provider") && it.text.contains("skipped") },
                "the WARN line that names the provider is missing: ${logs.texts}",
            )
        }
    }

    @Test
    fun `no log line of the session holds the ws-url, its host and port, or a key in it`() {
        // The path and the query look like an API key, so a line that holds the ws-url is easy to spot.
        val url = URI.create(server.wsUrl.toString() + "?api-key=TEST-SECRET")
        val port = url.port.toString()
        LogCapture.of(WebSocketStreamSession::class.java).use { logs ->
            // A handshake that is refused.
            server.streamMode = StreamMode.CLOSED
            val refused = session(url)
            refused.open(listOf(ProgramSubscription(program)), events::add)
            assertEquals(StreamClosedReason.REFUSED, assertIs<StreamEvent.Closed>(next()).reason)

            // The server closes the stream.
            server.streamMode = StreamMode.UP
            val closedByServer = session(url)
            openAndConfirm(closedByServer)
            server.streamMode = StreamMode.CLOSED
            assertEquals(StreamClosedReason.SERVER_CLOSED, assertIs<StreamEvent.Closed>(next()).reason)

            // A message that cannot be read.
            closedByServer.Receiver(emptyList()).onText(stubSocket(), "not json", true)

            // A subscription that is not confirmed.
            server.streamMode = StreamMode.UP
            val unconfirmed = session(url)
            unconfirmed.open(listOf(ProgramSubscription("not-an-address")), events::add)
            assertEquals("slot", assertIs<StreamEvent.Subscribed>(next()).target)
            awaitCondition("the WARN line for the subscription that was not confirmed") {
                logs.texts.any { it.contains("was not confirmed") }
            }

            // close()
            unconfirmed.close()
            assertEquals(StreamClosedReason.CLOSED_BY_CLIENT, assertIs<StreamEvent.Closed>(next()).reason)

            assertTrue(logs.texts.isNotEmpty(), "no log line was captured")
            assertTrue(logs.texts.none { it.contains(url.toString()) }, "a line holds the ws-url: ${logs.texts}")
            assertTrue(logs.texts.none { it.contains("127.0.0.1") }, "a line holds the host: ${logs.texts}")
            assertTrue(logs.texts.none { it.contains(port) }, "a line holds the port: ${logs.texts}")
            assertTrue(logs.texts.none { it.contains("TEST-SECRET") }, "a line holds the key: ${logs.texts}")
            assertTrue(logs.texts.none { it.contains("api-key") }, "a line holds the key name: ${logs.texts}")
        }
    }

    /** A WebSocket that accepts `request` and does nothing else. */
    private fun stubSocket(): WebSocket =
        Proxy.newProxyInstance(javaClass.classLoader, arrayOf(WebSocket::class.java)) { _, _, _ -> null } as WebSocket
}
