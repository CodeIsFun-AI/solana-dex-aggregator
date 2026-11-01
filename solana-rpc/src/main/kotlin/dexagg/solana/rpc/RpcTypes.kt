package dexagg.solana.rpc

/**
 * A Solana account: its [owner] program (base58 text), [lamports], [executable] flag, and [data] bytes.
 * [data] is a copy each time; the account itself never changes.
 */
class Account(
    val owner: String,
    val lamports: Long,
    val executable: Boolean,
    data: ByteArray,
) {
    private val dataBytes: ByteArray = data.copyOf()

    /** A copy of the account data (only the sliced bytes when the call had a data slice). */
    val data: ByteArray get() = dataBytes.copyOf()

    /** Number of data bytes. */
    val dataSize: Int get() = dataBytes.size

    override fun equals(other: Any?): Boolean =
        other is Account &&
            owner == other.owner &&
            lamports == other.lamports &&
            executable == other.executable &&
            dataBytes.contentEquals(other.dataBytes)

    override fun hashCode(): Int = 31 * owner.hashCode() + dataBytes.contentHashCode()

    override fun toString(): String = "Account(owner=$owner, lamports=$lamports, executable=$executable, dataSize=${dataBytes.size})"
}

/** The answer of `getAccountInfo`: the context slot, and the account, or `null` when it is missing. */
data class AccountResult(
    val contextSlot: Long,
    val account: Account?,
)

/** The answer of `getMultipleAccounts`: the context slot, and one account or `null` (missing) per address, in order. */
data class MultipleAccountsResult(
    val contextSlot: Long,
    val accounts: List<Account?>,
)

/** The answer of `getEpochInfo`. */
data class EpochInfo(
    val epoch: Long,
    val slotIndex: Long,
    val slotsInEpoch: Long,
    val absoluteSlot: Long,
)

/** A `getProgramAccounts` filter (architecture.md 4.1). */
sealed interface AccountFilter {
    /** Only accounts whose data is exactly [size] bytes. */
    data class DataSize(
        val size: Long,
    ) : AccountFilter {
        init {
            require(size >= 0) { "Data size must be 0 or more, not $size." }
        }
    }

    /** Only accounts whose data holds [bytes] at [offset]. */
    class Memcmp(
        val offset: Int,
        bytes: ByteArray,
    ) : AccountFilter {
        private val filterBytes: ByteArray = bytes.copyOf()

        /** A copy of the bytes to compare. */
        val bytes: ByteArray get() = filterBytes.copyOf()

        init {
            require(offset >= 0) { "Memcmp offset must be 0 or more, not $offset." }
            require(filterBytes.isNotEmpty()) { "Memcmp bytes must not be empty." }
        }

        override fun equals(other: Any?): Boolean =
            other is Memcmp && offset == other.offset && filterBytes.contentEquals(other.filterBytes)

        override fun hashCode(): Int = 31 * offset + filterBytes.contentHashCode()

        override fun toString(): String = "Memcmp(offset=$offset, size=${filterBytes.size})"
    }
}

/** Part of the account data: [length] bytes from [offset]. */
data class DataSlice(
    val offset: Int,
    val length: Int,
) {
    init {
        require(offset >= 0) { "Data slice offset must be 0 or more, not $offset." }
        require(length >= 0) { "Data slice length must be 0 or more, not $length." }
    }
}
