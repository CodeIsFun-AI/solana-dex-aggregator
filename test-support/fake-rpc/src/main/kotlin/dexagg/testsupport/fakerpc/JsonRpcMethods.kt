package dexagg.testsupport.fakerpc

import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import java.math.BigInteger
import java.util.Base64

/** A JSON-RPC error answer: its code and message. */
internal class JsonRpcError(
    val code: Int,
    override val message: String,
) : RuntimeException(message)

/**
 * The JSON-RPC methods of the fake server, with Solana's request and answer shapes. Encoding is always `base64`.
 */
internal class JsonRpcMethods(
    private val state: FakeRpcState,
) {
    fun call(
        method: String,
        params: JsonNode?,
    ): JsonNode {
        val paramList = paramList(params)
        val slot = state.slot
        return when (method) {
            "getSlot" -> getSlot(paramList, slot)
            "getEpochInfo" -> getEpochInfo(paramList, slot)
            "getAccountInfo" -> getAccountInfo(paramList, slot)
            "getMultipleAccounts" -> getMultipleAccounts(paramList, slot)
            "getProgramAccounts" -> getProgramAccounts(paramList, slot)
            "getTokenAccountsByOwner" -> getTokenAccountsByOwner(paramList, slot)
            else -> throw JsonRpcError(METHOD_NOT_FOUND, "Method not found")
        }
    }

    private fun getSlot(
        params: List<JsonNode>,
        slot: Long,
    ): JsonNode {
        checkParamCount(params, 1)
        config(params, 0)
        return Json.mapper.nodeFactory.numberNode(slot)
    }

    private fun getEpochInfo(
        params: List<JsonNode>,
        slot: Long,
    ): JsonNode {
        checkParamCount(params, 1)
        config(params, 0)
        return Json.mapper.createObjectNode().apply {
            put("absoluteSlot", slot)
            put("blockHeight", slot)
            put("epoch", state.epoch)
            put("slotIndex", slot % SLOTS_IN_EPOCH)
            put("slotsInEpoch", SLOTS_IN_EPOCH)
            put("transactionCount", 0L)
        }
    }

    private fun getAccountInfo(
        params: List<JsonNode>,
        slot: Long,
    ): JsonNode {
        checkParamCount(params, 2)
        val pubkey = address(params.getOrNull(0), "pubkey")
        val options = AccountOptions.from(config(params, 1))
        return withContext(slot, accountOrNull(state.account(pubkey), options))
    }

    private fun getMultipleAccounts(
        params: List<JsonNode>,
        slot: Long,
    ): JsonNode {
        checkParamCount(params, 2)
        val pubkeys = addressList(params.getOrNull(0))
        val options = AccountOptions.from(config(params, 1))
        val values = Json.mapper.createArrayNode()
        pubkeys.forEach { values.add(accountOrNull(state.account(it), options)) }
        return withContext(slot, values)
    }

    private fun getProgramAccounts(
        params: List<JsonNode>,
        slot: Long,
    ): JsonNode {
        checkParamCount(params, 2)
        val programId = address(params.getOrNull(0), "program id")
        val config = config(params, 1)
        val options = AccountOptions.from(config)
        val filters = filters(config?.get("filters"))
        val withContext = config?.get("withContext")
        if (withContext != null && !withContext.isNull && !withContext.isBoolean) {
            throw invalidParams("withContext must be true or false")
        }
        val values = Json.mapper.createArrayNode()
        state
            .accounts()
            .filter { account -> account.owner == programId && filters.all { it.matches(account) } }
            .forEach { values.add(keyedAccount(it, options)) }
        return if (withContext?.booleanValue() == true) withContext(slot, values) else values
    }

    private fun getTokenAccountsByOwner(
        params: List<JsonNode>,
        slot: Long,
    ): JsonNode {
        checkParamCount(params, 3)
        val owner = address(params.getOrNull(0), "owner")
        val ownerBytes = Base58.decodeAddress(owner)!!
        val tokenFilter = params.getOrNull(1)
        if (tokenFilter == null || !tokenFilter.isObject || tokenFilter.size() != 1 || tokenFilter.get("mint") == null) {
            throw invalidParams("Invalid param: the token account filter must be {\"mint\": <address>}")
        }
        val mintBytes = Base58.decodeAddress(address(tokenFilter.get("mint"), "mint"))!!
        val options = AccountOptions.from(config(params, 2))
        val values = Json.mapper.createArrayNode()
        state
            .accounts()
            .filter { account ->
                account.owner in TOKEN_PROGRAMS &&
                    account.dataMatches(0, mintBytes) &&
                    account.dataMatches(Base58.ADDRESS_SIZE, ownerBytes)
            }.forEach { values.add(keyedAccount(it, options)) }
        return withContext(slot, values)
    }

    private fun withContext(
        slot: Long,
        value: JsonNode,
    ): JsonNode =
        Json.mapper.createObjectNode().apply {
            putObject("context").apply {
                put("apiVersion", API_VERSION)
                put("slot", slot)
            }
            set("value", value)
        }

    internal fun keyedAccount(
        account: FakeAccount,
        options: AccountOptions,
    ): JsonNode =
        Json.mapper.createObjectNode().apply {
            put("pubkey", account.pubkey)
            set("account", accountNode(account, options))
        }

    private fun accountOrNull(
        account: FakeAccount?,
        options: AccountOptions,
    ): JsonNode = if (account == null) Json.mapper.nullNode() else accountNode(account, options)

    private fun accountNode(
        account: FakeAccount,
        options: AccountOptions,
    ): ObjectNode {
        val bytes = options.dataSlice?.let { account.dataSlice(it.offset, it.length) } ?: account.rawData()
        return Json.mapper.createObjectNode().apply {
            putArray("data").apply {
                add(Base64.getEncoder().encodeToString(bytes))
                add("base64")
            }
            put("executable", account.executable)
            put("lamports", account.lamports)
            put("owner", account.owner)
            put("rentEpoch", RENT_EPOCH)
            put("space", account.dataSize)
        }
    }

    internal class DataSlice(
        val offset: Int,
        val length: Int,
    )

    internal class AccountOptions(
        val dataSlice: DataSlice?,
    ) {
        companion object {
            fun from(config: JsonNode?): AccountOptions {
                val encoding = config?.get("encoding")
                if (encoding != null && !encoding.isNull && !(encoding.isString && encoding.stringValue() == "base64")) {
                    throw invalidParams("Invalid param: the fake server supports only encoding base64")
                }
                val slice = config?.get("dataSlice")
                if (slice == null || slice.isNull) return AccountOptions(null)
                if (!slice.isObject) throw invalidParams("Invalid param: dataSlice must be {\"offset\": n, \"length\": n}")
                return AccountOptions(
                    DataSlice(
                        nonNegativeInt(slice.get("offset"), "dataSlice offset"),
                        nonNegativeInt(slice.get("length"), "dataSlice length"),
                    ),
                )
            }
        }
    }

    internal fun interface AccountFilter {
        fun matches(account: FakeAccount): Boolean
    }

    internal fun filters(node: JsonNode?): List<AccountFilter> {
        if (node == null || node.isNull) return emptyList()
        if (!node.isArray) throw invalidParams("Invalid param: filters must be a list")
        return node.values().map(::filter)
    }

    private fun filter(node: JsonNode): AccountFilter {
        if (!node.isObject || node.size() != 1) throw invalidParams("Invalid param: each filter must have one of dataSize or memcmp")
        node.get("dataSize")?.let { sizeNode ->
            val size = nonNegativeLong(sizeNode, "dataSize")
            return AccountFilter { it.dataSize.toLong() == size }
        }
        val memcmp = node.get("memcmp") ?: throw invalidParams("Invalid param: each filter must have one of dataSize or memcmp")
        if (!memcmp.isObject) throw invalidParams("Invalid param: memcmp must be {\"offset\": n, \"bytes\": <base58>}")
        val offset = nonNegativeInt(memcmp.get("offset"), "memcmp offset")
        val encoding = memcmp.get("encoding")
        if (encoding != null && !encoding.isNull && !(encoding.isString && encoding.stringValue() == "base58")) {
            throw invalidParams("Invalid param: the fake server supports only memcmp bytes as base58")
        }
        val bytesNode = memcmp.get("bytes")
        if (bytesNode == null || !bytesNode.isString) throw invalidParams("Invalid param: memcmp bytes must be a base58 text")
        val bytes = Base58.decode(bytesNode.stringValue()) ?: throw invalidParams("Invalid param: memcmp bytes are not base58")
        return AccountFilter { it.dataMatches(offset, bytes) }
    }

    private fun addressList(node: JsonNode?): List<String> {
        if (node == null || !node.isArray) throw invalidParams("Invalid param: the first parameter must be a list of addresses")
        if (node.size() > MAX_MULTIPLE_ACCOUNTS) throw invalidParams("Too many inputs provided; max $MAX_MULTIPLE_ACCOUNTS")
        return node.values().map { address(it, "pubkey") }
    }

    companion object {
        const val METHOD_NOT_FOUND = -32601
        const val INVALID_PARAMS = -32602
        const val MAX_MULTIPLE_ACCOUNTS = 100
        private const val SLOTS_IN_EPOCH = 432_000L
        private const val API_VERSION = "3.1.8"
        private val RENT_EPOCH = BigInteger("18446744073709551615")
        private val TOKEN_PROGRAMS =
            setOf(
                "TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA",
                "TokenzQdBNbLqP5VEhdkAS6EPFLC1PHnBqCXEpPxuEb",
            )

        private fun invalidParams(message: String) = JsonRpcError(INVALID_PARAMS, message)

        private fun paramList(params: JsonNode?): List<JsonNode> =
            when {
                params == null || params.isNull -> emptyList()
                params.isArray -> params.values().toList()
                else -> throw invalidParams("Invalid params: params must be a list")
            }

        private fun checkParamCount(
            params: List<JsonNode>,
            max: Int,
        ) {
            if (params.size > max) throw invalidParams("Invalid params: too many parameters, at most $max")
        }

        private fun config(
            params: List<JsonNode>,
            index: Int,
        ): JsonNode? {
            val node = params.getOrNull(index) ?: return null
            if (node.isNull) return null
            if (!node.isObject) throw invalidParams("Invalid params: the configuration must be an object")
            return node
        }

        private fun address(
            node: JsonNode?,
            what: String,
        ): String {
            if (node == null || !node.isString) throw invalidParams("Invalid param: $what must be a base58 address")
            val text = node.stringValue()
            if (Base58.decodeAddress(text) == null) throw invalidParams("Invalid param: $what '$text' is not a base58 address of 32 bytes")
            return text
        }

        /** Number of addresses in a `getMultipleAccounts` call, or `null` when its first parameter is not a list. */
        fun multipleAccountsCount(params: JsonNode?): Int? =
            params
                ?.takeIf { it.isArray }
                ?.get(0)
                ?.takeIf { it.isArray }
                ?.size()

        private fun nonNegativeLong(
            node: JsonNode?,
            what: String,
        ): Long {
            if (node == null || !node.isIntegralNumber || !node.canConvertToLong() || node.longValue() < 0) {
                throw invalidParams("Invalid param: $what must be a whole number, 0 or more")
            }
            return node.longValue()
        }

        private fun nonNegativeInt(
            node: JsonNode?,
            what: String,
        ): Int {
            val value = nonNegativeLong(node, what)
            if (value > Int.MAX_VALUE) throw invalidParams("Invalid param: $what is too large")
            return value.toInt()
        }
    }
}
