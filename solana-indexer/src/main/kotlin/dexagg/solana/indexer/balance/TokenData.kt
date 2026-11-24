package dexagg.solana.indexer.balance

import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.indexer.price.MintDecimals
import dexagg.solana.indexer.store.Saver
import dexagg.solana.indexer.store.StoredToken
import java.time.Clock
import java.util.concurrent.ConcurrentHashMap

/**
 * The token data the indexer has read (architecture.md 6.2, 7.10): the decimals and the token program of each mint.
 * The balance reader fills it once per token, at the first price that needs it, and notes the change to the [saver]
 * (architecture.md 7.5, 7.10). Safe for many threads: the price book reads it while the balance reader writes it.
 *
 * The symbol is not read here: symbol reading belongs to indexed pools (architecture.md 7.10). A symbol already known
 * for a mint is kept.
 */
class TokenData(
    private val saver: Saver,
    private val clock: Clock,
) : MintDecimals {
    private val tokens = ConcurrentHashMap<Pubkey, StoredToken>()

    /** The decimals of [mint], or `null` when its mint data is not read yet (architecture.md 6.2). */
    override fun decimalsOf(mint: Pubkey): Int? = tokens[mint]?.decimals

    /** The token program of [mint], or `null` when its mint data is not read yet. */
    fun tokenProgramOf(mint: Pubkey): Pubkey? = tokens[mint]?.tokenProgram

    /** True when the mint data of [mint] is read. */
    fun isKnown(mint: Pubkey): Boolean = tokens.containsKey(mint)

    /** The saved form of the token data of [mint], or `null`. */
    fun get(mint: Pubkey): StoredToken? = tokens[mint]

    /** The number of tokens with known mint data. */
    val size: Int get() = tokens.size

    /**
     * Puts saved token data back at a restart (architecture.md 7.8 restart step 1). It notes nothing to the [saver]:
     * the store already holds this token.
     */
    fun restore(token: StoredToken) {
        tokens[token.mint] = token
    }

    /** Puts the mint data of [mint], keeping a symbol that is already known, and notes it to the saver (7.10). */
    fun put(
        mint: Pubkey,
        tokenProgram: Pubkey,
        decimals: Int,
        symbol: String = "",
    ) {
        val previous = tokens[mint]
        val token = StoredToken(mint, tokenProgram, decimals, previous?.symbol?.takeIf { it.isNotEmpty() } ?: symbol, clock.instant())
        tokens[mint] = token
        saver.noteToken(token)
    }
}
