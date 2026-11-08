package dexagg.solana.dex.meteora.dlmm

import dexagg.solana.dex.keys.Pubkey
import java.math.BigInteger

/**
 * Byte offsets of the accounts of the Meteora DLMM program (`MeteoraAg/dlmm-sdk`, `state/lb_pair.rs`, `state/bin.rs`,
 * `state/bin_array_bitmap_extension.rs`). Every account starts with an 8-byte Anchor discriminator. All numbers are
 * little-endian. The structs are packed, so there is no padding between fields except the named padding.
 */
internal object DlmmLayout {
    const val PAIR_SIZE = 904
    val PAIR_TAG: ByteArray = tag(0x21, 0x0b, 0x31, 0x62, 0xb5, 0x65, 0xb1, 0x0d)

    // StaticParameters, 32 bytes.
    const val PAIR_BASE_FACTOR = 8
    const val PAIR_FILTER_PERIOD = 10
    const val PAIR_DECAY_PERIOD = 12
    const val PAIR_REDUCTION_FACTOR = 14
    const val PAIR_VARIABLE_FEE_CONTROL = 16
    const val PAIR_MAX_VOLATILITY_ACCUMULATOR = 20
    const val PAIR_MIN_BIN_ID = 24
    const val PAIR_MAX_BIN_ID = 28
    const val PAIR_PROTOCOL_SHARE = 32
    const val PAIR_BASE_FEE_POWER_FACTOR = 34

    /** `StaticParameters.function_type`: 0 undetermined, 1 liquidity mining, 2 limit order (SDK 1.9.14). */
    const val PAIR_FUNCTION_TYPE = 35

    /** `StaticParameters.collect_fee_mode`: 0 fee from the input, 1 "only Y" (SDK 1.9.14). */
    const val PAIR_COLLECT_FEE_MODE = 36

    // VariableParameters, 32 bytes.
    const val PAIR_VOLATILITY_ACCUMULATOR = 40
    const val PAIR_VOLATILITY_REFERENCE = 44
    const val PAIR_INDEX_REFERENCE = 48
    const val PAIR_LAST_UPDATE_TIMESTAMP = 56

    const val PAIR_TYPE = 75
    const val PAIR_ACTIVE_ID = 76
    const val PAIR_BIN_STEP = 80
    const val PAIR_STATUS = 82
    const val PAIR_ACTIVATION_TYPE = 86
    const val PAIR_MINT_X = 88
    const val PAIR_MINT_Y = 120
    const val PAIR_RESERVE_X = 152
    const val PAIR_RESERVE_Y = 184
    const val PAIR_BIN_ARRAY_BITMAP = 584
    const val PAIR_BITMAP_WORDS = 16
    const val PAIR_ACTIVATION_POINT = 816

    /** `reward_infos[0].mint` and `reward_infos[1].mint`; the default address means "no reward". */
    const val PAIR_REWARD_0_MINT = 264
    const val PAIR_REWARD_1_MINT = 408

    /** The scan slice: from mint X to the end of reserve Y (mint X, mint Y, reserve X, reserve Y). */
    const val KEYS_OFFSET = PAIR_MINT_X
    const val KEYS_LENGTH = PAIR_RESERVE_Y + Pubkey.LENGTH - PAIR_MINT_X

    /** The bitmap extension: tag, pair, 12 positive rows and 12 negative rows of 512 bits (8 words). */
    const val EXTENSION_SIZE = 1576
    val EXTENSION_TAG: ByteArray = tag(0x50, 0x6f, 0x7c, 0x71, 0x37, 0xed, 0x12, 0x05)
    const val EXTENSION_PAIR = 8
    const val EXTENSION_POSITIVE = 40
    const val EXTENSION_ROWS = 12
    const val EXTENSION_ROW_BYTES = 64
    const val EXTENSION_NEGATIVE = EXTENSION_POSITIVE + EXTENSION_ROWS * EXTENSION_ROW_BYTES

    /** The bin array: tag, index (i64), version, 7 padding bytes, pair, then 70 bins of 144 bytes. */
    const val BIN_ARRAY_SIZE = 10136
    val BIN_ARRAY_TAG: ByteArray = tag(0x5c, 0x8e, 0x5c, 0xdc, 0x05, 0x94, 0x46, 0xb5)
    const val BINS_PER_ARRAY = 70
    const val ARRAY_INDEX = 8
    const val ARRAY_PAIR = 24
    const val ARRAY_BINS = 56
    const val BIN_SIZE = 144
    const val BIN_AMOUNT_X = 0
    const val BIN_AMOUNT_Y = 8
    const val BIN_PRICE = 16

    /** Limit order state in a limit order pair (SDK 1.9.14, `state/bin.rs`); a liquidity mining pair reuses them. */
    const val BIN_OPEN_ORDER_AMOUNT = 112
    const val BIN_PROCESSED_ORDER_REMAINING_AMOUNT = 128
    const val BIN_LIMIT_ORDER_ASK_SIDE = 140

    private fun tag(vararg values: Int): ByteArray = ByteArray(values.size) { values[it].toByte() }

    fun u8(
        data: ByteArray,
        offset: Int,
    ): Int = data[offset].toInt() and 0xff

    fun u16(
        data: ByteArray,
        offset: Int,
    ): Int = u8(data, offset) or (u8(data, offset + 1) shl 8)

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
