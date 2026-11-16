package dexagg.solana.rpc.qa085

// QA acceptance tests for SOLANADEXA-85: the session's subscribe requests (architecture.md 4.4 row
// "Kept requests", 4.5), and NFR-2.
// Written by QA from the task's technical acceptance criteria, before reading the implementation. They use only the
// public API of `solana-rpc` (WebSocketStreamSession, ProgramSubscription, AccountFilter) and the fake RPC server's
// Kotlin control (streamRequests()).
// The spec `acceptance-tests/tests/rpc-stream/solanadexa-85-subscribe-requests.spec.ts` copies this file into a
// clean clone of the commit under test and runs it there. Every test name starts with its scenario ID.
//
// Scenarios (from the task's technical acceptance criteria):
//   Q-085-1  With two programs (one dataSize filter, one memcmp filter) the session sends exactly one
//            programSubscribe per program and one slotSubscribe, and no other request. Each programSubscribe holds
//            the program address, encoding base64, commitment confirmed, and the filters as given (dataSize size,
//            memcmp offset and bytes in base58).
//   Q-085-2  The same exact check fails when encoding is removed, when commitment is removed, when the dataSize
//            value changes, and when the memcmp offset or bytes change. (The Reviewer checks the session with
//            throwaway changes; QA proves the check itself is that strict, without changing product code.)

import dexagg.solana.rpc.AccountFilter
import dexagg.solana.rpc.ProgramSubscription
import dexagg.solana.rpc.WebSocketStreamSession
import dexagg.testsupport.fakerpc.FakeRpcServer
import dexagg.testsupport.fakerpc.StreamRequest
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode
import java.math.BigInteger
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

class Qa085SubscribeRequestsIntegrationTest {
    private val server = FakeRpcServer.start()
    private val mapper = JsonMapper.builder().build()
    private val clock = Clock.fixed(Instant.parse("2026-11-16T10:00:00Z"), ZoneOffset.UTC)
    private val session = WebSocketStreamSession("test-provider", server.wsUrl, clock, Duration.ofSeconds(2))

    private val sizedProgram = address(1)
    private val memcmpProgram = address(2)
    private val memcmpBytes = byteArrayOf(0x12, 0x34, 0x56)

    private val expectedSizedFilters = mapper.readTree("""[{"dataSize":752}]""")
    private val expectedMemcmpFilters =
        mapper.readTree("""[{"memcmp":{"offset":8,"bytes":"${encodeBase58(memcmpBytes)}"}}]""")

    @AfterTest
    fun tearDown() {
        runCatching { session.close() }
        server.stop()
    }

    // ---------- Q-085-1 ----------

    @Test
    fun `Q-085-1 the session sends one programSubscribe per program with the given filters and one slotSubscribe`() {
        checkSubscribeRequests(openSessionWithTwoPrograms())
    }

    // ---------- Q-085-2 ----------

    @Test
    fun `Q-085-2 the exact request check fails when encoding or commitment is removed or a filter value changes`() {
        val requests = openSessionWithTwoPrograms()
        // The check passes for what the session really sent, so a failure below is caused only by the change.
        checkSubscribeRequests(requests)

        val encodingRemoved = copy(requests)
        programConfig(encodingRemoved, sizedProgram).remove("encoding")
        assertRejected("encoding removed", encodingRemoved)

        val commitmentRemoved = copy(requests)
        programConfig(commitmentRemoved, memcmpProgram).remove("commitment")
        assertRejected("commitment removed", commitmentRemoved)

        val dataSizeChanged = copy(requests)
        sizedFilter(dataSizeChanged, sizedProgram).put("dataSize", 753)
        assertRejected("dataSize value changed", dataSizeChanged)

        val memcmpOffsetChanged = copy(requests)
        memcmpNode(memcmpOffsetChanged, memcmpProgram).put("offset", 9)
        assertRejected("memcmp offset changed", memcmpOffsetChanged)

        val memcmpBytesChanged = copy(requests)
        memcmpNode(memcmpBytesChanged, memcmpProgram).put("bytes", encodeBase58(byteArrayOf(0x12, 0x34, 0x57)))
        assertRejected("memcmp bytes changed", memcmpBytesChanged)

        // The unchanged list still passes, so the check is not rejecting everything.
        checkSubscribeRequests(requests)
    }

    // ---------- helpers ----------

    private fun openSessionWithTwoPrograms(): List<StreamRequest> {
        session.open(
            listOf(
                ProgramSubscription(sizedProgram, listOf(AccountFilter.DataSize(752))),
                ProgramSubscription(memcmpProgram, listOf(AccountFilter.Memcmp(8, memcmpBytes))),
            ),
            { _ -> },
        )
        awaitCondition("the three subscribe requests are kept") { server.streamRequests().size == 3 }
        return server.streamRequests()
    }

    /** The exact content of the session's requests, as the task's technical criteria state it. */
    private fun checkSubscribeRequests(requests: List<StreamRequest>) {
        assertEquals(
            listOf("programSubscribe", "programSubscribe", "slotSubscribe"),
            requests.map { it.method },
            "one programSubscribe per program and one slotSubscribe, no other request; requests: ${describe(requests)}",
        )

        val programRequests = requests.filter { it.method == "programSubscribe" }
        assertEquals(
            setOf(sizedProgram, memcmpProgram),
            programRequests.map { programOf(it) }.toSet(),
            "exactly the two given program addresses, one request each; requests: ${describe(requests)}",
        )
        assertEquals(2, programRequests.size, "one programSubscribe per program; requests: ${describe(requests)}")

        programRequests.first { programOf(it) == sizedProgram }.let {
            checkProgramRequest(it, sizedProgram, expectedSizedFilters)
        }
        programRequests.first { programOf(it) == memcmpProgram }.let {
            checkProgramRequest(it, memcmpProgram, expectedMemcmpFilters)
        }
    }

    private fun checkProgramRequest(
        request: StreamRequest,
        program: String,
        expectedFilters: JsonNode,
    ) {
        val params = request.params
        assertNotNull(params, "params of $request")
        assertTrue(params.isArray, "params must be a list: $params")
        assertEquals(2, params.size(), "the program address and the options: $params")
        assertEquals(program, params.get(0).stringValue(), "the program address")

        val config = params.get(1)
        assertTrue(config.isObject, "the options must be an object: $config")
        assertEquals(
            setOf("encoding", "commitment", "filters"),
            config.propertyNames().toSet(),
            "the options of programSubscribe (4.5): $config",
        )
        assertEquals("base64", config.get("encoding")?.stringValue(), "encoding must be base64: $config")
        assertEquals("confirmed", config.get("commitment")?.stringValue(), "commitment must be confirmed (NFR-2): $config")
        assertEquals(expectedFilters, config.get("filters"), "the filters as given: $config")
    }

    private fun programOf(request: StreamRequest): String? =
        request.params
            ?.get(0)
            ?.takeIf { it.isString }
            ?.stringValue()

    private fun copy(requests: List<StreamRequest>): MutableList<StreamRequest> =
        requests.map { StreamRequest(it.method, it.params?.deepCopy()) }.toMutableList()

    private fun programConfig(
        requests: MutableList<StreamRequest>,
        program: String,
    ): ObjectNode {
        val request = requests.firstOrNull { it.method == "programSubscribe" && programOf(it) == program }
        assertNotNull(request, "no programSubscribe for $program in ${describe(requests)}")
        return request.params!!.get(1) as ObjectNode
    }

    private fun filtersOf(
        requests: MutableList<StreamRequest>,
        program: String,
    ): ArrayNode = programConfig(requests, program).get("filters") as ArrayNode

    private fun sizedFilter(
        requests: MutableList<StreamRequest>,
        program: String,
    ): ObjectNode = filtersOf(requests, program).get(0) as ObjectNode

    private fun memcmpNode(
        requests: MutableList<StreamRequest>,
        program: String,
    ): ObjectNode = filtersOf(requests, program).get(0).get("memcmp") as ObjectNode

    private fun assertRejected(
        what: String,
        requests: List<StreamRequest>,
    ) {
        val failure = assertFailsWith<AssertionError>("the check accepted a request with $what") { checkSubscribeRequests(requests) }
        assertTrue(failure.message?.isNotBlank() == true, "the failure of '$what' must say what is wrong: ${failure.message}")
    }

    private fun describe(requests: List<StreamRequest>): String =
        requests.joinToString(prefix = "[", postfix = "]") { "${it.method}${it.params}" }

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

    private fun address(fill: Int): String = encodeBase58(ByteArray(32) { if (it == 31) fill.toByte() else fill.toByte() })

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
