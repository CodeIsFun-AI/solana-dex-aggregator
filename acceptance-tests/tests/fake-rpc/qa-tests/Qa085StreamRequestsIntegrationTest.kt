package dexagg.testsupport.fakerpc.qa085

// QA acceptance tests for SOLANADEXA-85: the fake stream keeps every request (architecture.md 4.4, row
// "Kept requests"). Written by QA from the task's technical acceptance criteria, before reading the implementation.
// They use only the fake server's public Kotlin control (start, wsUrl, streamMode, streamRequests,
// clearStreamRequests) and a plain JDK WebSocket client, as another system uses the fake from outside.
// The spec `acceptance-tests/tests/fake-rpc/solanadexa-85-stream-requests.spec.ts` copies this file into a clean
// clone of the commit under test and runs it there. Every test name starts with its scenario ID.
//
// Scenarios (from the task's technical acceptance criteria):
//   Q-085-3  The requests are kept in the order received, from every connection, also in SILENT (and in DROP):
//            each one with its method and its params as JSON.
//   Q-085-4  Reading gives a copy of the list (a later request does not change an earlier read), and clearing
//            empties the kept requests.

import dexagg.testsupport.fakerpc.FakeRpcServer
import dexagg.testsupport.fakerpc.StreamMode
import dexagg.testsupport.fakerpc.StreamRequest
import tools.jackson.databind.json.JsonMapper
import java.math.BigInteger
import java.net.http.HttpClient
import java.net.http.WebSocket
import java.util.concurrent.CompletionStage
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

class Qa085StreamRequestsIntegrationTest {
    private val server = FakeRpcServer.start()
    private val mapper = JsonMapper.builder().build()
    private val sockets = mutableListOf<WebSocket>()

    private val programA = address(1)
    private val programB = address(2)
    private val memcmpBytes = encodeBase58(byteArrayOf(0x12, 0x34, 0x56))

    @AfterTest
    fun tearDown() {
        sockets.forEach { runCatching { it.sendClose(WebSocket.NORMAL_CLOSURE, "done").join() } }
        server.stop()
    }

    // ---------- Q-085-3 ----------

    @Test
    fun `Q-085-3 kept requests keep method and params in the order received from every connection also in SILENT`() {
        val first = connect()
        send(
            first,
            """{"jsonrpc":"2.0","id":1,"method":"programSubscribe",""" +
                """"params":["$programA",{"encoding":"base64","filters":[{"dataSize":752}]}]}""",
        )
        awaitRequests(1)

        val second = connect()
        send(second, """{"jsonrpc":"2.0","id":2,"method":"slotSubscribe"}""")
        awaitRequests(2)

        // SILENT sends no answer, but the request is still kept.
        server.streamMode = StreamMode.SILENT
        send(
            first,
            """{"jsonrpc":"2.0","id":3,"method":"programSubscribe",""" +
                """"params":["$programB",{"encoding":"base64","commitment":"confirmed","filters":""" +
                """[{"memcmp":{"offset":8,"bytes":"$memcmpBytes"}}]}]}""",
        )
        awaitRequests(3)

        // DROP answers normally, so its requests are kept too.
        server.streamMode = StreamMode.DROP
        send(second, """{"jsonrpc":"2.0","id":4,"method":"slotSubscribe","params":[]}""")
        val requests = awaitRequests(4)

        assertEquals(
            listOf("programSubscribe", "slotSubscribe", "programSubscribe", "slotSubscribe"),
            requests.map { it.method },
            "the methods in the order received, from both connections, in UP, SILENT and DROP: $requests",
        )
        assertEquals(
            mapper.readTree("""["$programA",{"encoding":"base64","filters":[{"dataSize":752}]}]"""),
            requests[0].params,
            "the first request keeps its params as JSON",
        )
        assertNull(requests[1].params, "slotSubscribe without params is kept with null params: ${requests[1]}")
        assertEquals(
            mapper.readTree(
                """["$programB",{"encoding":"base64","commitment":"confirmed",""" +
                    """"filters":[{"memcmp":{"offset":8,"bytes":"$memcmpBytes"}}]}]""",
            ),
            requests[2].params,
            "the SILENT request keeps its params as JSON",
        )
        assertEquals(mapper.readTree("[]"), requests[3].params, "an empty params list is kept as an empty list")
    }

    // ---------- Q-085-4 ----------

    @Test
    fun `Q-085-4 reading gives a copy that a later request does not change and clearing empties the kept requests`() {
        val socket = connect()
        send(socket, """{"jsonrpc":"2.0","id":1,"method":"slotSubscribe"}""")
        awaitRequests(1)
        val firstRead = server.streamRequests()
        assertEquals(1, firstRead.size)

        send(socket, """{"jsonrpc":"2.0","id":2,"method":"slotSubscribe"}""")
        val secondRead = awaitRequests(2)
        assertEquals(2, secondRead.size, "the new read has both requests")
        assertEquals(1, firstRead.size, "the earlier read is a copy, not a live view: $firstRead")

        server.clearStreamRequests()
        assertTrue(server.streamRequests().isEmpty(), "clearing empties the kept requests")
        assertEquals(1, firstRead.size, "the earlier copy stays as it was after clearing")
    }

    // ---------- helpers ----------

    /** Waits until the fake has kept [count] requests, and returns the kept requests at that moment. */
    private fun awaitRequests(count: Int): List<StreamRequest> {
        val limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (server.streamRequests().size < count) {
            if (System.nanoTime() > limit) fail("Did not happen in time: $count kept requests; kept: ${server.streamRequests()}")
            Thread.onSpinWait()
        }
        return server.streamRequests()
    }

    private fun connect(): WebSocket =
        HttpClient
            .newHttpClient()
            .newWebSocketBuilder()
            .buildAsync(
                server.wsUrl,
                object : WebSocket.Listener {
                    override fun onOpen(webSocket: WebSocket) {
                        webSocket.request(1)
                    }

                    override fun onText(
                        webSocket: WebSocket,
                        data: CharSequence,
                        last: Boolean,
                    ): CompletionStage<*>? {
                        webSocket.request(1)
                        return null
                    }
                },
            ).join()
            .also { sockets += it }

    private fun send(
        socket: WebSocket,
        text: String,
    ) {
        socket.sendText(text, true).join()
    }

    private fun address(fill: Int): String = encodeBase58(ByteArray(32) { fill.toByte() })

    private fun encodeBase58(bytes: ByteArray): String {
        val alphabet = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
        var number = BigInteger(1, bytes)
        val base = BigInteger.valueOf(58)
        val text = StringBuilder()
        while (number > BigInteger.ZERO) {
            val (quotient, remainder) = number.divideAndRemainder(base)
            text.append(alphabet[remainder.toInt()])
            number = quotient
        }
        return text.reverse().toString()
    }
}
