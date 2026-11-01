package dexagg.testsupport.fakerpc

import dexagg.testsupport.fakerpc.TestAddresses.SYSTEM_PROGRAM
import dexagg.testsupport.fakerpc.TestAddresses.TOKEN_2022_PROGRAM
import dexagg.testsupport.fakerpc.TestAddresses.TOKEN_PROGRAM
import dexagg.testsupport.fakerpc.TestAddresses.address
import dexagg.testsupport.fakerpc.TestAddresses.bytesOf
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import tools.jackson.databind.JsonNode
import java.util.Base64
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The six JSON-RPC methods: answer shapes (checked against the Solana documentation examples), filters, dataSlice, errors. */
class FakeRpcMethodsIntegrationTest {
    private val program = address(9)
    private val discriminatorA = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
    private val discriminatorB = byteArrayOf(8, 7, 6, 5, 4, 3, 2, 1)
    private val mint = address(20)
    private val otherMint = address(21)
    private val walletOwner = address(30)
    private val otherWalletOwner = address(31)

    private val plainAccount = FakeAccount(address(1), SYSTEM_PROGRAM, 5, false, ByteArray(10) { it.toByte() })
    private val poolA100 = FakeAccount(address(2), program, 2_000_000, false, data(100, discriminatorA))
    private val poolB100 = FakeAccount(address(3), program, 2_000_000, false, data(100, discriminatorB))
    private val poolA50 = FakeAccount(address(4), program, 1_000_000, false, data(50, discriminatorA))
    private val tokenAccount = FakeAccount(address(5), TOKEN_PROGRAM, 2_039_280, false, tokenData(165, mint, walletOwner))
    private val token2022Account = FakeAccount(address(6), TOKEN_2022_PROGRAM, 2_074_080, false, tokenData(170, mint, walletOwner))
    private val otherOwnerAccount = FakeAccount(address(7), TOKEN_PROGRAM, 2_039_280, false, tokenData(165, mint, otherWalletOwner))
    private val notTokenProgramAccount = FakeAccount(address(8), program, 2_039_280, false, tokenData(165, mint, walletOwner))
    private val otherMintAccount = FakeAccount(address(10), TOKEN_PROGRAM, 2_039_280, false, tokenData(165, otherMint, walletOwner))
    private val executableAccount = FakeAccount(address(11), SYSTEM_PROGRAM, 1, true, ByteArray(0))

    private lateinit var server: FakeRpcServer
    private lateinit var http: TestHttp

    @BeforeEach
    fun startServer() {
        val accounts =
            listOf(
                plainAccount,
                poolA100,
                poolB100,
                poolA50,
                tokenAccount,
                token2022Account,
                otherOwnerAccount,
                notTokenProgramAccount,
                otherMintAccount,
                executableAccount,
            )
        server = FakeRpcServer.start(Snapshot(slot = 1000, epoch = 7, accounts = accounts))
        http = TestHttp(server.url)
    }

    @AfterEach
    fun stopServer() {
        server.stop()
    }

    @Test
    fun `getSlot has the shape of the Solana example and gives the current slot`() {
        val reply = http.rpc("getSlot", listOf(mapOf("commitment" to "confirmed")))

        assertEquals(200, reply.status)
        assertSameShape(docsExample("getSlot"), reply.json)
        assertEquals(1000, reply.json["result"].longValue())
        assertEquals(1, reply.json["id"].intValue())
    }

    @Test
    fun `getEpochInfo has the shape of the Solana example and gives the snapshot epoch`() {
        val reply = http.rpc("getEpochInfo", listOf(mapOf("commitment" to "confirmed")))

        assertSameShape(docsExample("getEpochInfo"), reply.json)
        val result = reply.json["result"]
        assertEquals(7, result["epoch"].longValue())
        assertEquals(1000, result["absoluteSlot"].longValue())
        assertEquals(1000, result["slotIndex"].longValue())
        assertEquals(432_000, result["slotsInEpoch"].longValue())
    }

    @Test
    fun `getAccountInfo has the shape of the Solana example and gives the account`() {
        val reply = http.rpc("getAccountInfo", listOf(plainAccount.pubkey, base64Config()))

        assertEquals(200, reply.status)
        assertSameShape(docsExample("getAccountInfo"), reply.json)
        assertEquals(1000, reply.json["result"]["context"]["slot"].longValue())
        assertAccount(plainAccount, plainAccount.data, reply.json["result"]["value"])
    }

    @Test
    fun `getAccountInfo gives null for a missing account`() {
        val reply = http.rpc("getAccountInfo", listOf(address(99), base64Config()))

        assertEquals(1000, reply.json["result"]["context"]["slot"].longValue())
        assertTrue(reply.json["result"]["value"].isNull)
    }

    @Test
    fun `getAccountInfo gives the executable flag`() {
        val reply = http.rpc("getAccountInfo", listOf(executableAccount.pubkey, base64Config()))

        assertTrue(reply.json["result"]["value"]["executable"].booleanValue())
    }

    @Test
    fun `getAccountInfo with dataSlice gives only those bytes and the full space`() {
        val reply = http.rpc("getAccountInfo", listOf(plainAccount.pubkey, base64Config(dataSlice = mapOf("offset" to 2, "length" to 3))))

        assertAccount(plainAccount, byteArrayOf(2, 3, 4), reply.json["result"]["value"])
    }

    @Test
    fun `dataSlice past the end of the data gives the bytes that exist`() {
        val reply = http.rpc("getAccountInfo", listOf(plainAccount.pubkey, base64Config(dataSlice = mapOf("offset" to 8, "length" to 10))))
        assertAccount(plainAccount, byteArrayOf(8, 9), reply.json["result"]["value"])

        val beyond = http.rpc("getAccountInfo", listOf(plainAccount.pubkey, base64Config(dataSlice = mapOf("offset" to 20, "length" to 4))))
        assertAccount(plainAccount, ByteArray(0), beyond.json["result"]["value"])
    }

    @Test
    fun `getMultipleAccounts has the shape of the Solana example`() {
        val reply = http.rpc("getMultipleAccounts", listOf(listOf(plainAccount.pubkey, tokenAccount.pubkey), base64Config()))

        assertEquals(200, reply.status)
        assertSameShape(docsExample("getMultipleAccounts"), reply.json)
    }

    @Test
    fun `getMultipleAccounts gives one account or null per address in the same order`() {
        val reply =
            http.rpc(
                "getMultipleAccounts",
                listOf(
                    listOf(tokenAccount.pubkey, address(99), plainAccount.pubkey),
                    base64Config(
                        dataSlice =
                            mapOf(
                                "offset" to 0,
                                "length" to 4,
                            ),
                    ),
                ),
            )

        val values = reply.json["result"]["value"]
        assertEquals(1000, reply.json["result"]["context"]["slot"].longValue())
        assertEquals(3, values.size())
        assertAccount(tokenAccount, tokenAccount.data.copyOfRange(0, 4), values[0])
        assertTrue(values[1].isNull)
        assertAccount(plainAccount, plainAccount.data.copyOfRange(0, 4), values[2])
    }

    @Test
    fun `getProgramAccounts without context has the shape of the Solana example`() {
        val reply = http.rpc("getProgramAccounts", listOf(program, base64Config()))

        assertEquals(200, reply.status)
        assertSameShape(docsExample("getProgramAccounts"), reply.json)
    }

    @Test
    fun `getProgramAccounts with context has a context and a list of the Solana example elements`() {
        val reply = http.rpc("getProgramAccounts", listOf(program, base64Config(withContext = true)))

        val result = reply.json["result"]
        assertSameShape(docsExample("getAccountInfo")["result"]["context"], result["context"])
        assertEquals(1000, result["context"]["slot"].longValue())
        assertSameShape(docsExample("getProgramAccounts")["result"], result["value"])
        assertEquals(listOf(poolA100, poolB100, poolA50, notTokenProgramAccount).map { it.pubkey }.sorted(), pubkeys(result["value"]))
    }

    @Test
    fun `getProgramAccounts with a dataSize filter gives only accounts of that size`() {
        val reply = programAccounts(listOf(mapOf("dataSize" to 100)))

        assertEquals(listOf(poolA100.pubkey, poolB100.pubkey).sorted(), pubkeys(reply))
    }

    @Test
    fun `getProgramAccounts with a memcmp filter gives only accounts with those bytes`() {
        val reply = programAccounts(listOf(memcmp(0, discriminatorA)))

        assertEquals(listOf(poolA100.pubkey, poolA50.pubkey).sorted(), pubkeys(reply))
    }

    @Test
    fun `getProgramAccounts with memcmp at an offset and an explicit base58 encoding`() {
        val filter = mapOf("memcmp" to mapOf("offset" to 4, "bytes" to encodeBase58(byteArrayOf(4, 3, 2, 1)), "encoding" to "base58"))

        assertEquals(listOf(poolB100.pubkey), pubkeys(programAccounts(listOf(filter))))
    }

    @Test
    fun `getProgramAccounts with dataSize and memcmp gives accounts that match both`() {
        val reply = programAccounts(listOf(mapOf("dataSize" to 100), memcmp(0, discriminatorA)))

        assertEquals(listOf(poolA100.pubkey), pubkeys(reply))
    }

    @Test
    fun `getProgramAccounts memcmp past the end of the data matches nothing`() {
        assertEquals(emptyList(), pubkeys(programAccounts(listOf(memcmp(98, byteArrayOf(0, 0, 0))))))
    }

    @Test
    fun `getProgramAccounts with dataSlice gives only those bytes`() {
        val reply = programAccounts(listOf(mapOf("dataSize" to 50)), dataSlice = mapOf("offset" to 0, "length" to 8))

        assertEquals(listOf(poolA50.pubkey), pubkeys(reply))
        assertAccount(poolA50, discriminatorA, keyed(reply, poolA50.pubkey))
    }

    @Test
    fun `getProgramAccounts for a program with no accounts gives an empty list`() {
        val reply = http.rpc("getProgramAccounts", listOf(address(77), base64Config(withContext = true)))

        assertEquals(0, reply.json["result"]["value"].size())
    }

    @Test
    fun `getTokenAccountsByOwner has the shape of the Solana example`() {
        val reply = http.rpc("getTokenAccountsByOwner", listOf(walletOwner, mapOf("mint" to mint), base64Config()))

        assertEquals(200, reply.status)
        assertSameShape(docsExample("getTokenAccountsByOwner"), reply.json)
    }

    @Test
    fun `getTokenAccountsByOwner gives token program accounts with the mint and the owner in their first 64 bytes`() {
        val reply = http.rpc("getTokenAccountsByOwner", listOf(walletOwner, mapOf("mint" to mint), base64Config()))

        val value = reply.json["result"]["value"]
        assertEquals(1000, reply.json["result"]["context"]["slot"].longValue())
        assertEquals(listOf(tokenAccount.pubkey, token2022Account.pubkey).sorted(), pubkeys(value))
        assertAccount(tokenAccount, tokenAccount.data, keyed(value, tokenAccount.pubkey))
    }

    @Test
    fun `getTokenAccountsByOwner with dataSlice gives only those bytes`() {
        val config = base64Config(dataSlice = mapOf("offset" to 64, "length" to 8))
        val reply = http.rpc("getTokenAccountsByOwner", listOf(walletOwner, mapOf("mint" to mint), config))

        val value = reply.json["result"]["value"]
        assertAccount(token2022Account, token2022Account.data.copyOfRange(64, 72), keyed(value, token2022Account.pubkey))
    }

    @Test
    fun `an unknown method gets JSON-RPC error -32601`() {
        val reply = http.rpc("getBalance", listOf(plainAccount.pubkey))

        assertEquals(200, reply.status)
        assertEquals(-32601, reply.json["error"]["code"].intValue())
        assertEquals(1, reply.json["id"].intValue())
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            """{"method": "getAccountInfo", "params": ["not-base58-0OIl", {"encoding": "base64"}]}""",
            """{"method": "getAccountInfo", "params": ["1111", {"encoding": "base64"}]}""",
            """{"method": "getAccountInfo", "params": [12, {"encoding": "base64"}]}""",
            """{"method": "getAccountInfo", "params": []}""",
            """{"method": "getAccountInfo", "params": ["11111111111111111111111111111111", {"encoding": "base58"}]}""",
            """{"method": "getAccountInfo", "params": ["11111111111111111111111111111111", {"encoding": "jsonParsed"}]}""",
            """{"method": "getAccountInfo", "params": ["11111111111111111111111111111111", {"dataSlice": {"offset": -1, "length": 2}}]}""",
            """{"method": "getAccountInfo", "params": ["11111111111111111111111111111111", "base64"]}""",
            """{"method": "getAccountInfo", "params": {"pubkey": "11111111111111111111111111111111"}}""",
            """{"method": "getSlot", "params": [{}, {}]}""",
            """{"method": "getMultipleAccounts", "params": ["11111111111111111111111111111111"]}""",
            """{"method": "getProgramAccounts", "params": ["11111111111111111111111111111111", {"filters": [{"dataSize": -5}]}]}""",
            """{"method": "getProgramAccounts", "params": ["11111111111111111111111111111111", {"filters": [{"memcmp": {"offset": 0, "bytes": "0OIl"}}]}]}""",
            """{"method": "getProgramAccounts", "params": ["11111111111111111111111111111111", {"filters": [{"memcmp": {"offset": 0, "bytes": "AQID", "encoding": "base64"}}]}]}""",
            """{"method": "getProgramAccounts", "params": ["11111111111111111111111111111111", {"filters": [{"tokenAccountState": {}}]}]}""",
            """{"method": "getProgramAccounts", "params": ["11111111111111111111111111111111", {"filters": {"dataSize": 1}}]}""",
            """{"method": "getProgramAccounts", "params": ["11111111111111111111111111111111", {"withContext": "yes"}]}""",
            """{"method": "getTokenAccountsByOwner", "params": ["11111111111111111111111111111111", {"programId": "TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA"}]}""",
            """{"method": "getTokenAccountsByOwner", "params": ["11111111111111111111111111111111"]}""",
        ],
    )
    fun `bad parameters get JSON-RPC error -32602`(call: String) {
        val body = (mapper.readTree(call) as tools.jackson.databind.node.ObjectNode).put("jsonrpc", "2.0").put("id", 5)
        val reply = http.post("/", body.toString())

        assertEquals(200, reply.status)
        assertEquals(-32602, reply.json["error"]["code"].intValue(), reply.body)
        assertEquals(5, reply.json["id"].intValue())
    }

    @Test
    fun `getMultipleAccounts with more than 100 addresses gets JSON-RPC error -32602`() {
        val reply = http.rpc("getMultipleAccounts", listOf(List(101) { plainAccount.pubkey }, base64Config()))
        assertEquals(-32602, reply.json["error"]["code"].intValue())

        val hundred = http.rpc("getMultipleAccounts", listOf(List(100) { plainAccount.pubkey }, base64Config()))
        assertEquals(100, hundred.json["result"]["value"].size())
    }

    @Test
    fun `a body that is not JSON gets JSON-RPC error -32700, and a call without method gets -32600`() {
        val parseError = http.post("/", "{not json")
        assertEquals(-32700, parseError.json["error"]["code"].intValue())
        assertTrue(parseError.json["id"].isNull)

        val noMethod = http.post("/", """{"jsonrpc": "2.0", "id": 3}""")
        assertEquals(-32600, noMethod.json["error"]["code"].intValue())
        assertEquals(3, noMethod.json["id"].intValue())
    }

    @Test
    fun `a text id is given back as it is`() {
        val reply = http.post("/", """{"jsonrpc": "2.0", "id": "abc", "method": "getSlot"}""")

        assertEquals("abc", reply.json["id"].stringValue())
        assertEquals(1000, reply.json["result"].longValue())
    }

    @Test
    fun `an account put or removed from Kotlin is seen at once`() {
        val added = FakeAccount(address(40), program, 9, false, data(100, discriminatorA))
        server.putAccount(added)
        assertEquals(
            listOf(poolA100.pubkey, added.pubkey).sorted(),
            pubkeys(programAccounts(listOf(mapOf("dataSize" to 100), memcmp(0, discriminatorA)))),
        )

        val replaced = FakeAccount(poolA100.pubkey, program, 9, false, data(60, discriminatorA))
        server.putAccount(replaced)
        assertEquals(listOf(added.pubkey), pubkeys(programAccounts(listOf(mapOf("dataSize" to 100), memcmp(0, discriminatorA)))))

        assertTrue(server.removeAccount(added.pubkey))
        assertEquals(false, server.removeAccount(added.pubkey))
        assertEquals(emptyList(), pubkeys(programAccounts(listOf(mapOf("dataSize" to 100), memcmp(0, discriminatorA)))))
    }

    private fun programAccounts(
        filters: List<Map<String, Any>>,
        dataSlice: Map<String, Int>? = null,
    ): JsonNode {
        val reply =
            http.rpc(
                "getProgramAccounts",
                listOf(
                    program,
                    base64Config(withContext = true, dataSlice = dataSlice) + ("filters" to filters),
                ),
            )
        assertEquals(200, reply.status, reply.body)
        return reply.json["result"]["value"]
    }

    /** The pubkeys of a scan answer, sorted: Solana gives scan results in no fixed order. */
    private fun pubkeys(value: JsonNode): List<String> = value.values().map { it["pubkey"].stringValue() }.sorted()

    private fun keyed(
        value: JsonNode,
        pubkey: String,
    ): JsonNode = value.values().single { it["pubkey"].stringValue() == pubkey }["account"]

    private fun assertAccount(
        expected: FakeAccount,
        expectedData: ByteArray,
        actual: JsonNode,
    ) {
        assertEquals(listOf(base64(expectedData), "base64"), actual["data"].values().map { it.stringValue() })
        assertEquals(expected.owner, actual["owner"].stringValue())
        assertEquals(expected.lamports, actual["lamports"].longValue())
        assertEquals(expected.executable, actual["executable"].booleanValue())
        assertEquals(expected.data.size, actual["space"].intValue())
        assertTrue(Base64.getDecoder().decode(actual["data"][0].stringValue()).contentEquals(expectedData))
    }

    private fun base64Config(
        withContext: Boolean? = null,
        dataSlice: Map<String, Int>? = null,
    ): Map<String, Any> =
        buildMap {
            put("commitment", "confirmed")
            put("encoding", "base64")
            withContext?.let { put("withContext", it) }
            dataSlice?.let { put("dataSlice", it) }
        }

    private fun memcmp(
        offset: Int,
        bytes: ByteArray,
    ): Map<String, Any> = mapOf("memcmp" to mapOf("offset" to offset, "bytes" to encodeBase58(bytes)))

    private fun data(
        size: Int,
        start: ByteArray,
    ): ByteArray = ByteArray(size).also { start.copyInto(it) }

    private fun tokenData(
        size: Int,
        mint: String,
        owner: String,
    ): ByteArray =
        ByteArray(size) { (it % 7).toByte() }.also {
            bytesOf(mint).copyInto(it, 0)
            bytesOf(owner).copyInto(it, 32)
        }
}
