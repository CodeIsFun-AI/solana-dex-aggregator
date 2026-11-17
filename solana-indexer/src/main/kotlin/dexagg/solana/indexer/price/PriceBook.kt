package dexagg.solana.indexer.price

import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.pool.PriceFraction
import dexagg.solana.indexer.registry.CompactPoolConsumer
import dexagg.solana.indexer.registry.PoolRegistry
import dexagg.solana.indexer.registry.TokenView
import java.math.BigDecimal
import java.math.BigInteger
import java.math.MathContext

/** Gives the decimals of a token from its mint data (architecture.md 6.2), or `null` when the mint data is not read yet. */
fun interface MintDecimals {
    /** The decimals of [mint], or `null`. */
    fun decimalsOf(mint: Pubkey): Int?
}

/** What one computation of the price book found. Internal: prices never leave the indexer (architecture.md 7.4, FX-5). */
internal class PriceBookResult(
    /** The USD price of one whole token, for every token that has a price. */
    val prices: Map<Pubkey, BigDecimal>,
    /** The USD liquidity of every pool with liquidity above 0, when the book was asked to collect it; else empty. */
    val liquidity: Map<Pubkey, BigDecimal>,
    /** Pools that are now above the limit and were not indexed. */
    val joined: List<Pubkey>,
    /** Pools that are now at or below the limit and were indexed. */
    val left: List<Pubkey>,
    /** The number of pools above the limit now. */
    val indexedCount: Int,
    /** Tokens whose decimals a price needed and [MintDecimals] did not give. The mint reader should read them. */
    val missingDecimals: Set<Pubkey>,
    /** Every token with a price, the anchor mints included. */
    val pricedTokens: Set<Pubkey>,
    /**
     * Pools that a price round could use as a source (architecture.md 7.5): the other-token vault is worth at least
     * 1,000 USD and the other token is priced, the target token has no price, and the pool has no spot price yet.
     * Their pool account is read for the spot price.
     */
    val sourceCandidates: List<Pubkey>,
)

/**
 * The price book (architecture.md 7.4): prices, the liquidity of every pool, and the indexed set, computed from the
 * data in the registry, with no RPC call. The registry is not changed: the caller applies [PriceBookResult.joined]
 * and [PriceBookResult.left].
 */
internal class PriceBook(
    private val registry: PoolRegistry,
    private val anchorMints: Set<Pubkey>,
    private val liquidityLimitUsd: BigDecimal,
    private val decimals: MintDecimals,
    private val collectLiquidity: Boolean = false,
) {
    /** Computes prices (rounds 0 to 3), the liquidity of every pool, and the changes of the indexed set. */
    fun compute(): PriceBookResult = registry.withTokens { view -> Run(view).execute() }

    private inner class Run(
        private val view: TokenView,
    ) {
        private val tokenCount = view.tokenCount
        private val roundOf = IntArray(tokenCount) { NO_PRICE }
        private val price = arrayOfNulls<BigDecimal>(tokenCount)
        private val decimalsOf = IntArray(tokenCount) { NOT_ASKED }
        private val missing = LinkedHashSet<Int>()
        private val candidateIds = LinkedHashSet<Int>()

        fun execute(): PriceBookResult {
            for (anchor in anchorMints) {
                val token = view.tokenNumber(anchor)
                if (token >= 0) {
                    roundOf[token] = 0
                    price[token] = BigDecimal.ONE
                }
            }
            for (round in 1..LAST_ROUND) priceRound(round)
            return liquidityAndSet()
        }

        private fun decimalsFor(token: Int): Int {
            var known = decimalsOf[token]
            if (known == NOT_ASKED) {
                known = decimals.decimalsOf(view.mint(token)) ?: UNKNOWN
                decimalsOf[token] = known
                if (known == UNKNOWN) missing.add(token)
            }
            return known
        }

        private fun worth(
            amount: Long,
            token: Int,
            decimals: Int,
        ): BigDecimal = BigDecimal(unsigned(amount)).scaleByPowerOfTen(-decimals).multiply(price[token])

        private fun priceRound(round: Int) {
            val bestWorth = HashMap<Int, BigDecimal>()
            val bestPrice = HashMap<Int, BigDecimal>()

            fun consider(
                poolId: Int,
                other: Int,
                target: Int,
                otherAmount: Long,
                spot: PriceFraction?,
                otherIsA: Boolean,
            ) {
                val otherRound = roundOf[other]
                if (otherRound < 0 || otherRound >= round || roundOf[target] != NO_PRICE) return
                val otherDecimals = decimalsFor(other)
                if (otherDecimals == UNKNOWN) return
                val value = worth(otherAmount, other, otherDecimals)
                if (value < SOURCE_MIN_USD) return
                // Only a pool with no spot price yet is a source candidate (architecture.md 7.5): its pool account
                // is read for the spot price. A pool whose spot price is known needs no read.
                if (spot == null) {
                    candidateIds.add(poolId)
                    return
                }
                val targetDecimals = decimalsFor(target)
                if (targetDecimals == UNKNOWN) return
                val best = bestWorth[target]
                if (best != null && value <= best) return
                val candidate = priceFromSpot(price[other]!!, spot, otherIsA, otherDecimals, targetDecimals) ?: return
                bestWorth[target] = value
                bestPrice[target] = candidate
            }
            registry.forEachCompact(
                CompactPoolConsumer { id, tokenA, tokenB, amountA, hasAmountA, amountB, hasAmountB, spot, _ ->
                    if (tokenA == tokenB) return@CompactPoolConsumer
                    if (hasAmountA) consider(id, tokenA, tokenB, amountA, spot, true)
                    if (hasAmountB) consider(id, tokenB, tokenA, amountB, spot, false)
                },
            )
            for ((token, value) in bestPrice) {
                roundOf[token] = round
                price[token] = value
            }
        }

        private fun liquidityAndSet(): PriceBookResult {
            val limit = liquidityLimitUsd
            val joinedIds = ArrayList<Int>()
            val leftIds = ArrayList<Int>()
            val liquidity = HashMap<Int, BigDecimal>()
            var indexedCount = 0
            registry.forEachCompact(
                CompactPoolConsumer { id, tokenA, tokenB, amountA, hasAmountA, amountB, hasAmountB, _, indexed ->
                    var total = BigDecimal.ZERO
                    if (hasAmountA && roundOf[tokenA] >= 0) total = total.add(vaultValue(tokenA, amountA))
                    if (hasAmountB && roundOf[tokenB] >= 0) total = total.add(vaultValue(tokenB, amountB))
                    if (collectLiquidity && total.signum() > 0) liquidity[id] = total
                    val above = total > limit
                    if (above) indexedCount++
                    if (above && !indexed) {
                        joinedIds.add(id)
                    } else if (!above && indexed) {
                        leftIds.add(id)
                    }
                },
            )
            val prices = HashMap<Pubkey, BigDecimal>()
            for (token in 0 until tokenCount) if (roundOf[token] >= 0) prices[view.mint(token)] = price[token]!!
            return PriceBookResult(
                prices = prices,
                liquidity = liquidity.entries.associate { view.poolAddress(it.key) to it.value },
                joined = joinedIds.map(view::poolAddress),
                left = leftIds.map(view::poolAddress),
                indexedCount = indexedCount,
                missingDecimals = missing.mapTo(LinkedHashSet()) { view.mint(it) },
                pricedTokens = prices.keys.toSet(),
                sourceCandidates = candidateIds.map(view::poolAddress),
            )
        }

        private fun vaultValue(
            token: Int,
            amount: Long,
        ): BigDecimal {
            if (amount == 0L) return BigDecimal.ZERO
            val tokenDecimals = decimalsFor(token)
            return if (tokenDecimals == UNKNOWN) BigDecimal.ZERO else worth(amount, token, tokenDecimals)
        }
    }

    private companion object {
        const val LAST_ROUND = 3
        const val NO_PRICE = -1
        const val NOT_ASKED = -2
        const val UNKNOWN = -3
        val SOURCE_MIN_USD: BigDecimal = BigDecimal(1_000)
        val MATH = MathContext(34)

        fun unsigned(value: Long): BigInteger =
            if (value >= 0) BigInteger.valueOf(value) else BigInteger.valueOf(value).add(BigInteger.ONE.shiftLeft(64))

        /**
         * The price of the target token from the other token's price and the pool spot price (one smallest unit of A
         * in smallest units of B), with both decimals; `null` when the spot price is not usable or the result is 0.
         */
        fun priceFromSpot(
            otherPrice: BigDecimal,
            spot: PriceFraction,
            otherIsA: Boolean,
            otherDecimals: Int,
            targetDecimals: Int,
        ): BigDecimal? {
            if (spot.numerator.signum() <= 0 || spot.denominator.signum() <= 0) return null
            val num = BigDecimal(spot.numerator)
            val den = BigDecimal(spot.denominator)
            // Target is A (other is B): one whole A = 10^decA * num/den smallest B = that / 10^decB whole B.
            val result =
                if (otherIsA) {
                    otherPrice.multiply(den.divide(num, MATH), MATH).scaleByPowerOfTen(targetDecimals - otherDecimals)
                } else {
                    otherPrice.multiply(num.divide(den, MATH), MATH).scaleByPowerOfTen(targetDecimals - otherDecimals)
                }
            return if (result.signum() > 0) result else null
        }
    }
}
