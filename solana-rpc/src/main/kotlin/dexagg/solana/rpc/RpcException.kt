package dexagg.solana.rpc

/** The kind of a failed RPC call (architecture.md 4.1). */
enum class RpcErrorKind {
    /** No connection, or the connection broke. */
    TRANSPORT,

    /** No full answer within the request timeout. */
    TIMEOUT,

    /** An HTTP status other than 2xx, and the body is not a JSON-RPC answer with an `error` object. */
    HTTP_STATUS,

    /** The JSON answer holds an `error` object, whatever the HTTP status. */
    RPC_ERROR,

    /** A 2xx answer that cannot be read as the expected JSON. */
    BAD_RESPONSE,
}

/**
 * A failed call to one provider. The message names the provider and the method, never the provider URL.
 *
 * @property rpcCode the JSON-RPC error code, for [RpcErrorKind.RPC_ERROR] only.
 * @property rpcMessage the JSON-RPC error message, for [RpcErrorKind.RPC_ERROR] only.
 * @property httpStatus the HTTP status, when an answer came (for [RpcErrorKind.HTTP_STATUS], [RpcErrorKind.RPC_ERROR],
 *   and [RpcErrorKind.BAD_RESPONSE]).
 */
class RpcException(
    val kind: RpcErrorKind,
    val providerName: String,
    val method: String,
    message: String,
    val rpcCode: Int? = null,
    val rpcMessage: String? = null,
    val httpStatus: Int? = null,
) : RuntimeException("Provider '$providerName', $method: $message")
