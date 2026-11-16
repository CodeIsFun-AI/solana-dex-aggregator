package dexagg.solana.rpc.qa083

// QA acceptance tests for SOLANADEXA-83: log line checks in the tests of `solana-rpc` (architecture.md 2.2 and
// 4.5, technical-standards.md 6 and 8, ADR-018). Written by QA from the task's criteria. They use the public API
// of `solana-rpc` (WebSocketStreamSession as StreamSession, the events), the fake RPC server stream, and the
// `LogCapture` helper that this task adds to the tests of `solana-rpc`. The spec
// `acceptance-tests/tests/log-lines/solanadexa-83-log-lines.spec.ts` copies this file into a clean clone of the
// commit under test and runs it there. Every test name starts with its scenario ID.

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.Appender
import ch.qos.logback.core.read.ListAppender
import dexagg.solana.rpc.LogCapture
import dexagg.solana.rpc.ProgramSubscription
import dexagg.solana.rpc.StreamClosedReason
import dexagg.solana.rpc.StreamEvent
import dexagg.solana.rpc.WebSocketStreamSession
import dexagg.testsupport.fakerpc.FakeRpcServer
import dexagg.testsupport.fakerpc.StreamMode
import org.slf4j.LoggerFactory
import java.math.BigInteger
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.security.MessageDigest
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.util.Base64
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail

/** A class of its own, so that the logger used by the helper tests belongs to nothing else. */
private class Qa083Probe

/**
 * A WebSocket server that does just enough for the session: it accepts the handshake and sends one text message
 * that is not JSON. The fake RPC server can only send well-formed messages, so this is the outside peer for the
 * "message that cannot be read" flow.
 */
private class BadMessageWebSocketServer : AutoCloseable {
    private val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())

    @Volatile
    private var accepted: Socket? = null

    val port: Int get() = server.localPort
    val url: URI get() = URI.create("ws://127.0.0.1:$port/?api-key=TEST-SECRET")

    init {
        val thread = Thread { serve() }
        thread.isDaemon = true
        thread.start()
    }

    private fun serve() {
        runCatching {
            val socket = server.accept()
            accepted = socket
            socket.use {
                val reader = socket.getInputStream().bufferedReader()
                val writer = socket.getOutputStream()
                val headers = StringBuilder()
                while (!headers.endsWith("\r\n\r\n")) {
                    val line = reader.readLine() ?: return@use
                    headers.append(line).append("\r\n")
                }
                val key =
                    headers
                        .lineSequence()
                        .first { it.lowercase().startsWith("sec-websocket-key:") }
                        .substringAfter(':')
                        .trim()
                val sha1 = MessageDigest.getInstance("SHA-1")
                val accept = Base64.getEncoder().encodeToString(sha1.digest((key + WEBSOCKET_GUID).toByteArray()))
                val response =
                    "HTTP/1.1 101 Switching Protocols\r\n" +
                        "Upgrade: websocket\r\n" +
                        "Connection: Upgrade\r\n" +
                        "Sec-WebSocket-Accept: $accept\r\n\r\n"
                writer.write(response.toByteArray())
                writer.flush()
                // A text frame from the server: FIN and the text opcode, unmasked, shorter than 126 bytes.
                val text = "not json".toByteArray()
                writer.write(byteArrayOf(0x81.toByte(), text.size.toByte()) + text)
                writer.flush()
                while (!socket.isClosed) Thread.sleep(50)
            }
        }
    }

    override fun close() {
        runCatching { accepted?.close() }
        runCatching { server.close() }
    }

    private companion object {
        const val WEBSOCKET_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
    }
}

/** QA acceptance tests for SOLANADEXA-83 (ADR-018, architecture.md 4.5, technical-standards.md 6 and 8). */
class Qa083LogLinesIntegrationTest {
    private val toClose = mutableListOf<AutoCloseable>()
    private val start = Instant.parse("2026-11-03T10:00:00Z")
    private val clock =
        object : Clock() {
            override fun getZone(): ZoneId = ZoneId.of("UTC")

            override fun withZone(zone: ZoneId?): Clock = this

            override fun instant(): Instant = start
        }
    private val silenceLimit = Duration.ofSeconds(2)
    private val server = FakeRpcServer.start().also { toClose += AutoCloseable { it.stop() } }
    private val events = LinkedBlockingQueue<StreamEvent>()
    private val program = address(1)

    @AfterTest
    fun closeAll() {
        toClose.reversed().forEach { runCatching { it.close() } }
    }

    // ---------- helpers ----------

    private fun address(seed: Int): String {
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

    private fun next(): StreamEvent = events.poll(10, TimeUnit.SECONDS) ?: fail("No event came within 10 seconds")

    private fun awaitCondition(
        what: String,
        condition: () -> Boolean,
    ) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        while (!condition()) {
            if (System.nanoTime() > end) fail("Did not happen in time: $what")
            Thread.sleep(10)
        }
    }

    private fun session(url: URI): WebSocketStreamSession =
        WebSocketStreamSession("qa-provider", url, clock, silenceLimit).also { toClose += it }

    private fun appenders(logger: Logger): List<Appender<ILoggingEvent>> = logger.iteratorForAppenders().asSequence().toList()

    // ---------- scenarios ----------

    @Test
    fun `Q-083-3 the helper collects the lines of one class at DEBUG too, with level and text`() {
        val logger = LoggerFactory.getLogger(Qa083Probe::class.java) as Logger
        val oldLevel = logger.level
        try {
            logger.level = Level.INFO
            LogCapture.of(Qa083Probe::class.java).use { logs ->
                logger.debug("qa debug detail")
                logger.info("qa info change")
                logger.warn("qa warn failure")
                assertEquals(listOf(Level.DEBUG, Level.INFO, Level.WARN), logs.lines.map { it.level })
                assertEquals(listOf("qa debug detail", "qa info change", "qa warn failure"), logs.texts)
            }
        } finally {
            logger.level = oldLevel
        }
    }

    @Test
    fun `Q-083-4 after use the logger has its old level and no extra appender, also on failure`() {
        val logger = LoggerFactory.getLogger(Qa083Probe::class.java) as Logger
        val oldLevel = logger.level
        try {
            logger.level = Level.INFO
            val appendersBefore = appenders(logger)
            LogCapture.of(Qa083Probe::class.java).use { logs ->
                assertTrue(
                    appenders(logger).any { it is ListAppender<*> },
                    "the helper attaches its appender for the test",
                )
                logger.info("a line")
                assertEquals(listOf("a line"), logs.texts)
            }
            assertEquals(Level.INFO, logger.level, "the old level is back")
            assertFalse(appenders(logger).any { it is ListAppender<*> }, "the appender of the helper is gone")
            assertEquals(appendersBefore, appenders(logger), "the logger has the appenders it had before")

            val failure =
                runCatching {
                    LogCapture.of(Qa083Probe::class.java).use {
                        logger.info("a line before the failure")
                        throw IllegalStateException("the test fails")
                    }
                }
            assertTrue(failure.isFailure, "the failure of the test goes on")
            assertEquals(Level.INFO, logger.level, "the old level is back after a failure too")
            assertFalse(appenders(logger).any { it is ListAppender<*> }, "no appender of the helper is left")

            logger.level = null
            LogCapture.of(Qa083Probe::class.java).use { logger.debug("a line") }
            assertEquals(null, logger.level, "a logger without a level of its own gets its level back as it was")
            assertFalse(appenders(logger).any { it is ListAppender<*> })
        } finally {
            logger.level = oldLevel
            appenders(logger).filter { it is ListAppender<*> }.forEach { logger.detachAppender(it) }
        }
    }

    @Test
    fun `Q-083-5 the WARN line for an unreadable message names the provider`() {
        val badServer = BadMessageWebSocketServer().also { toClose += it }
        val session = session(badServer.url)
        LogCapture.of(WebSocketStreamSession::class.java).use { logs ->
            session.open(listOf(ProgramSubscription(program)), events::add)
            awaitCondition("the WARN line for the message that cannot be read") {
                logs.lines.any { it.level == Level.WARN && it.text.contains("skipped") }
            }
            val line = logs.lines.first { it.level == Level.WARN && it.text.contains("skipped") }
            assertTrue(line.text.contains("qa-provider"), "the WARN line names the provider: ${line.text}")
        }
    }

    @Test
    fun `Q-083-6 no log line of the session holds the ws-url, its host and port, or a key`() {
        // The path and the query look like an API key, so a line that holds the ws-url is easy to spot.
        val url = URI.create(server.wsUrl.toString() + "?api-key=TEST-SECRET")
        val port = url.port.toString()
        val badServer = BadMessageWebSocketServer().also { toClose += it }
        LogCapture.of(WebSocketStreamSession::class.java).use { logs ->
            // A handshake that is refused.
            server.streamMode = StreamMode.CLOSED
            val refused = session(url)
            refused.open(listOf(ProgramSubscription(program)), events::add)
            assertEquals(StreamClosedReason.REFUSED, assertIs<StreamEvent.Closed>(next()).reason)

            // The server closes the stream.
            server.streamMode = StreamMode.UP
            val closedByServer = session(url)
            closedByServer.open(listOf(ProgramSubscription(program)), events::add)
            assertIs<StreamEvent.Subscribed>(next())
            assertIs<StreamEvent.Subscribed>(next())
            server.streamMode = StreamMode.CLOSED
            assertEquals(StreamClosedReason.SERVER_CLOSED, assertIs<StreamEvent.Closed>(next()).reason)

            // A message that cannot be read, sent by a real outside peer.
            val unreadable = session(badServer.url)
            unreadable.open(listOf(ProgramSubscription(program)), events::add)
            awaitCondition("the WARN line for the message that cannot be read") {
                logs.texts.any { it.contains("a stream message was skipped") }
            }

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
            assertTrue(
                logs.texts.none { it.contains(badServer.port.toString()) },
                "a line holds the port of the outside peer: ${logs.texts}",
            )
            assertTrue(logs.texts.none { it.contains("TEST-SECRET") }, "a line holds the key: ${logs.texts}")
            assertTrue(logs.texts.none { it.contains("api-key") }, "a line holds the key name: ${logs.texts}")
        }
    }
}
