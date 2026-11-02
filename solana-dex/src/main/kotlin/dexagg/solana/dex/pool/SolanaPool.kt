package dexagg.solana.dex.pool

import dexagg.core.market.Pool
import dexagg.core.market.PoolId
import dexagg.core.market.QuoteResult
import dexagg.core.market.TokenId
import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.keys.SolanaChainRules
import dexagg.solana.dex.token.MintData
import java.math.BigInteger
import java.time.Instant

/**
 * A Solana pool (architecture.md 6.3). Its [quote] takes the input transfer fee, runs the [math] on the net
 * amount, then takes the output transfer fee. The object is immutable, so it is safe for many threads.
 *
 * @property epoch the current epoch, used to pick the transfer fee of each mint.
 */
class SolanaPool(
    address: Pubkey,
    override val dex: String,
    mintA: Pubkey,
    mintB: Pubkey,
    private val mintDataA: MintData,
    private val mintDataB: MintData,
    override val dataTime: Instant?,
    private val epoch: Long,
    private val math: DexMath,
) : Pool {
    override val id: PoolId = PoolId(SolanaChainRules.CHAIN, address.toBase58())
    override val tokenA: TokenId = TokenId(SolanaChainRules.CHAIN, mintA.toBase58())
    override val tokenB: TokenId = TokenId(SolanaChainRules.CHAIN, mintB.toBase58())

    override fun quote(
        input: TokenId,
        amountIn: BigInteger,
    ): QuoteResult {
        require(input == tokenA || input == tokenB) { "$input is not a token of pool $id." }
        require(amountIn.signum() > 0) { "The input amount must be above 0: $amountIn" }
        if (dataTime == null) return QuoteResult.NotEnoughLiquidity
        val aToB = input == tokenA
        val inData = if (aToB) mintDataA else mintDataB
        val outData = if (aToB) mintDataB else mintDataA
        val netIn = amountIn - fee(inData, amountIn)
        if (netIn.signum() == 0) return QuoteResult.Filled(BigInteger.ZERO)
        return when (val gross = math.swap(netIn, aToB)) {
            DexMathResult.NotEnoughLiquidity -> QuoteResult.NotEnoughLiquidity
            is DexMathResult.Gross -> QuoteResult.Filled(gross.grossOut - fee(outData, gross.grossOut))
        }
    }

    private fun fee(
        mint: MintData,
        amount: BigInteger,
    ): BigInteger = mint.transferFee?.fee(amount, epoch) ?: BigInteger.ZERO
}
