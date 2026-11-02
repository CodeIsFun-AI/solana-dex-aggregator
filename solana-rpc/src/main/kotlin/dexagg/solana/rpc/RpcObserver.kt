package dexagg.solana.rpc

import java.time.Duration

/** Gets one event after each call of the client (architecture.md 4.1). Used by the provider statistics (4.3). */
fun interface RpcObserver {
    /** Called once per call, after it ended. Must be safe for many threads and must not throw. */
    fun onCall(event: RpcCallEvent)

    companion object {
        /** An observer that does nothing. */
        val NONE = RpcObserver { }
    }
}

/** One finished call: the [providerName], the JSON-RPC [method], its [duration], and its [outcome]. */
data class RpcCallEvent(
    val providerName: String,
    val method: String,
    val duration: Duration,
    val outcome: RpcOutcome,
)

/** How a call ended. */
sealed interface RpcOutcome {
    /**
     * The call worked. [slot] is the context slot of the answer; for `getSlot` it is the result, and for
     * `getEpochInfo` (which has no context) the absolute slot.
     */
    data class Success(
        val slot: Long,
    ) : RpcOutcome

    /**
     * The call failed with this [kind].
     *
     * @property rpcCode the JSON-RPC error code, for [RpcErrorKind.RPC_ERROR] only.
     * @property httpStatus the HTTP status of the answer, for [RpcErrorKind.HTTP_STATUS] and [RpcErrorKind.RPC_ERROR]
     *   only.
     * @property rpcMessage the JSON-RPC error message from the provider's answer, for [RpcErrorKind.RPC_ERROR] only.
     */
    data class Failure(
        val kind: RpcErrorKind,
        val rpcCode: Int? = null,
        val httpStatus: Int? = null,
        val rpcMessage: String? = null,
    ) : RpcOutcome
}
