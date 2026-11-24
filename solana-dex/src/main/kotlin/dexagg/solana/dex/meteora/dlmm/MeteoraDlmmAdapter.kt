package dexagg.solana.dex.meteora.dlmm

import dexagg.solana.dex.keys.Network
import dexagg.solana.dex.keys.NetworkAddresses
import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.pool.BuildContext
import dexagg.solana.dex.pool.BuildResult
import dexagg.solana.dex.pool.DexAdapter
import dexagg.solana.dex.pool.PoolDiscovery
import dexagg.solana.dex.pool.PoolKeys
import dexagg.solana.dex.pool.PoolStatic
import dexagg.solana.dex.pool.PriceFraction
import dexagg.solana.dex.pool.SolanaAccount
import dexagg.solana.dex.pool.SolanaPool
import java.math.BigDecimal
import java.math.BigInteger
import java.math.MathContext

/** The fixed data of a DLMM pair: the common keys (token X is mint A, reserve X is vault A) and the bin step. */
data class MeteoraDlmmStatic(
    override val address: Pubkey,
    override val mintA: Pubkey,
    override val mintB: Pubkey,
    override val vaultA: Pubkey,
    override val vaultB: Pubkey,
    val binStep: Int,
) : PoolStatic

/**
 * The adapter of Meteora DLMM (architecture.md 6.4 and 6.5). Mint A is `token_x_mint`, mint B is `token_y_mint`.
 * [nextBinArrays] is how many bin arrays with liquidity [liveAccounts] names in each direction after the active one
 * (default 3). [network] decides the program address and every address derived from it (architecture.md 13.2).
 *
 * This part decodes the accounts, names the live accounts, and builds the pool with the swap math
 * ([MeteoraDlmmMath]). [spotPrice] gives the price of the active bin.
 * Every function gives `null` or a failure for broken data; none of them throws for bad chain data.
 */
class MeteoraDlmmAdapter(
    private val nextBinArrays: Int = DEFAULT_NEXT_BIN_ARRAYS,
    private val network: Network = Network.MAINNET,
) : DexAdapter {
    init {
        require(nextBinArrays >= 0) { "The number of next bin arrays cannot be negative: $nextBinArrays." }
    }

    override val dexName: String = "Meteora DLMM"
    override val programId: Pubkey = NetworkAddresses.of(network).meteoraDlmm
    override val discovery: PoolDiscovery =
        PoolDiscovery(DlmmLayout.PAIR_SIZE, DlmmLayout.PAIR_TAG, DlmmLayout.KEYS_OFFSET, DlmmLayout.KEYS_LENGTH)

    override fun decodePool(
        address: Pubkey,
        account: SolanaAccount,
    ): PoolStatic? {
        val pair = DlmmDecoder.pair(account, programId) ?: return null
        return MeteoraDlmmStatic(address, pair.mintX, pair.mintY, pair.reserveX, pair.reserveY, pair.binStep)
    }

    /**
     * The live accounts, in this order: reserve X, reserve Y, the bitmap extension address, the bin array of the
     * active bin, the next [nextBinArrays] bin arrays with liquidity upwards, then the next ones downwards. The
     * bitmap extension exists only for some pairs; the indexer reads a missing one as missing. The next arrays come
     * from the pair bitmap, and from the extension in [lastAccounts] (the last read of this pair, ADR-016) if it is
     * there and is valid. Without it, only arrays inside the pair bitmap are named.
     */
    override fun liveAccounts(
        static: PoolStatic,
        poolAccount: SolanaAccount,
        lastAccounts: Map<Pubkey, SolanaAccount?>,
    ): List<Pubkey> {
        val extensionAddress = DlmmBinArrays.bitmapExtensionAddress(static.address, programId)
        val fixed = listOf(static.vaultA, static.vaultB, extensionAddress)
        val pair = DlmmDecoder.pair(poolAccount, programId) ?: return fixed
        val active = DlmmBinArrays.indexOfBin(pair.activeId)
        if (active < DlmmBinArrays.MIN_INDEX || active > DlmmBinArrays.MAX_INDEX) return fixed
        val extension =
            lastAccounts[extensionAddress]
                ?.let { DlmmDecoder.bitmapExtension(it, programId) }
                ?.takeIf { it.lbPair == static.address }

        fun next(up: Boolean) = DlmmBinArrays.nextWithLiquidity(active, up, nextBinArrays, pair.binArrayBitmap, extension)
        val indexes = listOf(active) + next(true) + next(false)
        return fixed + indexes.map { DlmmBinArrays.binArrayAddress(static.address, it, programId) }
    }

    /**
     * Builds the pool. These are build failures: the account is not an `LbPair`; `function_type` (byte 35) is above 2;
     * `collect_fee_mode` (byte 36) is not 0 (fee from the input) or 1 ("only Y"); `status` is not 0;
     * `activation_type` is not 0 (slot) or 1 (seconds); the context has no slot for a slot type; the activation point
     * is not reached (architecture.md 6.5); the bin step is 0; the active bin is outside the bin arrays that the
     * bitmaps cover. The pair kind (architecture.md 6.5) decides whether the bins' order liquidity counts. The
     * volatility values are updated for the chain time of the context, as the program does at the start of a swap.
     */
    override fun buildPool(
        static: PoolStatic,
        poolAccount: SolanaAccount,
        accounts: Map<Pubkey, SolanaAccount?>,
        context: BuildContext,
    ): BuildResult {
        val pair =
            DlmmDecoder.pair(poolAccount, programId)
                ?: return BuildResult.Failed("The pool account is not a Meteora DLMM pair account.")
        val kind =
            pair.kind
                ?: return BuildResult.Failed(
                    "The pair field function_type has the value ${pair.functionType}; known values are 0, 1, and 2.",
                )
        if (pair.collectFeeMode != COLLECT_FEE_MODE_INPUT_ONLY && pair.collectFeeMode != COLLECT_FEE_MODE_ONLY_Y) {
            return BuildResult.Failed(
                "The pair field collect_fee_mode has the value ${pair.collectFeeMode}; known values are 0 (fee from the " +
                    "input) and 1 (only Y).",
            )
        }
        if (pair.status != PAIR_ENABLED) return BuildResult.Failed("The pair is disabled (status ${pair.status}).")
        val now =
            when (pair.activationType) {
                ACTIVATION_BY_SLOT -> {
                    context.slot
                        ?: return BuildResult.Failed("The slot is not known, so the activation point cannot be checked.")
                }

                ACTIVATION_BY_TIME -> {
                    context.chainTime.epochSecond
                }

                else -> {
                    return BuildResult.Failed("The activation type ${pair.activationType} is not known.")
                }
            }
        if (pair.activationPoint > BigInteger.valueOf(now)) {
            return BuildResult.Failed("Trading in the pair starts at point ${pair.activationPoint} and has not started (now $now).")
        }
        if (pair.binStep == 0) return BuildResult.Failed("The bin step of the pair is 0.")
        val active = DlmmBinArrays.indexOfBin(pair.activeId)
        if (active < DlmmBinArrays.MIN_INDEX || active > DlmmBinArrays.MAX_INDEX) {
            return BuildResult.Failed("The active bin ${pair.activeId} is outside the bin arrays that the bitmaps cover.")
        }
        val s = pair.staticParameters
        val v = pair.variableParameters
        // The update of the program at the start of a swap (`LbPair::update_references`).
        var indexReference = v.indexReference
        var volatilityReference = v.volatilityReference
        val elapsed = context.chainTime.epochSecond - v.lastUpdateTimestamp
        if (elapsed >= s.filterPeriod) {
            indexReference = pair.activeId
            volatilityReference = if (elapsed < s.decayPeriod) v.volatilityAccumulator * s.reductionFactor / BASIS_POINT_MAX else 0
        }
        val math =
            MeteoraDlmmMath(
                s,
                volatilityReference,
                indexReference,
                pair.activeId,
                pair.binStep,
                pair.binArrayBitmap,
                extensionState(static.address, accounts),
                binArrays(static.address, accounts),
                supportLimitOrder = kind == DlmmPairKind.LIMIT_ORDER,
                feeOnOutputWhenXtoY = pair.collectFeeMode == COLLECT_FEE_MODE_ONLY_Y,
            )
        return BuildResult.Built(
            SolanaPool(
                static.address,
                dexName,
                static.mintA,
                static.mintB,
                context.mintDataA,
                context.mintDataB,
                context.dataTime,
                context.epoch,
                math,
            ),
        )
    }

    private fun extensionState(
        pairAddress: Pubkey,
        accounts: Map<Pubkey, SolanaAccount?>,
    ): DlmmExtensionState {
        val address = DlmmBinArrays.bitmapExtensionAddress(pairAddress, programId)
        if (!accounts.containsKey(address)) return DlmmExtensionState.Unknown
        val account = accounts[address] ?: return DlmmExtensionState.Absent
        val extension = DlmmDecoder.bitmapExtension(account, programId)
        return if (extension != null &&
            extension.lbPair == pairAddress
        ) {
            DlmmExtensionState.Present(extension)
        } else {
            DlmmExtensionState.Unknown
        }
    }

    /** The valid bin arrays of this pair among [accounts], by index. An account at a wrong address is left out. */
    private fun binArrays(
        pairAddress: Pubkey,
        accounts: Map<Pubkey, SolanaAccount?>,
    ): Map<Long, DlmmBinArray> {
        val arrays = mutableMapOf<Long, DlmmBinArray>()
        for ((address, account) in accounts) {
            val array = account?.let { DlmmDecoder.binArray(it, programId) } ?: continue
            if (array.lbPair != pairAddress) continue
            if (array.index < DlmmBinArrays.MIN_INDEX || array.index > DlmmBinArrays.MAX_INDEX) continue
            if (DlmmBinArrays.binArrayAddress(pairAddress, array.index, programId) == address) arrays[array.index] = array
        }
        return arrays
    }

    override fun decodeKeys(
        address: Pubkey,
        slice: ByteArray,
    ): PoolKeys? {
        if (slice.size < DlmmLayout.KEYS_LENGTH) return null

        fun at(offset: Int) = DlmmLayout.key(slice, offset - DlmmLayout.KEYS_OFFSET)
        return PoolKeys(
            address,
            dexName,
            at(DlmmLayout.PAIR_MINT_X),
            at(DlmmLayout.PAIR_MINT_Y),
            at(DlmmLayout.PAIR_RESERVE_X),
            at(DlmmLayout.PAIR_RESERVE_Y),
        )
    }

    /**
     * The price of the active bin: `(1 + binStep / 10,000) ^ activeId`, as a `BigDecimal` with 30 digits, turned into a
     * fraction. `null` if the account is not a pair, the pair is not enabled, or the active id is outside the program's bin range. For USD prices only, never for swap math.
     */
    override fun spotPrice(
        static: PoolStatic,
        poolAccount: SolanaAccount,
        vaultAmounts: Pair<BigInteger, BigInteger>,
    ): PriceFraction? {
        val pair = DlmmDecoder.pair(poolAccount, programId) ?: return null
        if (pair.status != PAIR_ENABLED) return null
        if (pair.activeId < -MAX_BIN_ID_MAGNITUDE || pair.activeId > MAX_BIN_ID_MAGNITUDE) return null
        val base = BigDecimal.ONE + BigDecimal(pair.binStep).divide(BigDecimal(BASIS_POINT_MAX), PRICE_DIGITS)
        val power = base.pow(Math.abs(pair.activeId), PRICE_DIGITS)
        val price = if (pair.activeId < 0) BigDecimal.ONE.divide(power, PRICE_DIGITS) else power
        if (price.signum() <= 0) return null
        val unscaled = price.unscaledValue()
        val scale = price.scale()
        return if (scale >= 0) {
            PriceFraction(unscaled, BigInteger.TEN.pow(scale))
        } else {
            PriceFraction(unscaled * BigInteger.TEN.pow(-scale), BigInteger.ONE)
        }
    }

    companion object {
        /** How many bin arrays with liquidity are read in each direction after the active one (architecture.md 6.5). */
        const val DEFAULT_NEXT_BIN_ARRAYS = 3

        private const val PAIR_ENABLED = 0
        private const val COLLECT_FEE_MODE_INPUT_ONLY = 0
        private const val COLLECT_FEE_MODE_ONLY_Y = 1
        private const val ACTIVATION_BY_SLOT = 0
        private const val ACTIVATION_BY_TIME = 1
        private const val BASIS_POINT_MAX = 10_000L

        /** The largest bin id the DLMM program allows (SDK 1.7.5); a bigger one is bad data and gives no price. */
        private const val MAX_BIN_ID_MAGNITUDE = 443_636
        private val PRICE_DIGITS = MathContext(30)
    }
}
