package dexagg.solana.rpc

import dexagg.testsupport.fakerpc.FakeRpcServer
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.fail

/**
 * Tests of the subscribe requests a [WebSocketStreamSession] sends (architecture.md 4.5) against the requests the
 * fake stream keeps (4.4, row "Kept requests"). SOLANADEXA-85.
 */
class WebSocketStreamSessionRequestsIntegrationTest {
    private val server = FakeRpcServer.start()
    private val events = LinkedBlockingQueue<StreamEvent>()
    private val sessions = mutableListOf<WebSocketStreamSession>()
    private val clock = Clock.fixed(Instant.parse("2026-11-16T10:00:00Z"), ZoneOffset.UTC)

    @AfterTest
    fun tearDown() {
        sessions.forEach { it.close() }
        server.stop()
    }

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

    @Test
    fun `the session sends one programSubscribe per program with encoding, commitment and the given filters, and one slotSubscribe`() {
        val sizedProgram = address(1)
        val memcmpProgram = address(2)
        val memcmpBytes = byteArrayOf(0x12, 0x34, 0x56)
        val session = WebSocketStreamSession("test-provider", server.wsUrl, clock, Duration.ofSeconds(2))
        sessions += session

        session.open(
            listOf(
                ProgramSubscription(sizedProgram, listOf(AccountFilter.DataSize(752))),
                ProgramSubscription(memcmpProgram, listOf(AccountFilter.Memcmp(8, memcmpBytes))),
            ),
            events::add,
        )
        awaitCondition("the three subscribe requests are kept") { server.streamRequests().size == 3 }

        val requests = server.streamRequests()
        // One programSubscribe per program and one slotSubscribe: no other request.
        assertEquals(
            listOf("programSubscribe", "programSubscribe", "slotSubscribe"),
            requests.map { it.method },
            "requests: $requests",
        )

        val (sizedRequest, memcmpRequest, slotRequest) = requests

        assertEquals(sizedProgram, sizedRequest.params?.get(0)?.stringValue())
        assertEquals(
            "base64",
            sizedRequest.params
                ?.get(1)
                ?.get("encoding")
                ?.stringValue(),
            "encoding (4.5)",
        )
        assertEquals(
            "confirmed",
            sizedRequest.params
                ?.get(1)
                ?.get("commitment")
                ?.stringValue(),
            "commitment (4.5, NFR-2)",
        )
        val sizedFilters = sizedRequest.params?.get(1)?.get("filters")
        assertEquals(1, sizedFilters?.size())
        assertEquals(752L, sizedFilters?.get(0)?.get("dataSize")?.longValue(), "the dataSize filter as given")

        assertEquals(memcmpProgram, memcmpRequest.params?.get(0)?.stringValue())
        assertEquals(
            "base64",
            memcmpRequest.params
                ?.get(1)
                ?.get("encoding")
                ?.stringValue(),
            "encoding (4.5)",
        )
        assertEquals(
            "confirmed",
            memcmpRequest.params
                ?.get(1)
                ?.get("commitment")
                ?.stringValue(),
            "commitment (4.5, NFR-2)",
        )
        val memcmpFilters = memcmpRequest.params?.get(1)?.get("filters")
        assertEquals(1, memcmpFilters?.size())
        val memcmp = memcmpFilters?.get(0)?.get("memcmp")
        assertEquals(8, memcmp?.get("offset")?.intValue(), "the memcmp offset as given")
        assertEquals(Base58.encode(memcmpBytes), memcmp?.get("bytes")?.stringValue(), "the memcmp bytes in base58")

        assertNull(slotRequest.params, "slotSubscribe has no params")
    }
}
