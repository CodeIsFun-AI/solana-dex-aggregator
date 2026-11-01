package dexagg.testsupport.fakerpc

/**
 * One account that the fake server holds: its address, owner program, lamports, executable flag, and data.
 * Addresses are base58 text of 32 bytes.
 */
class FakeAccount(
    val pubkey: String,
    val owner: String,
    val lamports: Long,
    val executable: Boolean,
    data: ByteArray,
) {
    private val dataBytes: ByteArray = data.copyOf()

    init {
        require(Base58.decodeAddress(pubkey) != null) { "Account pubkey '$pubkey' is not a base58 address of 32 bytes." }
        require(Base58.decodeAddress(owner) != null) { "Account owner '$owner' is not a base58 address of 32 bytes." }
        require(lamports >= 0) { "Account $pubkey has negative lamports: $lamports." }
    }

    /** A copy of the account data. */
    val data: ByteArray get() = dataBytes.copyOf()

    internal val dataSize: Int get() = dataBytes.size

    internal fun dataSlice(
        offset: Int,
        length: Int,
    ): ByteArray {
        val start = offset.coerceAtMost(dataBytes.size)
        val end = (start.toLong() + length).coerceAtMost(dataBytes.size.toLong()).toInt()
        return dataBytes.copyOfRange(start, end)
    }

    internal fun dataMatches(
        offset: Int,
        bytes: ByteArray,
    ): Boolean {
        if (offset.toLong() + bytes.size > dataBytes.size) return false
        return bytes.indices.all { dataBytes[offset + it] == bytes[it] }
    }

    internal fun rawData(): ByteArray = dataBytes

    override fun equals(other: Any?): Boolean =
        other is FakeAccount &&
            pubkey == other.pubkey &&
            owner == other.owner &&
            lamports == other.lamports &&
            executable == other.executable &&
            dataBytes.contentEquals(other.dataBytes)

    override fun hashCode(): Int = pubkey.hashCode()

    override fun toString(): String =
        "FakeAccount(pubkey=$pubkey, owner=$owner, lamports=$lamports, executable=$executable, dataSize=${dataBytes.size})"
}
