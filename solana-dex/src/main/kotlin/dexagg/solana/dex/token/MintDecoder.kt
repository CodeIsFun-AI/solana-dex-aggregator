package dexagg.solana.dex.token

import dexagg.solana.dex.keys.ProgramIds
import dexagg.solana.dex.keys.Pubkey

/**
 * The token data of a mint account (architecture.md 6.2).
 *
 * [transferFee] is `null` when the mint has no `TransferFeeConfig`. [tokenMetadataSymbol] is the raw symbol of the
 * Token-2022 `TokenMetadata` extension, or `null` when there is none; use [TokenSymbol.resolve] for the final symbol.
 */
data class MintData(
    val decimals: Int,
    val transferFee: TransferFeeConfig?,
    val tokenMetadataSymbol: String?,
)

private const val MINT_BASE_SIZE = 82
private const val ACCOUNT_TYPE_OFFSET = 165
private const val DECIMALS_OFFSET = 44
private const val INITIALIZED_OFFSET = 45
private const val ACCOUNT_TYPE_MINT = 1
private const val EXTENSION_TRANSFER_FEE_CONFIG = 1
private const val EXTENSION_TOKEN_METADATA = 19
private const val PUBKEY_SIZE = 32

/** Decodes mint accounts of SPL Token and Token-2022. Broken data gives a [TokenDecodeException]. */
object MintDecoder {
    /** Decodes the [data] of a mint account that is owned by [owner]. */
    fun decode(
        owner: Pubkey,
        data: ByteArray,
    ): MintData {
        val isToken2022 = owner == ProgramIds.TOKEN_2022
        if (!isToken2022 && owner != ProgramIds.SPL_TOKEN) {
            throw TokenDecodeException("The mint account is owned by $owner, not by a token program.")
        }
        if (data.size < MINT_BASE_SIZE) {
            throw TokenDecodeException("The mint account is too short: ${data.size} bytes, at least $MINT_BASE_SIZE are needed.")
        }
        if (!isToken2022 && data.size != MINT_BASE_SIZE) {
            throw TokenDecodeException("An SPL Token mint has $MINT_BASE_SIZE bytes, not ${data.size}.")
        }
        if (data[INITIALIZED_OFFSET].toInt() != 1) {
            throw TokenDecodeException("The mint account is not initialized.")
        }
        val decimals = data[DECIMALS_OFFSET].toInt() and 0xFF
        if (data.size == MINT_BASE_SIZE) return MintData(decimals, null, null)
        if (data.size <= ACCOUNT_TYPE_OFFSET) {
            throw TokenDecodeException("A Token-2022 mint with extensions has more than $ACCOUNT_TYPE_OFFSET bytes, not ${data.size}.")
        }
        if ((data[ACCOUNT_TYPE_OFFSET].toInt() and 0xFF) != ACCOUNT_TYPE_MINT) {
            throw TokenDecodeException("The account type byte is ${data[ACCOUNT_TYPE_OFFSET]}, not 1 (mint).")
        }
        return readExtensions(data, decimals)
    }

    private fun readExtensions(
        data: ByteArray,
        decimals: Int,
    ): MintData {
        var fee: TransferFeeConfig? = null
        var symbol: String? = null
        val reader = ByteReader(data, ACCOUNT_TYPE_OFFSET + 1, "The mint extension list")
        // Entries: type (u16), length (u16), value, as the Token-2022 program parses them (architecture.md 6.2).
        // One byte left is padding and ends the list. Type 0 ends it, whatever follows.
        while (true) {
            if (reader.remaining() <= 1) break
            val type = reader.u16()
            if (type == 0) break
            if (reader.remaining() < 2) {
                throw TokenDecodeException("Extension $type has no room for its length: ${reader.remaining()} bytes are left.")
            }
            val length = reader.u16()
            if (length > reader.remaining()) {
                throw TokenDecodeException("Extension $type has $length bytes, but ${reader.remaining()} bytes are left.")
            }
            val value = ByteReader(reader.bytes(length), 0, "Extension $type")
            when (type) {
                EXTENSION_TRANSFER_FEE_CONFIG -> if (fee == null) fee = readTransferFeeConfig(value)
                EXTENSION_TOKEN_METADATA -> if (symbol == null) symbol = readTokenMetadataSymbol(value)
            }
        }
        return MintData(decimals, fee, symbol)
    }

    private fun readTransferFeeConfig(value: ByteReader): TransferFeeConfig {
        value.skip(PUBKEY_SIZE * 2 + 8) // config authority, withdraw authority, withheld amount
        return TransferFeeConfig(readFee(value), readFee(value))
    }

    private fun readFee(value: ByteReader): TransferFee =
        TransferFee(epoch = value.u64(), maximumFee = value.u64(), basisPoints = value.u16())

    private fun readTokenMetadataSymbol(value: ByteReader): String {
        value.skip(PUBKEY_SIZE * 2) // update authority, mint
        value.string() // name
        return value.string()
    }
}
