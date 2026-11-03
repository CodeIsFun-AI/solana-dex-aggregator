package dexagg.solana.rpc

import tools.jackson.core.JacksonException
import tools.jackson.core.JsonParser
import tools.jackson.core.JsonToken
import java.io.InputStream

/**
 * Reads the 2xx answer of a scan as a stream (architecture.md 4.1 "Scans"). It hands each account to the consumer as
 * soon as it is read, and never holds the whole body or the whole list. Problems are [AnswerProblem]s.
 */
internal object ScanStreamReader {
    /**
     * Reads a scan answer from [body] and returns its context slot. Each item of `result.value` goes to [consumer].
     * An `error` object is [RpcErrorKind.RPC_ERROR]. A body that breaks, or is not the expected JSON, is
     * [RpcErrorKind.BAD_RESPONSE]; a read error of [body] itself (`java.io.IOException`) goes up to the caller.
     */
    fun read(
        body: InputStream,
        consumer: ScanConsumer,
    ): Long {
        try {
            RpcAnswerReader.mapper.createParser(body).use { parser ->
                return readRoot(parser, consumer)
            }
        } catch (e: JacksonException) {
            // A broken or cut body. A cause that is an IOException is a transport problem, not a bad answer.
            val io = generateSequence<Throwable>(e) { it.cause }.firstOrNull { it is java.io.IOException }
            if (io != null) throw io
            throw AnswerProblem(RpcErrorKind.BAD_RESPONSE, "the answer is not valid JSON (${e.javaClass.simpleName})")
        }
    }

    private fun readRoot(
        parser: JsonParser,
        consumer: ScanConsumer,
    ): Long {
        if (parser.nextToken() != JsonToken.START_OBJECT) throw bad("the answer is not a JSON object")
        var slot: Long? = null
        var sawValue = false
        var sawResult = false
        while (parser.nextToken() == JsonToken.PROPERTY_NAME) {
            val field = parser.currentName()
            parser.nextToken()
            when (field) {
                "error" -> {
                    val error = parser.readValueAsTree<tools.jackson.databind.JsonNode>()
                    if (error.isObject) throw RpcAnswerReader.rpcError(error)
                    parser.skipChildren()
                }

                "result" -> {
                    sawResult = true
                    if (parser.currentToken() != JsonToken.START_OBJECT) throw bad("the result is not an object")
                    val readResult = readResult(parser, consumer)
                    slot = readResult.first
                    sawValue = readResult.second
                }

                else -> {
                    parser.skipChildren()
                }
            }
        }
        if (!sawResult) throw bad("the answer has no result")
        if (!sawValue) throw bad("the value is not a list")
        return slot ?: throw bad("the result has no context")
    }

    /** Reads the `result` object; gives the context slot (if seen) and whether the value list was seen. */
    private fun readResult(
        parser: JsonParser,
        consumer: ScanConsumer,
    ): Pair<Long?, Boolean> {
        var slot: Long? = null
        var sawValue = false
        while (parser.nextToken() == JsonToken.PROPERTY_NAME) {
            val field = parser.currentName()
            parser.nextToken()
            when (field) {
                "context" -> {
                    slot = RpcAnswerReader.contextSlotOf(parser.readValueAsTree())
                }

                "value" -> {
                    if (parser.currentToken() != JsonToken.START_ARRAY) throw bad("the value is not a list")
                    while (true) {
                        val token = parser.nextToken() ?: throw bad("the answer ends inside the value list")
                        if (token == JsonToken.END_ARRAY) break
                        val (address, account) = RpcAnswerReader.scanItem(parser.readValueAsTree())
                        consumer.onAccount(address, account)
                    }
                    sawValue = true
                }

                else -> {
                    parser.skipChildren()
                }
            }
        }
        return slot to sawValue
    }

    private fun bad(detail: String) = AnswerProblem(RpcErrorKind.BAD_RESPONSE, detail)
}
