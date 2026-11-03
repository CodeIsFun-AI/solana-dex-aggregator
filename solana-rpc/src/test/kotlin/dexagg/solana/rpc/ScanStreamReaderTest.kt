package dexagg.solana.rpc

import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** SOLANADEXA-58: the JSON mapping of a streamed scan answer (architecture.md 4.1). */
class ScanStreamReaderTest {
    private fun item(
        key: String,
        data: ByteArray,
    ) = """{"pubkey":"$key","account":{"owner":"O","lamports":5,"executable":false,"data":["${Base64.getEncoder().encodeToString(
        data,
    )}","base64"],"rentEpoch":0}}"""

    private fun read(
        json: String,
        consumer: RecordingConsumer = RecordingConsumer(),
    ): Long = ScanStreamReader.read(json.byteInputStream(), consumer)

    @Test
    fun `reads context slot and accounts in answer order`() {
        val consumer = RecordingConsumer()
        val slot =
            read(
                """{"jsonrpc":"2.0","result":{"context":{"slot":77,"apiVersion":"2"},"value":[${item("A", byteArrayOf(1, 2))},${item(
                    "B",
                    byteArrayOf(),
                )}]},"id":1}""",
                consumer,
            )
        assertEquals(77L, slot)
        assertEquals(listOf("A", "B"), consumer.accounts.map { it.first })
        assertContentEquals(byteArrayOf(1, 2), consumer.accounts[0].second.data)
        assertEquals(5L, consumer.accounts[0].second.lamports)
    }

    @Test
    fun `accepts the context after the value`() {
        val consumer = RecordingConsumer()
        val slot = read("""{"result":{"value":[${item("A", byteArrayOf(9))}],"context":{"slot":5}},"id":1}""", consumer)
        assertEquals(5L, slot)
        assertEquals(1, consumer.accounts.size)
    }

    @Test
    fun `an error object is an RPC error with its code`() {
        val problem =
            assertFailsWith<AnswerProblem> { read("""{"jsonrpc":"2.0","error":{"code":-32602,"message":"no"},"id":1}""") }
        assertEquals(RpcErrorKind.RPC_ERROR, problem.kind)
        assertEquals(-32602, problem.rpcCode)
    }

    @Test
    fun `a body cut in the middle is a bad response and the earlier accounts were handed on`() {
        val consumer = RecordingConsumer()
        val cut = """{"result":{"context":{"slot":1},"value":[${item("A", byteArrayOf(1))},{"pubkey":"B","acc"""
        val problem = assertFailsWith<AnswerProblem> { read(cut, consumer) }
        assertEquals(RpcErrorKind.BAD_RESPONSE, problem.kind)
        assertEquals(1, consumer.accounts.size)
    }

    @Test
    fun `bad shapes are bad responses`() {
        listOf(
            "[]",
            """{"id":1}""",
            """{"result":{"context":{"slot":1},"value":{}}}""",
            """{"result":{"value":[]}}""",
            """{"result":{"context":{"slot":1}}}""",
            """{"result":{"context":{"slot":1},"value":[{"pubkey":"A"}]}}""",
            """{"result":{"context":{"slot":-1},"value":[]}}""",
            "",
        ).forEach { json ->
            val problem = assertFailsWith<AnswerProblem>(json) { read(json) }
            assertEquals(RpcErrorKind.BAD_RESPONSE, problem.kind, json)
        }
    }
}
