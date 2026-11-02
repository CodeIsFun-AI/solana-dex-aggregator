package dexagg.solana.dex.raydium.clmm

import dexagg.solana.dex.keys.Pubkey
import java.math.BigInteger

/**
 * Byte offsets of the accounts of `raydium-io/raydium-clmm` (`states/pool.rs`, `states/config.rs`,
 * `states/tick_array.rs`, `states/tickarray_bitmap_extension.rs`). Every account starts with an 8-byte Anchor
 * discriminator. All numbers are little-endian. The structs are packed, so there is no padding between fields.
 */
internal object ClmmLayout {
    const val POOL_SIZE = 1544
    val POOL_TAG: ByteArray = tag(0xf7, 0xed, 0xe3, 0xf5, 0xd7, 0xc3, 0xde, 0x46)
    const val POOL_AMM_CONFIG = 9
    const val POOL_MINT_0 = 73
    const val POOL_MINT_1 = 105
    const val POOL_VAULT_0 = 137
    const val POOL_VAULT_1 = 169
    const val POOL_DECIMALS_0 = 233
    const val POOL_DECIMALS_1 = 234
    const val POOL_TICK_SPACING = 235
    const val POOL_LIQUIDITY = 237
    const val POOL_SQRT_PRICE = 253
    const val POOL_TICK_CURRENT = 269
    const val POOL_STATUS = 389
    const val POOL_FEE_ON = 390
    const val POOL_TICK_ARRAY_BITMAP = 904
    const val POOL_BITMAP_BYTES = 128
    const val POOL_OPEN_TIME = 1080
    const val POOL_DYNAMIC_FEE_INFO = 1096
    const val POOL_DYNAMIC_FEE_INFO_BYTES = 80

    /** The scan slice: mint 0, mint 1, vault 0, vault 1 (4 keys). */
    const val KEYS_OFFSET = POOL_MINT_0
    const val KEYS_LENGTH = 128

    const val CONFIG_SIZE = 117
    val CONFIG_TAG: ByteArray = tag(0xda, 0xf4, 0x21, 0x68, 0xcb, 0xcb, 0x2b, 0x6f)
    const val CONFIG_INDEX = 9
    const val CONFIG_PROTOCOL_FEE_RATE = 43
    const val CONFIG_TRADE_FEE_RATE = 47
    const val CONFIG_TICK_SPACING = 51
    const val CONFIG_FUND_FEE_RATE = 53

    const val TICK_ARRAY_SIZE = 10240
    val TICK_ARRAY_TAG: ByteArray = tag(0xc0, 0x9b, 0x55, 0xcd, 0x31, 0xf9, 0x81, 0x2a)
    const val TICK_ARRAY_POOL = 8
    const val TICK_ARRAY_START_INDEX = 40
    const val TICK_ARRAY_TICKS = 44
    const val TICK_STATE_SIZE = 168
    const val TICK_INDEX = 0
    const val TICK_LIQUIDITY_NET = 4
    const val TICK_LIQUIDITY_GROSS = 20
    const val TICK_ORDERS_AMOUNT = 124
    const val TICK_PART_FILLED_ORDERS_REMAINING = 132
    const val TICKS_PER_ARRAY = 60
    const val TICK_ARRAY_INITIALIZED_COUNT = TICK_ARRAY_TICKS + TICKS_PER_ARRAY * TICK_STATE_SIZE

    const val EXTENSION_SIZE = 1832
    val EXTENSION_TAG: ByteArray = tag(0x3c, 0x96, 0x24, 0xdb, 0x61, 0x80, 0x8b, 0x99)
    const val EXTENSION_POOL = 8
    const val EXTENSION_BITMAPS = 40
    const val EXTENSION_GROUPS = 14
    const val EXTENSION_GROUP_BYTES = 64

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
