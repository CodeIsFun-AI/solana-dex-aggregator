package dexagg.testsupport.fakerpc

/**
 * Calls the fake server refuses in mode [FakeRpcMode.UP], like publicnode (ADR-009).
 * A refused call gets HTTP 403 with JSON-RPC code -32602.
 *
 * @property methods method names that are always refused.
 * @property maxMultipleAccounts a `getMultipleAccounts` call with more addresses than this is refused; `null` is no limit.
 */
data class Refusals(
    val methods: Set<String> = emptySet(),
    val maxMultipleAccounts: Int? = null,
) {
    init {
        require(maxMultipleAccounts == null || maxMultipleAccounts >= 0) { "maxMultipleAccounts must be 0 or more." }
    }

    companion object {
        /** No refusals: the start state. */
        val NONE = Refusals()
    }
}
