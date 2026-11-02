package dexagg.solana.dex.raydium.amm

import dexagg.solana.dex.keys.Pubkey
import java.math.BigInteger

/** Byte offsets of the `AmmInfo` account of `raydium-io/raydium-amm` (`state.rs`), all numbers little-endian. */
internal object AmmInfoLayout {
    const val SIZE = 752
    const val STATUS = 0
    const val SWAP_FEE_NUMERATOR = 176
    const val SWAP_FEE_DENOMINATOR = 184
    const val NEED_TAKE_PNL_COIN = 192
    const val NEED_TAKE_PNL_PC = 200
    const val POOL_OPEN_TIME = 224
    const val COIN_VAULT = 336
    const val PC_VAULT = 368
    const val COIN_MINT = 400
    const val PC_MINT = 432

    /** The scan slice: coin vault, pc vault, coin mint, pc mint (4 keys). */
    const val KEYS_OFFSET = COIN_VAULT
    const val KEYS_LENGTH = 128

    /** The u64 amount of a token account sits at byte 64, for both token programs. */
    const val TOKEN_AMOUNT = 64
    const val TOKEN_ACCOUNT_MIN_SIZE = 72
    const val TOKEN_ACCOUNT_MINT = 0

    fun u64(
        data: ByteArray,
        offset: Int,
    ): BigInteger {
        val big = ByteArray(8) { data[offset + 7 - it] }
        return BigInteger(1, big)
    }

    fun key(
        data: ByteArray,
        offset: Int,
    ): Pubkey = Pubkey.fromBytes(data.copyOfRange(offset, offset + Pubkey.LENGTH))
}
