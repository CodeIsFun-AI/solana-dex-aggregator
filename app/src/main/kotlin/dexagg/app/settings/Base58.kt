package dexagg.app.settings

import java.math.BigInteger

/** Small base58 decoder (Bitcoin alphabet, as used by Solana addresses). */
internal object Base58 {
    private const val ALPHABET = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
    private val BASE = BigInteger.valueOf(58)

    /** Decodes [text], or returns `null` when it holds a sign that is not in the base58 alphabet. */
    fun decode(text: String): ByteArray? {
        var value = BigInteger.ZERO
        for (sign in text) {
            val digit = ALPHABET.indexOf(sign)
            if (digit < 0) return null
            value = value.multiply(BASE).add(BigInteger.valueOf(digit.toLong()))
        }
        val leadingZeroBytes = text.takeWhile { it == '1' }.length
        val valueBytes =
            when {
                value.signum() == 0 -> ByteArray(0)
                else -> value.toByteArray().let { if (it[0] == 0.toByte()) it.copyOfRange(1, it.size) else it }
            }
        return ByteArray(leadingZeroBytes) + valueBytes
    }
}

/** Longest base58 text of 32 bytes is 44 signs; longer text is refused before decoding. */
private const val MAX_ADDRESS_LENGTH = 44
private const val ADDRESS_BYTES = 32

/** A valid Solana address is base58 text that decodes to exactly 32 bytes. */
internal fun isSolanaAddress(text: String): Boolean = text.length <= MAX_ADDRESS_LENGTH && Base58.decode(text)?.size == ADDRESS_BYTES
