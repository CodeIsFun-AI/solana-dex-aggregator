package dexagg.solana.dex.orca.whirlpools

import java.math.BigInteger

/**
 * The tick math of `orca-so/whirlpools` (`math/tick_math.rs`): the square root price (Q64.64) of a tick, and the tick
 * of a square root price. The numbers are the same as in the program, with the same rounding.
 */
object WhirlpoolTickMath {
    /** The highest square root price of the program. */
    val MAX_SQRT_PRICE: BigInteger = BigInteger("79226673515401279992447579055")

    /** The lowest square root price of the program. */
    val MIN_SQRT_PRICE: BigInteger = BigInteger("4295048016")

    private val POSITIVE_FIRST_ODD = BigInteger("79232123823359799118286999567")
    private val POSITIVE_FIRST_EVEN = BigInteger("79228162514264337593543950336")
    private val NEGATIVE_FIRST_ODD = BigInteger("18445821805675392311")
    private val NEGATIVE_FIRST_EVEN = BigInteger("18446744073709551616")
    private const val LOG_B_2_X32 = 59543866431248L
    private const val BIT_PRECISION = 14
    private val LOG_B_P_ERR_MARGIN_LOWER_X64 = BigInteger("184467440737095516")
    private val LOG_B_P_ERR_MARGIN_UPPER_X64 = BigInteger("15793534762490258745")

    private val POSITIVE_FACTORS: List<BigInteger> =
        listOf(
            BigInteger("79236085330515764027303304731"),
            BigInteger("79244008939048815603706035061"),
            BigInteger("79259858533276714757314932305"),
            BigInteger("79291567232598584799939703904"),
            BigInteger("79355022692464371645785046466"),
            BigInteger("79482085999252804386437311141"),
            BigInteger("79736823300114093921829183326"),
            BigInteger("80248749790819932309965073892"),
            BigInteger("81282483887344747381513967011"),
            BigInteger("83390072131320151908154831281"),
            BigInteger("87770609709833776024991924138"),
            BigInteger("97234110755111693312479820773"),
            BigInteger("119332217159966728226237229890"),
            BigInteger("179736315981702064433883588727"),
            BigInteger("407748233172238350107850275304"),
            BigInteger("2098478828474011932436660412517"),
            BigInteger("55581415166113811149459800483533"),
            BigInteger("38992368544603139932233054999993551"),
        )

    private val NEGATIVE_FACTORS: List<BigInteger> =
        listOf(
            BigInteger("18444899583751176498"),
            BigInteger("18443055278223354162"),
            BigInteger("18439367220385604838"),
            BigInteger("18431993317065449817"),
            BigInteger("18417254355718160513"),
            BigInteger("18387811781193591352"),
            BigInteger("18329067761203520168"),
            BigInteger("18212142134806087854"),
            BigInteger("17980523815641551639"),
            BigInteger("17526086738831147013"),
            BigInteger("16651378430235024244"),
            BigInteger("15030750278693429944"),
            BigInteger("12247334978882834399"),
            BigInteger("8131365268884726200"),
            BigInteger("3584323654723342297"),
            BigInteger("696457651847595233"),
            BigInteger("26294789957452057"),
            BigInteger("37481735321082"),
        )

    /** The square root price (Q64.64) at [tick]. */
    fun sqrtPriceAtTick(tick: Int): BigInteger {
        val absTick = Math.abs(tick.toLong()).toInt()
        return if (tick >= 0) {
            var ratio = if (absTick and 1 != 0) POSITIVE_FIRST_ODD else POSITIVE_FIRST_EVEN
            for (i in POSITIVE_FACTORS.indices) {
                if (absTick and (2 shl i) != 0) ratio = ratio.multiply(POSITIVE_FACTORS[i]).shiftRight(96)
            }
            ratio.shiftRight(32)
        } else {
            var ratio = if (absTick and 1 != 0) NEGATIVE_FIRST_ODD else NEGATIVE_FIRST_EVEN
            for (i in NEGATIVE_FACTORS.indices) {
                if (absTick and (2 shl i) != 0) ratio = ratio.multiply(NEGATIVE_FACTORS[i]).shiftRight(64)
            }
            ratio
        }
    }

    /** The tick of [sqrtPrice] (`tick_index_from_sqrt_price`): the highest tick whose square root price is not above it. */
    fun tickAtSqrtPrice(sqrtPrice: BigInteger): Int {
        val msb = sqrtPrice.bitLength() - 1
        val log2IntegerX32 = BigInteger.valueOf((msb - 64).toLong()).shiftLeft(32)
        var bit = BigInteger.ONE.shiftLeft(63)
        var fractionX64 = BigInteger.ZERO
        var r = if (msb >= 64) sqrtPrice.shiftRight(msb - 63) else sqrtPrice.shiftLeft(63 - msb)
        var precision = 0
        while (bit.signum() > 0 && precision < BIT_PRECISION) {
            r = r.multiply(r)
            val moreThanTwo = r.shiftRight(127).toInt()
            r = r.shiftRight(63 + moreThanTwo)
            if (moreThanTwo == 1) fractionX64 += bit
            bit = bit.shiftRight(1)
            precision++
        }
        val log2X32 = log2IntegerX32 + fractionX64.shiftRight(32)
        val logBX64 = log2X32.multiply(BigInteger.valueOf(LOG_B_2_X32))
        val tickLow = (logBX64 - LOG_B_P_ERR_MARGIN_LOWER_X64).shiftRight(64).toInt()
        val tickHigh = (logBX64 + LOG_B_P_ERR_MARGIN_UPPER_X64).shiftRight(64).toInt()
        return when {
            tickLow == tickHigh -> tickLow
            sqrtPriceAtTick(tickHigh) <= sqrtPrice -> tickHigh
            else -> tickLow
        }
    }
}
