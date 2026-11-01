package dexagg.solana.rpc

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class RpcAnswerReaderTest {
    private fun result(
        json: String,
        status: Int = 200,
    ) = RpcAnswerReader.readResult(status, json.toByteArray())

    private fun problem(
        json: String,
        status: Int = 200,
    ) = assertFailsWith<AnswerProblem> { result(json, status) }

    private val accountJson =
        """{"data":["AQID","base64"],"executable":false,"lamports":7,"owner":"11111111111111111111111111111111","rentEpoch":0,"space":3}"""

    @Test
    fun `an error object is RPC_ERROR whatever the HTTP status`() {
        val inForbidden = problem("""{"jsonrpc":"2.0","error":{"code":-32602,"message":"Refused"},"id":1}""", 403)
        assertEquals(RpcErrorKind.RPC_ERROR, inForbidden.kind)
        assertEquals(-32602, inForbidden.rpcCode)
        assertEquals("Refused", inForbidden.rpcMessage)
        val inOk = problem("""{"jsonrpc":"2.0","error":{"code":429,"message":"Too many requests"},"id":1}""")
        assertEquals(RpcErrorKind.RPC_ERROR, inOk.kind)
        assertEquals(429, inOk.rpcCode)
    }

    @Test
    fun `a non-2xx answer without an error object is HTTP_STATUS`() {
        assertEquals(RpcErrorKind.HTTP_STATUS, problem("", 503).kind)
        assertEquals(RpcErrorKind.HTTP_STATUS, problem("<html>Too many</html>", 429).kind)
        assertEquals(RpcErrorKind.HTTP_STATUS, problem("""{"message":"no"}""", 500).kind)
        assertEquals(RpcErrorKind.HTTP_STATUS, problem("""{"error":"text, not an object"}""", 502).kind)
    }

    @Test
    fun `a 2xx answer that is not the expected JSON is BAD_RESPONSE`() {
        assertEquals(RpcErrorKind.BAD_RESPONSE, problem("not json").kind)
        assertEquals(RpcErrorKind.BAD_RESPONSE, problem("").kind)
        assertEquals(RpcErrorKind.BAD_RESPONSE, problem("[1,2]").kind)
        assertEquals(RpcErrorKind.BAD_RESPONSE, problem("""{"jsonrpc":"2.0","id":1}""").kind)
    }

    @Test
    fun `reads a slot and rejects a bad one`() {
        assertEquals(42L, RpcAnswerReader.slot(result("""{"result":42}""")))
        assertEquals(RpcErrorKind.BAD_RESPONSE, assertFailsWith<AnswerProblem> { RpcAnswerReader.slot(result("""{"result":"42"}""")) }.kind)
        assertEquals(RpcErrorKind.BAD_RESPONSE, assertFailsWith<AnswerProblem> { RpcAnswerReader.slot(result("""{"result":-1}""")) }.kind)
    }

    @Test
    fun `reads epoch info`() {
        val info =
            RpcAnswerReader.epochInfo(
                result("""{"result":{"absoluteSlot":166598,"blockHeight":166500,"epoch":27,"slotIndex":2790,"slotsInEpoch":8192}}"""),
            )
        assertEquals(EpochInfo(epoch = 27, slotIndex = 2790, slotsInEpoch = 8192, absoluteSlot = 166598), info)
        assertFailsWith<AnswerProblem> { RpcAnswerReader.epochInfo(result("""{"result":{"epoch":27}}""")) }
    }

    @Test
    fun `reads an account and a missing account`() {
        val found = RpcAnswerReader.accountResult(result("""{"result":{"context":{"slot":9},"value":$accountJson}}"""))
        assertEquals(9L, found.contextSlot)
        assertEquals("11111111111111111111111111111111", found.account!!.owner)
        assertEquals(7L, found.account.lamports)
        assertContentEquals(byteArrayOf(1, 2, 3), found.account.data)
        val missing = RpcAnswerReader.accountResult(result("""{"result":{"context":{"slot":9},"value":null}}"""))
        assertNull(missing.account)
    }

    @Test
    fun `rejects broken accounts`() {
        val broken =
            listOf(
                """{"context":{"slot":9}}""",
                """{"value":null}""",
                """{"context":{"slot":9},"value":{"owner":"x","lamports":1,"executable":false,"data":["AQID","base58"]}}""",
                """{"context":{"slot":9},"value":{"owner":"x","lamports":1,"executable":false,"data":["%%%","base64"]}}""",
                """{"context":{"slot":9},"value":{"owner":"x","lamports":1,"data":["AQID","base64"]}}""",
                """{"context":{"slot":9},"value":{"lamports":1,"executable":false,"data":["AQID","base64"]}}""",
            )
        broken.forEach { body ->
            val problem = assertFailsWith<AnswerProblem>(body) { RpcAnswerReader.accountResult(result("""{"result":$body}""")) }
            assertEquals(RpcErrorKind.BAD_RESPONSE, problem.kind)
        }
    }

    @Test
    fun `reads multiple accounts in order and checks the count`() {
        val answer =
            RpcAnswerReader.multipleAccounts(result("""{"result":{"context":{"slot":5},"value":[null,$accountJson]}}"""), 2)
        assertEquals(5L, answer.contextSlot)
        assertNull(answer.accounts[0])
        assertEquals(7L, answer.accounts[1]!!.lamports)
        assertFailsWith<AnswerProblem> {
            RpcAnswerReader.multipleAccounts(result("""{"result":{"context":{"slot":5},"value":[null]}}"""), 2)
        }
    }

    @Test
    fun `reads scan accounts in order`() {
        val (slot, accounts) =
            RpcAnswerReader.programAccounts(
                result(
                    """{"result":{"context":{"slot":3},"value":[{"pubkey":"B","account":$accountJson},{"pubkey":"A","account":$accountJson}]}}""",
                ),
            )
        assertEquals(3L, slot)
        assertEquals(listOf("B", "A"), accounts.map { it.first })
        assertFailsWith<AnswerProblem> {
            RpcAnswerReader.programAccounts(result("""{"result":{"context":{"slot":3},"value":[{"account":$accountJson}]}}"""))
        }
        // An answer without context (withContext not used) is not the expected shape.
        assertFailsWith<AnswerProblem> { RpcAnswerReader.programAccounts(result("""{"result":[]}""")) }
    }
}
