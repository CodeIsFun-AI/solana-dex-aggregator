package dexagg.solana.indexer.indexed

import java.time.Instant

/**
 * The Clock sysvar account (architecture.md 6.4): the slot, the epoch, and the chain time of one answer. The indexer
 * reads it with every call that builds a pool, so a build context holds the three values of the same answer.
 */
object ClockSysvar {
    /** The slot of the chain: a `u64` at bytes 0 to 7. */
    private const val SLOT_OFFSET = 0

    /** The epoch: a `u64` at bytes 16 to 23. */
    private const val EPOCH_OFFSET = 16

    /** The chain time in seconds: an `i64` at bytes 32 to 39. */
    private const val CHAIN_TIME_OFFSET = 32

    /** The Clock sysvar holds these bytes at least. */
    private const val MIN_LENGTH = 40

    private const val U64_SIZE = 8

    /** The values of one Clock sysvar account. */
    class Value(
        val slot: Long,
        val epoch: Long,
        val chainTime: Instant,
    )

    /** The values of the account [data], or `null` when the account is missing or too short. */
    fun decode(data: ByteArray): Value? {
        if (data.size < MIN_LENGTH) return null
        return Value(
            slot = readUnsigned(data, SLOT_OFFSET),
            epoch = readUnsigned(data, EPOCH_OFFSET),
            chainTime = Instant.ofEpochSecond(readSigned(data, CHAIN_TIME_OFFSET)),
        )
    }

    private fun readUnsigned(
        data: ByteArray,
        offset: Int,
    ): Long {
        var value = 0L
        for (i in U64_SIZE - 1 downTo 0) value = (value shl 8) or (data[offset + i].toLong() and 0xFF)
        return value
    }

    private fun readSigned(
        data: ByteArray,
        offset: Int,
    ): Long {
        var value = 0L
        for (i in U64_SIZE - 1 downTo 0) value = (value shl 8) or (data[offset + i].toLong() and 0xFF)
        return value
    }
}
