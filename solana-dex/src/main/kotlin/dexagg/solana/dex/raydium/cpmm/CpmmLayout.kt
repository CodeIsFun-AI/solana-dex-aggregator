package dexagg.solana.dex.raydium.cpmm

import dexagg.solana.dex.keys.Pubkey
import java.math.BigInteger

/**
 * Byte offsets of the `PoolState` and `AmmConfig` accounts of `raydium-io/raydium-cp-swap` (`states/pool.rs`,
 * `states/config.rs`). Both start with an 8-byte Anchor discriminator. All numbers are little-endian.
 */
internal object CpmmLayout {
    const val POOL_SIZE = 637
    val POOL_TAG: ByteArray =
        byteArrayOf(0xf7.toByte(), 0xed.toByte(), 0xe3.toByte(), 0xf5.toByte(), 0xd7.toByte(), 0xc3.toByte(), 0xde.toByte(), 0x46)
    const val AMM_CONFIG = 8
    const val TOKEN_0_VAULT = 72
    const val TOKEN_1_VAULT = 104
    const val TOKEN_0_MINT = 168
    const val TOKEN_1_MINT = 200
    const val STATUS = 329
    const val PROTOCOL_FEES_0 = 341
    const val PROTOCOL_FEES_1 = 349
    const val FUND_FEES_0 = 357
    const val FUND_FEES_1 = 365
    const val OPEN_TIME = 373
    const val CREATOR_FEE_ON = 389
    const val ENABLE_CREATOR_FEE = 390
    const val CREATOR_FEES_0 = 397
    const val CREATOR_FEES_1 = 405

    /** The scan slice: vault 0, vault 1, lp mint, mint 0, mint 1 (5 keys). */
    const val KEYS_OFFSET = TOKEN_0_VAULT
    const val KEYS_LENGTH = 160
    const val SLICE_MINT_0 = TOKEN_0_MINT

    const val CONFIG_SIZE = 236
    val CONFIG_TAG: ByteArray =
        byteArrayOf(0xda.toByte(), 0xf4.toByte(), 0x21.toByte(), 0x68.toByte(), 0xcb.toByte(), 0xcb.toByte(), 0x2b.toByte(), 0x6f)
    const val CONFIG_TRADE_FEE_RATE = 12
    const val CONFIG_CREATOR_FEE_RATE = 108

    /** The u64 amount of a token account sits at byte 64, for both token programs. */
    const val TOKEN_AMOUNT = 64
    const val TOKEN_ACCOUNT_MIN_SIZE = 72
    const val TOKEN_ACCOUNT_MINT = 0

    fun u64(
        data: ByteArray,
        offset: Int,
    ): BigInteger = BigInteger(1, ByteArray(8) { data[offset + 7 - it] })

    fun key(
        data: ByteArray,
        offset: Int,
    ): Pubkey = Pubkey.fromBytes(data.copyOfRange(offset, offset + Pubkey.LENGTH))

    fun hasTag(
        data: ByteArray,
        tag: ByteArray,
    ): Boolean = data.size >= tag.size && tag.indices.all { data[it] == tag[it] }
}
