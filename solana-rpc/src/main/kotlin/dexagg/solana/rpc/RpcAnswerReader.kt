package dexagg.solana.rpc

import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.util.Base64

/** Why an answer is not a good result: the error [kind], a [detail] text, and the JSON-RPC error, if any. */
internal class AnswerProblem(
    val kind: RpcErrorKind,
    val detail: String,
    val rpcCode: Int? = null,
    val rpcMessage: String? = null,
) : Exception(detail)

/** Reads JSON-RPC answers into results (architecture.md 4.1). Every problem is an [AnswerProblem]. */
internal object RpcAnswerReader {
    val mapper: JsonMapper = JsonMapper.builder().build()

    /**
     * The `result` of an answer with HTTP [status] and [body]. An `error` object is [RpcErrorKind.RPC_ERROR] whatever
     * the status; any other non-2xx answer is [RpcErrorKind.HTTP_STATUS]; a 2xx answer with no `result` is
     * [RpcErrorKind.BAD_RESPONSE].
     */
    fun readResult(
        status: Int,
        body: ByteArray,
    ): JsonNode {
        val root =
            try {
                mapper.readTree(body)
            } catch (e: JacksonException) {
                null
            }
        val error = root?.takeIf { it.isObject }?.get("error")
        if (error != null && error.isObject) throw rpcError(error)
        if (status !in 200..299) throw AnswerProblem(RpcErrorKind.HTTP_STATUS, "HTTP status $status")
        if (root == null || !root.isObject) throw badResponse("the answer is not a JSON object")
        return root.get("result")?.takeIf { !it.isMissingNode } ?: throw badResponse("the answer has no result")
    }

    /** The problem for a JSON-RPC `error` object. */
    fun rpcError(error: JsonNode): AnswerProblem {
        val codeNode = error.get("code")
        val code = codeNode?.takeIf { it.isIntegralNumber && it.canConvertToInt() }?.intValue()
        val messageNode = error.get("message")
        val message = messageNode?.takeIf { it.isString }?.stringValue()
        return AnswerProblem(
            RpcErrorKind.RPC_ERROR,
            "JSON-RPC error ${code ?: "with no code"}: ${message ?: "no message"}",
            code,
            message,
        )
    }

    /** The address and account of one scan item (`{"pubkey": ..., "account": {...}}`). */
    fun scanItem(item: JsonNode): Pair<String, Account> {
        if (!item.isObject) throw badResponse("a scan item is not an object")
        val pubkey = item.get("pubkey")
        if (pubkey == null || !pubkey.isString) throw badResponse("a scan item has no pubkey")
        val account = item.get("account")
        if (account == null || !account.isObject) throw badResponse("a scan item has no account")
        return pubkey.stringValue() to account(account)
    }

    /** The context slot from a `context` object. */
    fun contextSlotOf(context: JsonNode?): Long {
        if (context == null || !context.isObject) throw badResponse("the result has no context")
        return nonNegativeLong(context.get("slot"), "context slot")
    }

    fun slot(result: JsonNode): Long = nonNegativeLong(result, "slot")

    fun epochInfo(result: JsonNode): EpochInfo {
        if (!result.isObject) throw badResponse("the epoch info is not an object")
        return EpochInfo(
            epoch = nonNegativeLong(result.get("epoch"), "epoch"),
            slotIndex = nonNegativeLong(result.get("slotIndex"), "slotIndex"),
            slotsInEpoch = nonNegativeLong(result.get("slotsInEpoch"), "slotsInEpoch"),
            absoluteSlot = nonNegativeLong(result.get("absoluteSlot"), "absoluteSlot"),
        )
    }

    fun accountResult(result: JsonNode): AccountResult {
        val slot = contextSlot(result)
        return AccountResult(slot, accountOrMissing(result.get("value")))
    }

    fun multipleAccounts(
        result: JsonNode,
        expectedCount: Int,
    ): MultipleAccountsResult {
        val slot = contextSlot(result)
        val values = result.get("value")
        if (values == null || !values.isArray) throw badResponse("the value is not a list")
        if (values.size() != expectedCount) throw badResponse("the answer has ${values.size()} accounts, not $expectedCount")
        return MultipleAccountsResult(slot, values.values().map(::accountOrMissing))
    }

    /** The context slot and the keyed accounts of a `getProgramAccounts` answer with context, in answer order. */
    fun programAccounts(result: JsonNode): Pair<Long, List<Pair<String, Account>>> {
        val slot = contextSlot(result)
        val values = result.get("value")
        if (values == null || !values.isArray) throw badResponse("the value is not a list")
        val accounts =
            values.values().map(::scanItem)
        return slot to accounts
    }

    private fun contextSlot(result: JsonNode): Long {
        if (!result.isObject) throw badResponse("the result is not an object")
        val context = result.get("context")
        if (context == null || !context.isObject) throw badResponse("the result has no context")
        return nonNegativeLong(context.get("slot"), "context slot")
    }

    private fun accountOrMissing(node: JsonNode?): Account? {
        if (node == null) throw badResponse("the account value is missing")
        if (node.isNull) return null
        return account(node)
    }

    private fun account(node: JsonNode): Account {
        if (!node.isObject) throw badResponse("an account is not an object")
        val owner = node.get("owner")
        if (owner == null || !owner.isString) throw badResponse("an account has no owner")
        val executable = node.get("executable")
        if (executable == null || !executable.isBoolean) throw badResponse("an account has no executable flag")
        return Account(
            owner = owner.stringValue(),
            lamports = nonNegativeLong(node.get("lamports"), "lamports"),
            executable = executable.booleanValue(),
            data = base64Data(node.get("data")),
        )
    }

    private fun base64Data(node: JsonNode?): ByteArray {
        if (node == null || !node.isArray || node.size() != 2) throw badResponse("account data is not [text, encoding]")
        val text = node.get(0)
        val encoding = node.get(1)
        if (!text.isString || !encoding.isString || encoding.stringValue() != "base64") {
            throw badResponse("account data is not base64")
        }
        return try {
            Base64.getDecoder().decode(text.stringValue())
        } catch (e: IllegalArgumentException) {
            throw badResponse("account data is not valid base64")
        }
    }

    private fun nonNegativeLong(
        node: JsonNode?,
        what: String,
    ): Long {
        if (node == null || !node.isIntegralNumber || !node.canConvertToLong() || node.longValue() < 0) {
            throw badResponse("$what is not a whole number, 0 or more")
        }
        return node.longValue()
    }

    private fun badResponse(detail: String) = AnswerProblem(RpcErrorKind.BAD_RESPONSE, detail)
}
