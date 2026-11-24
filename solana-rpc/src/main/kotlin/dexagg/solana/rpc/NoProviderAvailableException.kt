package dexagg.solana.rpc

/**
 * One provider left out of a call by the `max-accounts` rule of architecture.md 4.2 rule 3: its [name], and its
 * [limit], the most addresses of one `getMultipleAccounts` call it takes.
 */
data class MaxAccountsSkip(
    val name: String,
    val limit: Int,
)

/**
 * `NoProviderAvailable` of architecture.md 4.2 rule 6: the provider pool has no provider left for one call (every up
 * provider was tried, or none is up). It fails only this call.
 *
 * [errors] holds the last error of each provider tried for the call, refusals too, in the order of the tries. It is
 * empty when no provider was tried.
 *
 * [skippedByMaxAccounts] holds the names of the providers skipped by `max-accounts` for the call, in settings order.
 * It is empty when no provider was skipped.
 *
 * The message gives the true reason: each provider tried with its error kind, each provider skipped by `max-accounts`
 * with its limit and the number of addresses of the call. It says "no provider was up" only when no provider was
 * tried and none was skipped. It names providers, never a URL.
 */
class NoProviderAvailableException(
    val method: String,
    val errors: List<RpcException>,
    skipped: List<MaxAccountsSkip> = emptyList(),
    addressCount: Int = 0,
) : RuntimeException(message(method, errors, skipped, addressCount)) {
    /** The names of the providers skipped by `max-accounts` for the call, in settings order. */
    val skippedByMaxAccounts: List<String> = skipped.map { it.name }

    private companion object {
        fun message(
            method: String,
            errors: List<RpcException>,
            skipped: List<MaxAccountsSkip>,
            addressCount: Int,
        ): String {
            val parts = mutableListOf<String>()
            if (errors.isNotEmpty()) {
                parts +=
                    errors.joinToString("; ") { error ->
                        val code = if (error.kind == RpcErrorKind.RPC_ERROR) " ${error.rpcCode}" else ""
                        "'${error.providerName}' ${error.kind}$code"
                    }
            }
            if (skipped.isNotEmpty()) {
                val names = skipped.joinToString(", ") { "'${it.name}' (limit ${it.limit})" }
                parts += "skipped by max-accounts: $names; the call has $addressCount addresses"
            }
            if (parts.isEmpty()) return "No RPC provider available for $method: no provider was up for this call."
            return "No RPC provider available for $method: ${parts.joinToString("; ")}."
        }
    }
}
