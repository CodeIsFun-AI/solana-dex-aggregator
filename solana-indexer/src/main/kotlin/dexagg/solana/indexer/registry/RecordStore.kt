package dexagg.solana.indexer.registry

import java.nio.ByteBuffer

/**
 * Fixed-size records in many small byte chunks. A chunk is a plain heap array, so growing never copies old data.
 * Not safe for many threads: the owner locks.
 */
internal class RecordStore(
    private val recordSize: Int,
) {
    private val chunks = ArrayList<ByteBuffer>()

    /** The number of records made so far. */
    var count: Int = 0
        private set

    /** Makes a new zeroed record and gives its number. */
    fun allocate(): Int {
        val id = count
        if (id / RECORDS_PER_CHUNK >= chunks.size) {
            chunks.add(ByteBuffer.allocate(RECORDS_PER_CHUNK * recordSize))
        }
        count++
        return id
    }

    /** Sets the record to zero bytes. */
    fun clear(id: Int) {
        val chunk = chunk(id)
        val start = position(id)
        for (i in 0 until recordSize) chunk.put(start + i, 0)
    }

    fun getInt(
        id: Int,
        offset: Int,
    ): Int = chunk(id).getInt(position(id) + offset)

    fun putInt(
        id: Int,
        offset: Int,
        value: Int,
    ) {
        chunk(id).putInt(position(id) + offset, value)
    }

    fun getLong(
        id: Int,
        offset: Int,
    ): Long = chunk(id).getLong(position(id) + offset)

    fun putLong(
        id: Int,
        offset: Int,
        value: Long,
    ) {
        chunk(id).putLong(position(id) + offset, value)
    }

    fun getByte(
        id: Int,
        offset: Int,
    ): Byte = chunk(id).get(position(id) + offset)

    fun putByte(
        id: Int,
        offset: Int,
        value: Byte,
    ) {
        chunk(id).put(position(id) + offset, value)
    }

    fun getBytes(
        id: Int,
        offset: Int,
        length: Int,
    ): ByteArray {
        val out = ByteArray(length)
        val chunk = chunk(id)
        val start = position(id) + offset
        for (i in 0 until length) out[i] = chunk.get(start + i)
        return out
    }

    fun putBytes(
        id: Int,
        offset: Int,
        bytes: ByteArray,
    ) {
        val chunk = chunk(id)
        val start = position(id) + offset
        for (i in bytes.indices) chunk.put(start + i, bytes[i])
    }

    /** True when the 32 bytes at [offset] of the record are [key] (given as four longs). */
    fun equalsKey(
        id: Int,
        offset: Int,
        key: Key,
    ): Boolean {
        val chunk = chunk(id)
        val start = position(id) + offset
        return chunk.getLong(start) == key.l0 &&
            chunk.getLong(start + 8) == key.l1 &&
            chunk.getLong(start + 16) == key.l2 &&
            chunk.getLong(start + 24) == key.l3
    }

    /** The hash of the 32 bytes at [offset] of the record. */
    fun hashKey(
        id: Int,
        offset: Int,
    ): Int {
        val chunk = chunk(id)
        val start = position(id) + offset
        return Key.hash(chunk.getLong(start), chunk.getLong(start + 8), chunk.getLong(start + 16), chunk.getLong(start + 24))
    }

    /** The memory of the chunks, in bytes. */
    fun allocatedBytes(): Long = chunks.size.toLong() * RECORDS_PER_CHUNK * recordSize

    private fun chunk(id: Int): ByteBuffer = chunks[id / RECORDS_PER_CHUNK]

    private fun position(id: Int): Int = (id % RECORDS_PER_CHUNK) * recordSize

    /** A 32-byte key as four longs, with its hash. */
    class Key(
        val l0: Long,
        val l1: Long,
        val l2: Long,
        val l3: Long,
    ) {
        val hash: Int = hash(l0, l1, l2, l3)

        companion object {
            /** Makes a key from 32 bytes. */
            fun of(bytes: ByteArray): Key {
                val b = ByteBuffer.wrap(bytes)
                return Key(b.getLong(0), b.getLong(8), b.getLong(16), b.getLong(24))
            }

            fun hash(
                l0: Long,
                l1: Long,
                l2: Long,
                l3: Long,
            ): Int {
                var h = l0 * MIX_1
                h = (h xor (h ushr SHIFT)) + l1 * MIX_2
                h = (h xor (h ushr SHIFT)) + l2 * MIX_1
                h = (h xor (h ushr SHIFT)) + l3 * MIX_2
                h = h xor (h ushr SHIFT)
                h *= MIX_1
                return (h xor (h ushr INT_SHIFT)).toInt()
            }

            private const val MIX_1 = -0x61c8864680b583ebL
            private const val MIX_2 = -0x40a7b892e31b1a47L
            private const val SHIFT = 32
            private const val INT_SHIFT = 29
        }
    }

    private companion object {
        // A chunk stays below half of a G1 heap region (1 MB in a small heap), so it is not a humongous object that wastes memory.
        const val RECORDS_PER_CHUNK = 2048
    }
}
