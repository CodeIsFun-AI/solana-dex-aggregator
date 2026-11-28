package dexagg.solana.dex.meteora.dlmm

import dexagg.solana.dex.keys.NetworkAddresses
import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.keys.findProgramAddress
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Bin array indexes, addresses, and the bitmap search of the DLMM program. */
object DlmmBinArrays {
    private val BIN_ARRAY_SEED = "bin_array".toByteArray(Charsets.US_ASCII)
    private val BITMAP_SEED = "bitmap".toByteArray(Charsets.US_ASCII)

    /** The bin array indexes that the pair's own bitmap covers: -512 to 511. */
    const val INTERNAL_BITMAP_SIZE = 512

    /** The number of rows of the extension, in each direction. */
    const val EXTENSION_ROWS = 12

    /** The lowest bin array index that the extension covers. */
    const val MIN_INDEX = -(INTERNAL_BITMAP_SIZE * (EXTENSION_ROWS + 1))

    /** The highest bin array index that the extension covers. */
    const val MAX_INDEX = INTERNAL_BITMAP_SIZE * (EXTENSION_ROWS + 1) - 1

    /** The index of the bin array that holds [binId] (floor of `binId / 70`). */
    fun indexOfBin(binId: Int): Long = Math.floorDiv(binId, DlmmLayout.BINS_PER_ARRAY).toLong()

    /** The address of the bin array [index] of [pair]. */
    fun binArrayAddress(
        pair: Pubkey,
        index: Long,
        programId: Pubkey = NetworkAddresses.MAINNET.meteoraDlmm,
    ): Pubkey {
        val indexBytes =
            ByteBuffer
                .allocate(Long.SIZE_BYTES)
                .order(ByteOrder.LITTLE_ENDIAN)
                .putLong(index)
                .array()
        return findProgramAddress(listOf(BIN_ARRAY_SEED, pair.toBytes(), indexBytes), programId).address
    }

    /** The address of the bitmap extension of [pair]. The account exists only for some pairs. */
    fun bitmapExtensionAddress(
        pair: Pubkey,
        programId: Pubkey = NetworkAddresses.MAINNET.meteoraDlmm,
    ): Pubkey = findProgramAddress(listOf(BITMAP_SEED, pair.toBytes()), programId).address

    /**
     * True if the bitmaps say that bin array [index] has liquidity. Indexes -512 to 511 are in the pair bitmap; others
     * are in [extension]. Without an extension, an index beyond the pair bitmap has no known liquidity.
     */
    fun hasLiquidity(
        index: Long,
        pairBitmap: BigInteger,
        extension: DlmmBitmapExtension?,
    ): Boolean {
        if (index in -INTERNAL_BITMAP_SIZE.toLong()..(INTERNAL_BITMAP_SIZE - 1).toLong()) {
            return pairBitmap.testBit((index + INTERNAL_BITMAP_SIZE).toInt())
        }
        if (extension == null || index < MIN_INDEX || index > MAX_INDEX) return false
        return if (index > 0) {
            val offset = (index - INTERNAL_BITMAP_SIZE).toInt()
            extension.positive[offset / INTERNAL_BITMAP_SIZE].testBit(offset % INTERNAL_BITMAP_SIZE)
        } else {
            val offset = (-(index + 1) - INTERNAL_BITMAP_SIZE).toInt()
            extension.negative[offset / INTERNAL_BITMAP_SIZE].testBit(offset % INTERNAL_BITMAP_SIZE)
        }
    }

    /**
     * The next [count] bin array indexes with liquidity after [from], going up (`up`) or down, nearest first. [from] is
     * not included.
     */
    fun nextWithLiquidity(
        from: Long,
        up: Boolean,
        count: Int,
        pairBitmap: BigInteger,
        extension: DlmmBitmapExtension?,
    ): List<Long> {
        val found = mutableListOf<Long>()
        var index = if (up) from + 1 else from - 1
        while (found.size < count && index in MIN_INDEX..MAX_INDEX) {
            if (hasLiquidity(index, pairBitmap, extension)) found += index
            index += if (up) 1 else -1
        }
        return found
    }
}
