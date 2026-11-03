package dexagg.solana.rpc

/**
 * Solana JSON-RPC calls (architecture.md 4.1). The client for one provider ([SolanaRpcClient]) implements it, and
 * the provider pool has the same interface, so callers never know which provider answered.
 *
 * Every call uses commitment `confirmed` and encoding `base64`. Addresses are base58 text. A failed call throws
 * [RpcException] (client) or the pool's own error.
 */
interface SolanaRpc {
    /** The current slot. */
    fun getSlot(): Long

    /** The current epoch, slot index, slots in the epoch, and absolute slot. */
    fun getEpochInfo(): EpochInfo

    /** The account at [address], or `null` in [AccountResult.account] when it is missing. */
    fun getAccountInfo(address: String): AccountResult

    /**
     * Up to [MAX_MULTIPLE_ACCOUNTS] accounts, one per address, in the same order; a missing account is `null`.
     * More addresses throw [IllegalArgumentException] before anything is sent. With a [dataSlice], each account's
     * data holds only those bytes.
     */
    fun getMultipleAccounts(
        addresses: List<String>,
        dataSlice: DataSlice? = null,
    ): MultipleAccountsResult

    /**
     * Scan: every account owned by [programId] that matches all [filters]. Each account goes to
     * [ScanConsumer.onAccount], in the order of the answer. With a [dataSlice], each account's data holds only
     * those bytes. Returns the context slot when the scan is complete (architecture.md 4.1 "Scan shape").
     */
    fun getProgramAccounts(
        programId: String,
        filters: List<AccountFilter>,
        dataSlice: DataSlice?,
        consumer: ScanConsumer,
    ): Long

    /**
     * Scan: every token account of [owner] for the token [mint] (SPL Token and Token-2022). Each account goes to
     * [ScanConsumer.onAccount], in the order of the answer. With a [dataSlice], each account's data holds only
     * those bytes. Returns the context slot when the scan is complete (architecture.md 4.1 "Scan shape").
     */
    fun getTokenAccountsByOwner(
        owner: String,
        mint: String,
        dataSlice: DataSlice?,
        consumer: ScanConsumer,
    ): Long

    companion object {
        /** Most addresses in one `getMultipleAccounts` call. */
        const val MAX_MULTIPLE_ACCOUNTS = 100
    }
}

/**
 * Receives the accounts of a scan (architecture.md 4.1 "Scan shape").
 */
interface ScanConsumer {
    /** Called once per account, in the order of the answer. */
    fun onAccount(
        address: String,
        account: Account,
    )

    /**
     * Called by the provider pool before it sends the same scan to another provider: throw away every account got
     * since the start of the scan. The client for one provider never calls it.
     */
    fun onRestart()
}
