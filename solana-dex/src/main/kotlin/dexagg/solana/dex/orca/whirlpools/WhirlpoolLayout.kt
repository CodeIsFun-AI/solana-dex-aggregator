package dexagg.solana.dex.orca.whirlpools

import dexagg.solana.dex.keys.Pubkey
import java.math.BigInteger

/**
 * Byte offsets of the accounts of `orca-so/whirlpools` (`state/whirlpool.rs`, `state/tick.rs`,
 * `state/oracle.rs`). Every account starts with an 8-byte Anchor discriminator. All numbers are little-endian.
 * The structs are packed, so there is no padding between fields.
 */
internal object WhirlpoolLayout {
    const val POOL_SIZE = 653
    val POOL_TAG: ByteArray = tag(0x3f, 0x95, 0xd1, 0x0c, 0xe1, 0x80, 0x63, 0x09)
    const val POOL_CONFIG = 8
    const val POOL_TICK_SPACING = 41
    const val POOL_FEE_TIER_INDEX = 43
    const val POOL_FEE_RATE = 45
    const val POOL_PROTOCOL_FEE_RATE = 47
    const val POOL_LIQUIDITY = 49
    const val POOL_SQRT_PRICE = 65
    const val POOL_TICK_CURRENT = 81
    const val POOL_MINT_A = 101
    const val POOL_VAULT_A = 133
    const val POOL_MINT_B = 181
    const val POOL_VAULT_B = 213

    /** The scan slice: from mint A to the end of vault B (mint A, vault A, fee growth A, mint B, vault B). */
    const val KEYS_OFFSET = POOL_MINT_A
    const val KEYS_LENGTH = POOL_VAULT_B + Pubkey.LENGTH - POOL_MINT_A

    const val TICKS_PER_ARRAY = 88

    /** The fixed tick array: tag, start index, 88 ticks of 113 bytes, pool. */
    const val FIXED_ARRAY_SIZE = 9988
    val FIXED_ARRAY_TAG: ByteArray = tag(0x45, 0x61, 0xbd, 0xbe, 0x6e, 0x07, 0x42, 0xbb)
    const val ARRAY_START_INDEX = 8
    const val FIXED_ARRAY_TICKS = 12
    const val FIXED_TICK_SIZE = 113
    const val FIXED_ARRAY_POOL = 9956
    const val FIXED_TICK_INITIALIZED = 0
    const val FIXED_TICK_LIQUIDITY_NET = 1

    /**
     * The dynamic tick array: tag, start index, pool, a 16-byte bitmap, then 88 ticks. An empty tick is 1 byte (tag 0);
     * an initialized tick is 113 bytes (tag 1, then the 112 bytes of tick data).
     */
    val DYNAMIC_ARRAY_TAG: ByteArray = tag(0x11, 0xd8, 0xf6, 0x8e, 0xe1, 0xc7, 0xda, 0x38)
    const val DYNAMIC_ARRAY_POOL = 12
    const val DYNAMIC_ARRAY_TICKS = 60
    const val DYNAMIC_TICK_LIQUIDITY_NET = 1

    const val ORACLE_SIZE = 254
    val ORACLE_TAG: ByteArray = tag(0x8b, 0xc2, 0x83, 0xb3, 0x8c, 0xb3, 0xe5, 0xf4)
    const val ORACLE_POOL = 8
    const val ORACLE_TRADE_ENABLE_TIMESTAMP = 40
    const val ORACLE_CONSTANTS = 48
    const val ORACLE_VARIABLES = 82

    private fun tag(vararg values: Int): ByteArray = ByteArray(values.size) { values[it].toByte() }

    fun u16(
        data: ByteArray,
        offset: Int,
    ): Int = (data[offset].toInt() and 0xff) or ((data[offset + 1].toInt() and 0xff) shl 8)

    fun u32(
        data: ByteArray,
        offset: Int,
    ): Long = leUnsigned(data, offset, 4).toLong()

    fun i32(
        data: ByteArray,
        offset: Int,
    ): Int = u32(data, offset).toInt()

    fun u64(
        data: ByteArray,
        offset: Int,
    ): BigInteger = leUnsigned(data, offset, 8)

    fun i64(
        data: ByteArray,
        offset: Int,
    ): Long = u64(data, offset).toLong()

    fun u128(
        data: ByteArray,
        offset: Int,
    ): BigInteger = leUnsigned(data, offset, 16)

    fun i128(
        data: ByteArray,
        offset: Int,
    ): BigInteger = BigInteger(ByteArray(16) { data[offset + 15 - it] })

    /** A little-endian unsigned number of [length] bytes. */
    fun leUnsigned(
        data: ByteArray,
        offset: Int,
        length: Int,
    ): BigInteger = BigInteger(1, ByteArray(length) { data[offset + length - 1 - it] })

    fun key(
        data: ByteArray,
        offset: Int,
    ): Pubkey = Pubkey.fromBytes(data.copyOfRange(offset, offset + Pubkey.LENGTH))

    fun hasTag(
        data: ByteArray,
        tag: ByteArray,
    ): Boolean = data.size >= tag.size && tag.indices.all { data[it] == tag[it] }
}
