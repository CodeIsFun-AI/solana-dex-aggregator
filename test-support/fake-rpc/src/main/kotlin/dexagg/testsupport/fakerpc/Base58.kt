package dexagg.testsupport.fakerpc

import java.math.BigInteger

/** Base58 text as Solana uses it for addresses and `memcmp` bytes (Bitcoin alphabet). */
internal object Base58 {
    private const val ALPHABET = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
    private val BASE = BigInteger.valueOf(58)
    private val digitOf = IntArray(128) { -1 }.also { table -> ALPHABET.forEachIndexed { index, char -> table[char.code] = index } }

    /** The bytes of [text], or `null` when it holds a character that is not base58. */
    fun decode(text: String): ByteArray? {
        var number = BigInteger.ZERO
        for (char in text) {
            val digit = if (char.code < 128) digitOf[char.code] else -1
            if (digit < 0) return null
            number = number.multiply(BASE).add(BigInteger.valueOf(digit.toLong()))
        }
        val leadingZeros = text.takeWhile { it == '1' }.length
        val magnitude = if (number.signum() == 0) ByteArray(0) else number.toByteArray().dropWhile { it == 0.toByte() }.toByteArray()
        return ByteArray(leadingZeros) + magnitude
    }

    /** The 32 bytes of the address [text], or `null` when it is not a base58 text of 32 bytes. */
    fun decodeAddress(text: String): ByteArray? = decode(text)?.takeIf { it.size == ADDRESS_SIZE }

    const val ADDRESS_SIZE = 32
}
