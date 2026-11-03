package dexagg.solana.dex.meteora.dlmm

import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.pool.SolanaAccount
import java.math.BigInteger

/** The fixed fee settings of a pair (`StaticParameters`). */
data class DlmmStaticParameters(
    val baseFactor: Int,
    val filterPeriod: Int,
    val decayPeriod: Int,
    val reductionFactor: Int,
    val variableFeeControl: Long,
    val maxVolatilityAccumulator: Long,
    val minBinId: Int,
    val maxBinId: Int,
    /** The part of the fee for the protocol, in parts per 10,000. */
    val protocolShare: Int,
    val baseFeePowerFactor: Int,
)

/** The changing fee state of a pair (`VariableParameters`). */
data class DlmmVariableParameters(
    val volatilityAccumulator: Long,
    val volatilityReference: Long,
    val indexReference: Int,
    /** The time (seconds) of the last update of the fee state. */
    val lastUpdateTimestamp: Long,
)

/** The fields of an `LbPair` account that the swap needs. */
data class DlmmPair(
    val staticParameters: DlmmStaticParameters,
    val variableParameters: DlmmVariableParameters,
    val activeId: Int,
    /** The step between two bins, in basis points: the price of bin `i` is `(1 + binStep / 10,000) ^ i`. */
    val binStep: Int,
    /** 0 if the pair is enabled, 1 if it is disabled. */
    val status: Int,
    val pairType: Int,
    /** 0 if [activationPoint] is a slot, 1 if it is a time in seconds. */
    val activationType: Int,
    val mintX: Pubkey,
    val mintY: Pubkey,
    val reserveX: Pubkey,
    val reserveY: Pubkey,
    /** The pair's own bitmap of bin arrays with liquidity: bin array index -512 to 511 are bits 0 to 1023 (u1024). */
    val binArrayBitmap: BigInteger,
    /** The slot or time (see [activationType]) when trading starts (u64). */
    val activationPoint: BigInteger,
)

/** A decoded `BinArrayBitmapExtension`: the bitmap rows for bin array indexes from 512 up and from -513 down. */
data class DlmmBitmapExtension(
    val lbPair: Pubkey,
    /** 12 rows of 512 bits; row 0 starts at bin array index 512. */
    val positive: List<BigInteger>,
    /** 12 rows of 512 bits; row 0 starts at bin array index -513 and goes down. */
    val negative: List<BigInteger>,
)

/** One bin: the amounts of both tokens and the price (Q64.64, token Y per token X in smallest units). */
data class DlmmBin(
    val amountX: BigInteger,
    val amountY: BigInteger,
    val price: BigInteger,
)

/** A decoded `BinArray`: 70 bins from `index * 70`. */
data class DlmmBinArray(
    val index: Long,
    val lbPair: Pubkey,
    val bins: List<DlmmBin>,
) {
    /** The id of the first bin of the array. */
    val startBinId: Long get() = index * DlmmLayout.BINS_PER_ARRAY
}

/**
 * Decoders of the DLMM accounts. Each checks the owner, the data size, and the Anchor discriminator first, and gives
 * `null` for any account that fails a check. None of them throws for bad chain data.
 */
object DlmmDecoder {
    /** The pair, or `null` if [account] is not an `LbPair` of [owner]. */
    fun pair(
        account: SolanaAccount,
        owner: Pubkey = MeteoraDlmmAdapter.PROGRAM_ID,
    ): DlmmPair? {
        val d = account.data
        if (account.owner != owner || d.size != DlmmLayout.PAIR_SIZE || !DlmmLayout.hasTag(d, DlmmLayout.PAIR_TAG)) return null
        return DlmmPair(
            staticParameters =
                DlmmStaticParameters(
                    baseFactor = DlmmLayout.u16(d, DlmmLayout.PAIR_BASE_FACTOR),
                    filterPeriod = DlmmLayout.u16(d, DlmmLayout.PAIR_FILTER_PERIOD),
                    decayPeriod = DlmmLayout.u16(d, DlmmLayout.PAIR_DECAY_PERIOD),
                    reductionFactor = DlmmLayout.u16(d, DlmmLayout.PAIR_REDUCTION_FACTOR),
                    variableFeeControl = DlmmLayout.u32(d, DlmmLayout.PAIR_VARIABLE_FEE_CONTROL),
                    maxVolatilityAccumulator = DlmmLayout.u32(d, DlmmLayout.PAIR_MAX_VOLATILITY_ACCUMULATOR),
                    minBinId = DlmmLayout.i32(d, DlmmLayout.PAIR_MIN_BIN_ID),
                    maxBinId = DlmmLayout.i32(d, DlmmLayout.PAIR_MAX_BIN_ID),
                    protocolShare = DlmmLayout.u16(d, DlmmLayout.PAIR_PROTOCOL_SHARE),
                    baseFeePowerFactor = DlmmLayout.u8(d, DlmmLayout.PAIR_BASE_FEE_POWER_FACTOR),
                ),
            variableParameters =
                DlmmVariableParameters(
                    volatilityAccumulator = DlmmLayout.u32(d, DlmmLayout.PAIR_VOLATILITY_ACCUMULATOR),
                    volatilityReference = DlmmLayout.u32(d, DlmmLayout.PAIR_VOLATILITY_REFERENCE),
                    indexReference = DlmmLayout.i32(d, DlmmLayout.PAIR_INDEX_REFERENCE),
                    lastUpdateTimestamp = DlmmLayout.i64(d, DlmmLayout.PAIR_LAST_UPDATE_TIMESTAMP),
                ),
            activeId = DlmmLayout.i32(d, DlmmLayout.PAIR_ACTIVE_ID),
            binStep = DlmmLayout.u16(d, DlmmLayout.PAIR_BIN_STEP),
            status = DlmmLayout.u8(d, DlmmLayout.PAIR_STATUS),
            pairType = DlmmLayout.u8(d, DlmmLayout.PAIR_TYPE),
            activationType = DlmmLayout.u8(d, DlmmLayout.PAIR_ACTIVATION_TYPE),
            mintX = DlmmLayout.key(d, DlmmLayout.PAIR_MINT_X),
            mintY = DlmmLayout.key(d, DlmmLayout.PAIR_MINT_Y),
            reserveX = DlmmLayout.key(d, DlmmLayout.PAIR_RESERVE_X),
            reserveY = DlmmLayout.key(d, DlmmLayout.PAIR_RESERVE_Y),
            binArrayBitmap = DlmmLayout.leUnsigned(d, DlmmLayout.PAIR_BIN_ARRAY_BITMAP, DlmmLayout.PAIR_BITMAP_WORDS * 8),
            activationPoint = DlmmLayout.u64(d, DlmmLayout.PAIR_ACTIVATION_POINT),
        )
    }

    /** The bitmap extension, or `null` if [account] is not a `BinArrayBitmapExtension` of [owner]. */
    fun bitmapExtension(
        account: SolanaAccount,
        owner: Pubkey = MeteoraDlmmAdapter.PROGRAM_ID,
    ): DlmmBitmapExtension? {
        val d = account.data
        if (account.owner != owner || d.size != DlmmLayout.EXTENSION_SIZE || !DlmmLayout.hasTag(d, DlmmLayout.EXTENSION_TAG)) {
            return null
        }

        fun rows(start: Int) =
            List(DlmmLayout.EXTENSION_ROWS) {
                DlmmLayout.leUnsigned(d, start + it * DlmmLayout.EXTENSION_ROW_BYTES, DlmmLayout.EXTENSION_ROW_BYTES)
            }
        return DlmmBitmapExtension(
            lbPair = DlmmLayout.key(d, DlmmLayout.EXTENSION_PAIR),
            positive = rows(DlmmLayout.EXTENSION_POSITIVE),
            negative = rows(DlmmLayout.EXTENSION_NEGATIVE),
        )
    }

    /** The bin array, or `null` if [account] is not a `BinArray` of [owner]. */
    fun binArray(
        account: SolanaAccount,
        owner: Pubkey = MeteoraDlmmAdapter.PROGRAM_ID,
    ): DlmmBinArray? {
        val d = account.data
        if (account.owner != owner || d.size != DlmmLayout.BIN_ARRAY_SIZE || !DlmmLayout.hasTag(d, DlmmLayout.BIN_ARRAY_TAG)) {
            return null
        }
        val bins =
            List(DlmmLayout.BINS_PER_ARRAY) {
                val base = DlmmLayout.ARRAY_BINS + it * DlmmLayout.BIN_SIZE
                DlmmBin(
                    amountX = DlmmLayout.u64(d, base + DlmmLayout.BIN_AMOUNT_X),
                    amountY = DlmmLayout.u64(d, base + DlmmLayout.BIN_AMOUNT_Y),
                    price = DlmmLayout.u128(d, base + DlmmLayout.BIN_PRICE),
                )
            }
        return DlmmBinArray(DlmmLayout.i64(d, DlmmLayout.ARRAY_INDEX), DlmmLayout.key(d, DlmmLayout.ARRAY_PAIR), bins)
    }
}
