package dexagg.testsupport.fakerpc

import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/** Tests of the stream requests the fake server keeps (architecture.md 4.4, row "Kept requests"; SOLANADEXA-85). */
class StreamRequestsIntegrationTest {
    private val server = FakeRpcServer.start(Snapshot(slot = 100, epoch = 1))
    private val clients = mutableListOf<StreamClient>()

    private val program = TestAddresses.address(7)
    private val otherProgram = TestAddresses.address(8)

    @AfterTest
    fun stop() {
        clients.forEach { runCatching { it.close() } }
        server.stop()
    }

    private fun connect(): StreamClient = StreamClient.connect(server.wsUrl).also { clients += it }

    private fun awaitCondition(
        what: String,
        condition: () -> Boolean,
    ) {
        val limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(StreamClient.TIMEOUT_SECONDS)
        while (!condition()) {
            if (System.nanoTime() > limit) fail("Did not happen in time: $what")
            Thread.onSpinWait()
        }
    }

    @Test
    fun `kept requests keep method and params in the order received, from every connection, also in SILENT`() {
        val first = connect()
        first.subscribe("programSubscribe", program, mapOf("encoding" to "base64"))
        awaitCondition("the first request is kept") { server.streamRequests().size == 1 }

        // The order across connections is fixed by waiting for each request before the next one is sent.
        val second = connect()
        second.request("slotSubscribe")
        awaitCondition("the slot request is kept") { server.streamRequests().size == 2 }

        server.streamMode = StreamMode.SILENT
        val filters = listOf(mapOf("dataSize" to 8))
        first.request("programSubscribe", otherProgram, mapOf("encoding" to "base64", "filters" to filters))
        awaitCondition("the SILENT request is kept") { server.streamRequests().size == 3 }

        val requests = server.streamRequests()
        assertEquals(listOf("programSubscribe", "slotSubscribe", "programSubscribe"), requests.map { it.method })

        assertEquals(program, requests[0].params?.get(0)?.stringValue())
        assertEquals(
            "base64",
            requests[0]
                .params
                ?.get(1)
                ?.get("encoding")
                ?.stringValue(),
        )

        // This client always sends a params list; the request had an empty one.
        assertTrue(requests[1].params?.isArray == true, "slotSubscribe params in ${requests[1]}")
        assertEquals(0, requests[1].params?.size())

        assertEquals(otherProgram, requests[2].params?.get(0)?.stringValue())
        assertEquals(
            mapper.writeValueAsString(filters),
            requests[2]
                .params
                ?.get(1)
                ?.get("filters")
                ?.toString(),
            "the params are kept as JSON",
        )
    }

    @Test
    fun `reading gives a copy and clearing empties the kept requests`() {
        val client = connect()
        client.request("slotSubscribe")
        awaitCondition("the request is kept") { server.streamRequests().size == 1 }

        @Suppress("UNCHECKED_CAST")
        val copy = server.streamRequests() as MutableList<StreamRequest>
        copy.clear()
        assertEquals(1, server.streamRequests().size, "reading returns a copy")

        server.clearStreamRequests()
        assertTrue(server.streamRequests().isEmpty())
    }
}
