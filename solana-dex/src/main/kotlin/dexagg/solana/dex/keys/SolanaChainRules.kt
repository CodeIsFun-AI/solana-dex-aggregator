package dexagg.solana.dex.keys

import dexagg.core.market.ChainRules
import java.math.BigInteger

/** The Solana rules the core needs (architecture.md 5.1 and 6.1). */
class SolanaChainRules : ChainRules {
    override val chain: String = CHAIN

    /** The largest unsigned 64-bit number: 18,446,744,073,709,551,615. */
    override val maxTokenAmount: BigInteger = BigInteger.ONE.shiftLeft(Long.SIZE_BITS).subtract(BigInteger.ONE)

    /** True when base58 decodes [text] to exactly 32 bytes. */
    override fun looksLikeAddress(text: String): Boolean = Pubkey.fromBase58OrNull(text) != null

    companion object {
        /** The chain name. */
        const val CHAIN = "solana"
    }
}
