package dexagg.solana.dex.keys

/**
 * A Solana public key (address): 32 bytes, shown as base58 text (architecture.md 6.1).
 * Two keys are equal when their bytes are equal.
 */
class Pubkey private constructor(
    private val bytes: ByteArray,
) {
    /** A copy of the 32 bytes of the key. */
    fun toBytes(): ByteArray = bytes.copyOf()

    /** The key as base58 text. */
    fun toBase58(): String = Base58.encode(bytes)

    override fun equals(other: Any?): Boolean = other is Pubkey && bytes.contentEquals(other.bytes)

    override fun hashCode(): Int = bytes.contentHashCode()

    override fun toString(): String = toBase58()

    companion object {
        /** The number of bytes in a key. */
        const val LENGTH = 32

        /** The longest base58 text of 32 bytes. Longer text is refused before it is decoded. */
        internal const val MAX_BASE58_LENGTH = 44

        private const val MAX_SHOWN_LENGTH = 60

        /** Makes a key from its 32 [bytes]. Throws [InvalidPubkeyException] for another length. */
        fun fromBytes(bytes: ByteArray): Pubkey {
            if (bytes.size != LENGTH) {
                throw InvalidPubkeyException("A Solana key has $LENGTH bytes, not ${bytes.size}.")
            }
            return Pubkey(bytes.copyOf())
        }

        /** Makes a key from base58 [text]. Throws [InvalidPubkeyException] when the text is not a valid key. */
        fun fromBase58(text: String): Pubkey {
            val shown = "'${text.take(MAX_SHOWN_LENGTH)}'"
            if (text.length > MAX_BASE58_LENGTH) {
                throw InvalidPubkeyException(
                    "$shown is not a Solana key: it has ${text.length} signs, at most $MAX_BASE58_LENGTH are allowed.",
                )
            }
            val bytes =
                Base58.decodeOrNull(text)
                    ?: throw InvalidPubkeyException("$shown is not a Solana key: it has a sign that is not base58.")
            if (bytes.size != LENGTH) {
                throw InvalidPubkeyException("$shown is not a Solana key: it decodes to ${bytes.size} bytes, not $LENGTH.")
            }
            return Pubkey(bytes)
        }

        /** Makes a key from base58 [text], or returns `null` when the text is not a valid key. */
        fun fromBase58OrNull(text: String): Pubkey? {
            if (text.length > MAX_BASE58_LENGTH) return null
            val bytes = Base58.decodeOrNull(text) ?: return null
            return if (bytes.size == LENGTH) Pubkey(bytes) else null
        }
    }
}
