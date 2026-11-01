package dexagg.solana.rpc

import java.math.BigInteger

/** Base58 text (Bitcoin alphabet), as Solana uses it for addresses and `memcmp` bytes. */
internal object Base58 {
    private const val ALPHABET = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
    private val BASE = BigInteger.valueOf(58)

    fun encode(bytes: ByteArray): String {
        var number = BigInteger(1, bytes)
        val text = StringBuilder()
        while (number.signum() > 0) {
            val (quotient, remainder) = number.divideAndRemainder(BASE)
            text.append(ALPHABET[remainder.toInt()])
            number = quotient
        }
        for (byte in bytes) {
            if (byte != 0.toByte()) break
            text.append('1')
        }
        return text.reverse().toString()
    }
}
