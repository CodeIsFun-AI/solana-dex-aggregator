package dexagg.solana.dex.raydium.clmm

import dexagg.solana.dex.keys.NetworkAddresses
import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.keys.findProgramAddress
import java.math.BigInteger
import java.nio.ByteBuffer

/**
 * Tick array start indexes, addresses, and the bitmap rules of `raydium-io/raydium-clmm`
 * (`states/tick_array.rs`, `states/tickarray_bitmap_extension.rs`, `states/pool.rs`).
 */
object ClmmTickArrays {
    /** The lowest and the highest tick of the program. */
    const val MIN_TICK = -443_636
    const val MAX_TICK = 443_636

    private const val BITMAP_BITS = 512L
    private val TICK_ARRAY_SEED = "tick_array".toByteArray(Charsets.US_ASCII)
    private val EXTENSION_SEED = "pool_tick_array_bitmap_extension".toByteArray(Charsets.US_ASCII)

    /** The ticks of one tick array: 60 ticks of [tickSpacing]. */
    fun ticksPerArray(tickSpacing: Int): Long = ClmmLayout.TICKS_PER_ARRAY.toLong() * tickSpacing

    /** The start index of the tick array that holds [tick] (rounds down, also below zero). */
    fun startIndex(
        tick: Int,
        tickSpacing: Int,
    ): Long = Math.floorDiv(tick.toLong(), ticksPerArray(tickSpacing)) * ticksPerArray(tickSpacing)

    /** The address of the tick array of [pool] that starts at [startIndex]: seeds `"tick_array"`, pool, index (i32, big-endian). */
    fun tickArrayAddress(
        pool: Pubkey,
        startIndex: Long,
        programId: Pubkey = NetworkAddresses.MAINNET.raydiumClmm,
    ): Pubkey {
        val index = ByteBuffer.allocate(4).putInt(startIndex.toInt()).array()
        return findProgramAddress(listOf(TICK_ARRAY_SEED, pool.toBytes(), index), programId).address
    }

    /** The address of the bitmap extension of [pool]: seeds `"pool_tick_array_bitmap_extension"`, pool. */
    fun bitmapExtensionAddress(
        pool: Pubkey,
        programId: Pubkey = NetworkAddresses.MAINNET.raydiumClmm,
    ): Pubkey = findProgramAddress(listOf(EXTENSION_SEED, pool.toBytes()), programId).address

    /**
     * True if the tick array that starts at [startIndex] is initialized, by the pool bitmap [poolBitmap] and, for a
     * start index outside the range of the pool bitmap, the [extension]. A missing extension means "not initialized".
     */
    fun isInitialized(
        startIndex: Long,
        tickSpacing: Int,
        poolBitmap: BigInteger,
        extension: ClmmBitmapExtension?,
    ): Boolean {
        val perArray = ticksPerArray(tickSpacing)
        val perBitmap = perArray * BITMAP_BITS
        if (startIndex >= -perBitmap && startIndex < perBitmap) {
            return poolBitmap.testBit((startIndex / perArray + BITMAP_BITS).toInt())
        }
        if (extension == null) return false
        val absolute = Math.abs(startIndex)
        var group = absolute / perBitmap - 1
        if (startIndex < 0 && absolute % perBitmap == 0L) group -= 1
        if (group < 0 || group >= ClmmLayout.EXTENSION_GROUPS) return false
        val remainder = absolute % perBitmap
        var bit = remainder / perArray
        if (startIndex < 0 && remainder != 0L) bit = BITMAP_BITS - bit
        val bits = if (startIndex < 0) extension.negative[group.toInt()] else extension.positive[group.toInt()]
        return bits.testBit(bit.toInt())
    }

    /**
     * The start indexes of the next [count] initialized tick arrays above [from] (when [up]) or below it, nearest first.
     * It stops at the end of the tick range of the program.
     */
    fun nextInitialized(
        from: Long,
        up: Boolean,
        count: Int,
        tickSpacing: Int,
        poolBitmap: BigInteger,
        extension: ClmmBitmapExtension?,
    ): List<Long> {
        val perArray = ticksPerArray(tickSpacing)
        val low = startIndex(MIN_TICK, tickSpacing)
        val high = startIndex(MAX_TICK, tickSpacing)
        val found = mutableListOf<Long>()
        var index = if (up) from + perArray else from - perArray
        while (found.size < count && index in low..high) {
            if (isInitialized(index, tickSpacing, poolBitmap, extension)) found += index
            index = if (up) index + perArray else index - perArray
        }
        return found
    }
}
