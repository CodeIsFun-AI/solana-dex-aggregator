package dexagg.testsupport.fakerpc

import dexagg.testsupport.fakerpc.TestAddresses.SYSTEM_PROGRAM
import dexagg.testsupport.fakerpc.TestAddresses.address
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import java.net.ConnectException
import java.net.http.HttpTimeoutException
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Modes, refusals, the slot, request counts, and the admin endpoints of the fake server. */
class FakeRpcControlIntegrationTest {
    private val account = FakeAccount(address(1), SYSTEM_PROGRAM, 5, false, byteArrayOf(1, 2, 3))
    private val program = address(9)
    private val programAccount = FakeAccount(address(2), program, 7, false, ByteArray(16))

    private lateinit var server: FakeRpcServer
    private lateinit var http: TestHttp

    @BeforeEach
    fun startServer() {
        server = FakeRpcServer.start(Snapshot(slot = 500, epoch = 3, accounts = listOf(account, programAccount)))
        http = TestHttp(server.url)
    }

    @AfterEach
    fun stopServer() {
        server.stop()
    }

    // --- Modes ---

    @Test
    fun `mode UP answers normally and is the start mode`() {
        assertEquals(FakeRpcMode.UP, server.mode)
        assertEquals(500, http.rpc("getSlot").json["result"].longValue())
    }

    @Test
    fun `mode DOWN answers every JSON-RPC call with HTTP 503 and an empty body`() {
        server.mode = FakeRpcMode.DOWN

        for (method in listOf("getSlot", "getAccountInfo", "unknownMethod")) {
            val reply = http.rpc(method, listOf(account.pubkey))
            assertEquals(503, reply.status)
            assertEquals("", reply.body)
        }
        val notJson = http.post("/", "not json")
        assertEquals(503, notJson.status)
        assertEquals("", notJson.body)
    }

    @Test
    fun `mode RPC_ERROR answers every JSON-RPC call with error -32005`() {
        server.mode = FakeRpcMode.RPC_ERROR

        for (method in listOf("getSlot", "getProgramAccounts", "unknownMethod")) {
            val reply = http.rpc(method, listOf(program))
            assertEquals(-32005, reply.json["error"]["code"].intValue(), reply.body)
            assertEquals(1, reply.json["id"].intValue())
            assertNull(reply.json["result"])
        }
    }

    @Test
    fun `mode HANG gives no answer, and does not block admin endpoints or other connections`() {
        server.mode = FakeRpcMode.HANG

        val hanging = CompletableFuture.supplyAsync { runCatching { http.rpc("getSlot", timeout = Duration.ofSeconds(3)) } }
        waitUntil { server.requestCount("getSlot") == 1L }

        // While the first call hangs, the admin endpoints answer at once.
        val counts = http.send("GET", "/admin/requests", timeout = Duration.ofSeconds(2))
        assertEquals(200, counts.status)
        assertEquals(1, counts.json["getSlot"].longValue())

        // Another JSON-RPC call hangs too.
        val second = runCatching { http.rpc("getEpochInfo", timeout = Duration.ofMillis(500)) }
        assertIs<HttpTimeoutException>(second.exceptionOrNull())

        assertIs<HttpTimeoutException>(hanging.get(10, TimeUnit.SECONDS).exceptionOrNull())

        assertEquals(204, http.post("/admin/mode", """{"mode": "UP"}""", timeout = Duration.ofSeconds(2)).status)
        assertEquals(500, http.rpc("getSlot", timeout = Duration.ofSeconds(2)).json["result"].longValue())
    }

    @Test
    fun `mode set through the admin endpoint`() {
        assertEquals(204, http.post("/admin/mode", """{"mode": "DOWN"}""").status)
        assertEquals(FakeRpcMode.DOWN, server.mode)
        assertEquals(503, http.rpc("getSlot").status)

        assertEquals(204, http.post("/admin/mode", """{"mode": "RPC_ERROR"}""").status)
        assertEquals(-32005, http.rpc("getSlot").json["error"]["code"].intValue())

        assertEquals(204, http.post("/admin/mode", """{"mode": "UP"}""").status)
        assertEquals(500, http.rpc("getSlot").json["result"].longValue())
    }

    // --- Refusals (ADR-009) ---

    @Test
    fun `a refused method gets HTTP 403 with code -32602, and other methods still answer`() {
        server.setRefusals(setOf("getProgramAccounts"))

        val refused = http.rpc("getProgramAccounts", listOf(program, mapOf("encoding" to "base64")))
        assertEquals(403, refused.status)
        assertEquals(-32602, refused.json["error"]["code"].intValue())
        assertEquals("Refused by fake server", refused.json["error"]["message"].stringValue())
        assertEquals(1, refused.json["id"].intValue())

        assertEquals(500, http.rpc("getSlot").json["result"].longValue())
        assertEquals(3, http.rpc("getEpochInfo").json["result"]["epoch"].longValue())
        assertEquals(200, http.rpc("getAccountInfo", listOf(account.pubkey, mapOf("encoding" to "base64"))).status)
        assertEquals(200, http.rpc("getMultipleAccounts", listOf(listOf(account.pubkey), mapOf("encoding" to "base64"))).status)
        assertEquals(
            200,
            http
                .rpc(
                    "getTokenAccountsByOwner",
                    listOf(account.pubkey, mapOf("mint" to account.pubkey), mapOf("encoding" to "base64")),
                ).status,
        )
    }

    @Test
    fun `with the account limit 10, getMultipleAccounts with 10 addresses answers and with 11 is refused`() {
        server.setRefusals(emptySet(), maxMultipleAccounts = 10)

        val ten = http.rpc("getMultipleAccounts", listOf(List(10) { account.pubkey }, mapOf("encoding" to "base64")))
        assertEquals(200, ten.status)
        assertEquals(10, ten.json["result"]["value"].size())

        val eleven = http.rpc("getMultipleAccounts", listOf(List(11) { account.pubkey }, mapOf("encoding" to "base64")))
        assertEquals(403, eleven.status)
        assertEquals(-32602, eleven.json["error"]["code"].intValue())
        assertEquals("Refused by fake server", eleven.json["error"]["message"].stringValue())

        assertEquals(200, http.rpc("getProgramAccounts", listOf(program, mapOf("encoding" to "base64"))).status)
    }

    @Test
    fun `a refused getTokenAccountsByOwner gets HTTP 403 with code -32602 and is counted`() {
        server.setRefusals(setOf("getTokenAccountsByOwner"))

        val reply =
            http.rpc(
                "getTokenAccountsByOwner",
                listOf(account.pubkey, mapOf("mint" to account.pubkey), mapOf("encoding" to "base64")),
            )

        assertEquals(403, reply.status)
        assertEquals(-32602, reply.json["error"]["code"].intValue())
        assertEquals("Refused by fake server", reply.json["error"]["message"].stringValue())
        assertEquals(1, server.requestCount("getTokenAccountsByOwner"))
    }

    @Test
    fun `refused calls are counted as requests of their method`() {
        server.setRefusals(setOf("getProgramAccounts"), maxMultipleAccounts = 1)

        http.rpc("getProgramAccounts", listOf(program))
        http.rpc("getProgramAccounts", listOf(program))
        http.rpc("getMultipleAccounts", listOf(listOf(account.pubkey, account.pubkey)))

        assertEquals(2, server.requestCount("getProgramAccounts"))
        assertEquals(1, server.requestCount("getMultipleAccounts"))
    }

    @Test
    fun `turning refusals off from Kotlin makes all methods answer again`() {
        server.setRefusals(setOf("getProgramAccounts", "getSlot"), maxMultipleAccounts = 1)
        assertEquals(403, http.rpc("getSlot").status)

        server.clearRefusals()

        assertEquals(Refusals.NONE, server.refusals)
        assertEquals(200, http.rpc("getSlot").status)
        assertEquals(200, http.rpc("getProgramAccounts", listOf(program)).status)
        assertEquals(200, http.rpc("getMultipleAccounts", listOf(List(20) { account.pubkey })).status)
    }

    @Test
    fun `refusals set and turned off through the admin endpoint`() {
        val set = http.post("/admin/refusals", """{"methods": ["getProgramAccounts"], "maxMultipleAccounts": 10}""")
        assertEquals(204, set.status)
        assertEquals(Refusals(setOf("getProgramAccounts"), 10), server.refusals)
        assertEquals(403, http.rpc("getProgramAccounts", listOf(program)).status)
        assertEquals(200, http.rpc("getMultipleAccounts", listOf(List(10) { account.pubkey })).status)
        assertEquals(403, http.rpc("getMultipleAccounts", listOf(List(11) { account.pubkey })).status)
        assertEquals(200, http.rpc("getSlot").status)

        val off = http.post("/admin/refusals", """{"methods": [], "maxMultipleAccounts": null}""")
        assertEquals(204, off.status)
        assertEquals(Refusals.NONE, server.refusals)
        assertEquals(200, http.rpc("getProgramAccounts", listOf(program)).status)
        assertEquals(200, http.rpc("getMultipleAccounts", listOf(List(11) { account.pubkey })).status)
    }

    @Test
    fun `refusals are used in mode UP only`() {
        server.setRefusals(setOf("getSlot"))

        server.mode = FakeRpcMode.DOWN
        assertEquals(503, http.rpc("getSlot").status)
        server.mode = FakeRpcMode.RPC_ERROR
        assertEquals(-32005, http.rpc("getSlot").json["error"]["code"].intValue())
    }

    // --- Slot ---

    @Test
    fun `setting the slot changes context slot and getSlot at once`() {
        server.slot = 777

        assertEquals(777, http.rpc("getSlot").json["result"].longValue())
        assertEquals(777, http.rpc("getEpochInfo").json["result"]["absoluteSlot"].longValue())
        assertEquals(777, contextSlot("getAccountInfo", listOf(account.pubkey, mapOf("encoding" to "base64"))))
        assertEquals(777, contextSlot("getMultipleAccounts", listOf(listOf(account.pubkey), mapOf("encoding" to "base64"))))
        assertEquals(777, contextSlot("getProgramAccounts", listOf(program, mapOf("encoding" to "base64", "withContext" to true))))
        assertEquals(777, contextSlot("getTokenAccountsByOwner", listOf(account.pubkey, mapOf("mint" to account.pubkey))))

        assertEquals(204, http.post("/admin/slot", """{"slot": 778}""").status)

        assertEquals(778, server.slot)
        assertEquals(778, http.rpc("getSlot").json["result"].longValue())
        assertEquals(778, contextSlot("getAccountInfo", listOf(account.pubkey, mapOf("encoding" to "base64"))))
    }

    @Test
    fun `the slot does not change by itself`() {
        repeat(3) { assertEquals(500, http.rpc("getSlot").json["result"].longValue()) }
    }

    // --- Request counts ---

    @Test
    fun `requests are counted per method, in every mode, and reset`() {
        http.rpc("getSlot")
        http.rpc("getSlot")
        http.rpc("getAccountInfo", listOf(account.pubkey))
        http.rpc("noSuchMethod")
        server.mode = FakeRpcMode.DOWN
        http.rpc("getSlot")
        server.mode = FakeRpcMode.RPC_ERROR
        http.rpc("getEpochInfo")

        val expected = mapOf("getAccountInfo" to 1L, "getEpochInfo" to 1L, "getSlot" to 3L, "noSuchMethod" to 1L)
        assertEquals(expected, server.requestCounts())
        assertEquals(3, server.requestCount("getSlot"))
        assertEquals(0, server.requestCount("getProgramAccounts"))

        val fromAdmin = http.send("GET", "/admin/requests")
        assertEquals(200, fromAdmin.status)
        assertEquals(expected, fromAdmin.json.propertyNames().associateWith { fromAdmin.json[it].longValue() })

        server.resetRequestCounts()
        assertEquals(emptyMap(), server.requestCounts())

        http.rpc("getSlot")
        assertEquals(204, http.post("/admin/requests/reset", "").status)
        assertEquals(0, http.send("GET", "/admin/requests").json.size())
    }

    @Test
    fun `admin calls are not counted as requests`() {
        http.post("/admin/slot", """{"slot": 1}""")
        http.send("GET", "/admin/requests")

        assertEquals(emptyMap(), server.requestCounts())
    }

    // --- Admin endpoints ---

    @ParameterizedTest
    @EnumSource(FakeRpcMode::class)
    fun `every admin endpoint works in every mode`(mode: FakeRpcMode) {
        assertEquals(204, http.post("/admin/mode", """{"mode": "$mode"}""").status)
        assertEquals(mode, server.mode)

        assertEquals(204, http.post("/admin/slot", """{"slot": 900}""").status)
        assertEquals(204, http.post("/admin/refusals", """{"methods": ["getProgramAccounts"], "maxMultipleAccounts": 5}""").status)
        val added = address(50)
        val accounts = """[{"pubkey": "$added", "owner": "$program", "lamports": 11, "executable": false, "data": "AQID"}]"""
        assertEquals(204, http.send("PUT", "/admin/accounts", accounts).status)
        assertEquals(204, http.send("DELETE", "/admin/accounts/${programAccount.pubkey}").status)
        assertEquals(200, http.send("GET", "/admin/requests").status)
        assertEquals(204, http.post("/admin/requests/reset", "").status)

        assertEquals(900, server.slot)
        assertEquals(Refusals(setOf("getProgramAccounts"), 5), server.refusals)
        server.mode = FakeRpcMode.UP
        server.clearRefusals()
        val reply = http.rpc("getProgramAccounts", listOf(program, mapOf("encoding" to "base64", "withContext" to true)))
        assertEquals(900, reply.json["result"]["context"]["slot"].longValue())
        assertEquals(listOf(added), reply.json["result"]["value"].values().map { it["pubkey"].stringValue() })
        assertEquals(mapOf("getProgramAccounts" to 1L), server.requestCounts())
    }

    @Test
    fun `PUT accounts adds or replaces accounts, and DELETE removes one`() {
        val replaced = """{"pubkey": "${account.pubkey}", "owner": "$SYSTEM_PROGRAM", "lamports": 99, "executable": true, "data": "BAUG"}"""
        val added = """{"pubkey": "${address(51)}", "owner": "$SYSTEM_PROGRAM", "lamports": 1, "executable": false, "data": ""}"""
        assertEquals(204, http.send("PUT", "/admin/accounts", "[$replaced, $added]").status)

        val values =
            http
                .rpc("getMultipleAccounts", listOf(listOf(account.pubkey, address(51)), mapOf("encoding" to "base64")))
                .json["result"]["value"]
        assertEquals(99, values[0]["lamports"].longValue())
        assertTrue(values[0]["executable"].booleanValue())
        assertEquals("BAUG", values[0]["data"][0].stringValue())
        assertEquals(1, values[1]["lamports"].longValue())

        assertEquals(204, http.send("DELETE", "/admin/accounts/${address(51)}").status)
        assertEquals(404, http.send("DELETE", "/admin/accounts/${address(51)}").status)
        val gone = http.rpc("getAccountInfo", listOf(address(51), mapOf("encoding" to "base64")))
        assertTrue(gone.json["result"]["value"].isNull)
    }

    @Test
    fun `PUT accounts with one bad account stores none of them`() {
        val good = """{"pubkey": "${address(52)}", "owner": "$SYSTEM_PROGRAM", "lamports": 1, "executable": false, "data": ""}"""
        val bad = """{"pubkey": "not-an-address", "owner": "$SYSTEM_PROGRAM", "lamports": 1, "executable": false, "data": ""}"""

        assertEquals(400, http.send("PUT", "/admin/accounts", "[$good, $bad]").status)
        assertTrue(http.rpc("getAccountInfo", listOf(address(52))).json["result"]["value"].isNull)
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "/admin/mode|{\"mode\": \"SLOW\"}",
            "/admin/mode|{}",
            "/admin/mode|not json",
            "/admin/slot|{\"slot\": -1}",
            "/admin/slot|{\"slot\": \"12\"}",
            "/admin/refusals|{\"methods\": \"getSlot\"}",
            "/admin/refusals|{\"methods\": [1]}",
            "/admin/refusals|{\"maxMultipleAccounts\": -1}",
            "/admin/refusals|[]",
        ],
    )
    fun `a bad admin body gets HTTP 400 with an error text, and changes nothing`(case: String) {
        val (path, body) = case.split("|", limit = 2)
        val reply = http.post(path, body)

        assertEquals(400, reply.status)
        assertTrue(reply.json["error"].stringValue().isNotBlank())
        assertEquals(FakeRpcMode.UP, server.mode)
        assertEquals(500, server.slot)
        assertEquals(Refusals.NONE, server.refusals)
    }

    @Test
    fun `a bad accounts body gets HTTP 400`() {
        for (body in listOf(
            "{}",
            """[{"pubkey": "${address(53)}"}]""",
            """[{"pubkey": "${address(53)}", "owner": "$SYSTEM_PROGRAM", "lamports": 1, "executable": false, "data": "%%%"}]""",
        )) {
            assertEquals(400, http.send("PUT", "/admin/accounts", body).status, body)
        }
    }

    @Test
    fun `unknown paths get 404 and wrong HTTP methods get 405`() {
        assertEquals(404, http.send("GET", "/admin/unknown").status)
        assertEquals(404, http.send("GET", "/other").status)
        assertEquals(405, http.send("GET", "/admin/mode").status)
        assertEquals(405, http.send("POST", "/admin/requests", "").status)
        assertEquals(405, http.send("GET", "/admin/accounts/${account.pubkey}").status)
        assertEquals(405, http.send("GET", "/").status)
    }

    // --- Start and stop ---

    @Test
    fun `start on port 0 takes a free port, and stop closes it`() {
        val second = FakeRpcServer.start()
        assertTrue(second.port > 0)
        assertEquals("http://127.0.0.1:${second.port}/", second.url.toString())
        assertEquals(0, TestHttp(second.url).rpc("getSlot").json["result"].longValue())

        second.stop()
        second.stop()

        val failure = runCatching { TestHttp(second.url).rpc("getSlot", timeout = Duration.ofSeconds(2)) }.exceptionOrNull()
        assertIs<ConnectException>(failure)
    }

    @Test
    fun `stop ends hanging calls`() {
        server.mode = FakeRpcMode.HANG
        val hanging = CompletableFuture.supplyAsync { runCatching { http.rpc("getSlot", timeout = Duration.ofSeconds(30)) } }
        waitUntil { server.requestCount("getSlot") == 1L }

        server.stop()

        val failure = hanging.get(10, TimeUnit.SECONDS).exceptionOrNull()
        assertTrue(failure is java.io.IOException, "Expected the hanging call to end with an error, but got $failure")
    }

    @Test
    fun `a snapshot with a bad slot is refused`() {
        assertFailsWith<IllegalArgumentException> { Snapshot(slot = -1, epoch = 0) }
    }

    private fun contextSlot(
        method: String,
        params: Any,
    ): Long {
        val reply = http.rpc(method, params)
        assertEquals(200, reply.status, reply.body)
        return reply.json["result"]["context"]["slot"].longValue()
    }

    /** Waits, at most 5 seconds, until the [condition] is true. */
    private fun waitUntil(condition: () -> Boolean) {
        val deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos()
        while (!condition()) {
            check(System.nanoTime() < deadline) { "The condition did not become true within 5 seconds." }
            Thread.onSpinWait()
        }
    }
}
