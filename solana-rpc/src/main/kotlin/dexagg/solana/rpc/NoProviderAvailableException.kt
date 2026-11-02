package dexagg.solana.rpc

/**
 * `NoProviderAvailable` of architecture.md 4.2 rule 6: the provider pool has no provider left for one call (every up
 * provider was tried, or none is up). It fails only this call.
 *
 * [errors] holds the last error of each provider tried for the call, refusals too, in the order of the tries. It is
 * empty when no provider was tried. The message names providers and kinds, never a URL.
 */
class NoProviderAvailableException(
    val method: String,
    val errors: List<RpcException>,
) : RuntimeException(message(method, errors)) {
    private companion object {
        fun message(
            method: String,
            errors: List<RpcException>,
        ): String {
            if (errors.isEmpty()) return "No RPC provider available for $method: no provider was up for this call."
            val tries =
                errors.joinToString("; ") { error ->
                    val code = if (error.kind == RpcErrorKind.RPC_ERROR) " ${error.rpcCode}" else ""
                    "'${error.providerName}' ${error.kind}$code"
                }
            return "No RPC provider available for $method: $tries."
        }
    }
}
