package dexagg.solana.dex.keys

import java.math.BigInteger

/** Base58 text with the Bitcoin alphabet, as used by Solana addresses. */
object Base58 {
    private const val ALPHABET = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
    private val BASE = BigInteger.valueOf(ALPHABET.length.toLong())

    /** Encodes [bytes] as base58 text. Each leading zero byte becomes one `1` sign. */
    fun encode(bytes: ByteArray): String {
        val leadingZeroBytes = bytes.takeWhile { it == 0.toByte() }.size
        var value = BigInteger(1, bytes)
        val signs = StringBuilder()
        while (value.signum() > 0) {
            val (quotient, remainder) = value.divideAndRemainder(BASE)
            signs.append(ALPHABET[remainder.toInt()])
            value = quotient
        }
        repeat(leadingZeroBytes) { signs.append(ALPHABET[0]) }
        return signs.reverse().toString()
    }

    /**
     * Decodes base58 [text]. Each leading `1` sign becomes one zero byte.
     * Returns `null` when the text holds a sign that is not in the alphabet.
     */
    fun decodeOrNull(text: String): ByteArray? {
        var value = BigInteger.ZERO
        for (sign in text) {
            val digit = ALPHABET.indexOf(sign)
            if (digit < 0) return null
            value = value.multiply(BASE).add(BigInteger.valueOf(digit.toLong()))
        }
        val leadingZeroBytes = text.takeWhile { it == ALPHABET[0] }.length
        val valueBytes =
            if (value.signum() == 0) {
                ByteArray(0)
            } else {
                value.toByteArray().let { if (it[0] == 0.toByte()) it.copyOfRange(1, it.size) else it }
            }
        return ByteArray(leadingZeroBytes) + valueBytes
    }
}
