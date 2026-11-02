package dexagg.solana.dex.token

import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.CodingErrorAction

/** A reader of little-endian account data that checks every read against the data size. */
internal class ByteReader(
    private val data: ByteArray,
    var position: Int = 0,
    private val what: String,
) {
    fun remaining(): Int = data.size - position

    private fun need(count: Int) {
        if (count < 0 || count > remaining()) {
            throw TokenDecodeException("$what is too short: need $count bytes at $position, data has ${data.size}.")
        }
    }

    fun skip(count: Int) {
        need(count)
        position += count
    }

    fun u8(): Int {
        need(1)
        return data[position++].toInt() and 0xFF
    }

    fun u16(): Int {
        need(2)
        val value = (data[position].toInt() and 0xFF) or ((data[position + 1].toInt() and 0xFF) shl 8)
        position += 2
        return value
    }

    /** A u32 as a `Long`, so it is never negative. */
    fun u32(): Long {
        need(4)
        val value =
            ByteBuffer
                .wrap(data, position, 4)
                .order(ByteOrder.LITTLE_ENDIAN)
                .int
                .toLong() and 0xFFFFFFFFL
        position += 4
        return value
    }

    fun u64(): BigInteger {
        need(8)
        val big = ByteArray(8) { data[position + 7 - it] }
        position += 8
        return BigInteger(1, big)
    }

    fun bytes(count: Int): ByteArray {
        need(count)
        val out = data.copyOfRange(position, position + count)
        position += count
        return out
    }

    /** A text with a u32 length in front, as UTF-8. */
    fun string(): String {
        val length = u32()
        if (length > remaining()) {
            throw TokenDecodeException("$what is broken: a text of $length bytes at $position, but ${remaining()} bytes are left.")
        }
        val raw = bytes(length.toInt())
        val decoder =
            Charsets.UTF_8
                .newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
        try {
            return decoder.decode(ByteBuffer.wrap(raw)).toString()
        } catch (e: java.nio.charset.CharacterCodingException) {
            throw TokenDecodeException("$what is broken: a text is not valid UTF-8.")
        }
    }
}
