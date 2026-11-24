package dexagg.solana.dex.orca.whirlpools

import dexagg.solana.dex.keys.NetworkAddresses
import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.keys.findProgramAddress

/** Tick array start indexes and account addresses of Whirlpools. Both tick array formats use the same address. */
object WhirlpoolTickArrays {
    /** The lowest tick index of the program. */
    const val MIN_TICK_INDEX = -443636

    /** The highest tick index of the program. */
    const val MAX_TICK_INDEX = 443636

    private val TICK_ARRAY_SEED = "tick_array".toByteArray(Charsets.US_ASCII)
    private val ORACLE_SEED = "oracle".toByteArray(Charsets.US_ASCII)

    /** The number of ticks one array covers. */
    fun ticksPerArray(tickSpacing: Int): Long = WhirlpoolLayout.TICKS_PER_ARRAY.toLong() * tickSpacing

    /** The start index of the array that holds [tick]. [tickSpacing] must be above 0. */
    fun startIndex(
        tick: Int,
        tickSpacing: Int,
    ): Long {
        val span = ticksPerArray(tickSpacing)
        return Math.floorDiv(tick.toLong(), span) * span
    }

    /** True if the program has an array with this start index. */
    fun isValidStart(
        start: Long,
        tickSpacing: Int,
    ): Boolean {
        val span = ticksPerArray(tickSpacing)
        return start % span == 0L &&
            start >= Math.floorDiv(MIN_TICK_INDEX.toLong(), span) * span &&
            start <= Math.floorDiv(MAX_TICK_INDEX.toLong(), span) * span
    }

    /**
     * The start index of the array with [tick], then the next [count] start indexes upwards (the price rises), then
     * the next [count] downwards. Start indexes outside the range of the program are left out.
     */
    fun startIndexes(
        tick: Int,
        tickSpacing: Int,
        count: Int,
    ): List<Long> {
        val span = ticksPerArray(tickSpacing)
        val current = startIndex(tick, tickSpacing)
        val up = (1..count).map { current + it * span }
        val down = (1..count).map { current - it * span }
        return (listOf(current) + up + down).filter { isValidStart(it, tickSpacing) }
    }

    /** The address of the tick array with [startIndex] of [pool]. */
    fun tickArrayAddress(
        pool: Pubkey,
        startIndex: Long,
        programId: Pubkey = NetworkAddresses.MAINNET.orcaWhirlpools,
    ): Pubkey =
        findProgramAddress(
            listOf(TICK_ARRAY_SEED, pool.toBytes(), startIndex.toString().toByteArray(Charsets.US_ASCII)),
            programId,
        ).address

    /** The address of the adaptive fee oracle of [pool]. */
    fun oracleAddress(
        pool: Pubkey,
        programId: Pubkey = NetworkAddresses.MAINNET.orcaWhirlpools,
    ): Pubkey = findProgramAddress(listOf(ORACLE_SEED, pool.toBytes()), programId).address
}
