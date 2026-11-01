package dexagg.testsupport.fakerpc

/** How the fake server answers JSON-RPC calls (architecture.md 4.4). Admin endpoints work in every mode. */
enum class FakeRpcMode {
    /** Answers normally. */
    UP,

    /** Answers every JSON-RPC call with HTTP 503 and an empty body. */
    DOWN,

    /** Does not answer until the client gives up. */
    HANG,

    /** Answers every JSON-RPC call with a JSON-RPC error, code -32005. */
    RPC_ERROR,
}
