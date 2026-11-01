package dexagg.testsupport.fakerpc

import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64

/**
 * The start state of a fake server: its slot, its epoch, and its accounts (architecture.md 4.4).
 *
 * File format (JSON): `{"slot": 1000, "epoch": 5, "accounts": [{"pubkey": "...", "owner": "...",
 * "lamports": 1, "executable": false, "data": "<base64>"}]}`.
 */
data class Snapshot(
    val slot: Long,
    val epoch: Long,
    val accounts: List<FakeAccount> = emptyList(),
) {
    init {
        require(slot >= 0) { "Snapshot slot must be 0 or more." }
        require(epoch >= 0) { "Snapshot epoch must be 0 or more." }
    }

    companion object {
        /** Slot 0, epoch 0, and no accounts. */
        val EMPTY = Snapshot(slot = 0, epoch = 0)

        /** Reads a snapshot file. Throws [IllegalArgumentException] when the file is not a valid snapshot. */
        fun load(path: Path): Snapshot = parse(Files.readString(path))

        /** Reads a snapshot from its JSON text. Throws [IllegalArgumentException] when it is not a valid snapshot. */
        fun parse(json: String): Snapshot {
            val root =
                try {
                    Json.mapper.readTree(json)
                } catch (e: JacksonException) {
                    throw IllegalArgumentException("Snapshot is not valid JSON: ${e.originalMessage}", e)
                }
            require(root != null && root.isObject) { "Snapshot must be a JSON object." }
            return Snapshot(
                slot = Json.requiredLong(root, "slot", "Snapshot"),
                epoch = Json.requiredLong(root, "epoch", "Snapshot"),
                accounts = accountsFromJson(root.get("accounts") ?: Json.mapper.createArrayNode()),
            )
        }

        internal fun accountsFromJson(node: JsonNode): List<FakeAccount> {
            require(node.isArray) { "Accounts must be a JSON list." }
            return node.values().map(::accountFromJson)
        }

        private fun accountFromJson(node: JsonNode): FakeAccount {
            require(node.isObject) { "Each account must be a JSON object." }
            val dataText = Json.requiredString(node, "data", "Account")
            val data =
                try {
                    Base64.getDecoder().decode(dataText)
                } catch (e: IllegalArgumentException) {
                    throw IllegalArgumentException("Account field 'data' is not base64.", e)
                }
            val executable = node.get("executable")
            require(executable != null && executable.isBoolean) { "Account field 'executable' must be true or false." }
            return FakeAccount(
                pubkey = Json.requiredString(node, "pubkey", "Account"),
                owner = Json.requiredString(node, "owner", "Account"),
                lamports = Json.requiredLong(node, "lamports", "Account"),
                executable = executable.booleanValue(),
                data = data,
            )
        }
    }
}
