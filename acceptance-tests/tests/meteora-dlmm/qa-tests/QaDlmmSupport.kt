package dexagg.solana.dex.meteora.dlmm.qasupport

// Shared support for QA's acceptance tests of Meteora DLMM (SOLANADEXA-54, SOLANADEXA-100, and SOLANADEXA-101).
// It loads the saved real mainnet accounts, drives the product only through its public API, and holds QA's own
// exact-input swap of the DLMM program as `@meteora-ag/dlmm` 1.9.14 models it (`swapQuote`, `swapExactInQuoteAtBin`,
// `getExactInFillAmountResult`, `getLimitOrderAmountsBySwapDirection`, `getBinMaxAmountOut`), written in BigInteger
// from the public program rules. The reference reads the raw bytes of the saved accounts; it does not use product code.

import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.meteora.dlmm.MeteoraDlmmAdapter
import dexagg.solana.dex.meteora.dlmm.MeteoraDlmmStatic
import dexagg.solana.dex.pool.BuildContext
import dexagg.solana.dex.pool.BuildResult
import dexagg.solana.dex.pool.SolanaAccount
import dexagg.solana.dex.pool.SolanaPool
import dexagg.solana.dex.token.MintData
import java.math.BigInteger
import java.time.Instant
import java.util.Base64
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.fail
import dexagg.solana.dex.keys.Network

val PROGRAM: Pubkey = Pubkey.fromBase58("LBUZKhRxPF3XUpBCjp4YzTKgLccjZhTSDM9YuVaPwxo")
val NO_FEE: MintData = MintData(6, null, null)
val DATA_TIME: Instant = Instant.ofEpochSecond(1_800_000_000)

/** A saved pair: its fixture name, its address, and the bin array indexes of its saved arrays. */
class Fx(val name: String, val address: String, val arrays: List<Long>)

val BS10 = Fx("sol-usdc-bs10", "BGm1tav58oGcsQJehL9WXBFXF7D27vZsKefj4xJKD5Y", (-38L..-32L).toList())
val BS4 = Fx("sol-usdc-bs4", "5rCf1DM8LjKTw4YqhnoLcngyZYeNnQqztScTogYHAS6", (-89L..-83L).toList())
val BS2 = Fx("extension-bs2", "HDhWhQCBrSh9xNWmNtsTi86eWj3yCoEiaRodjgNydo1b", (642L..648L).toList())

/** A real mainnet pair whose pair byte 36 is already 1 (SOLANADEXA-101): bin arrays -17 to -11. */
val FEE1 = Fx("fee-mode-1-bs30", "8uwFMFCUDi61rgT1e6bUuDEfaUcN6roSoL7qHkp2NtHk", (-17L..-11L).toList())
val ALL = listOf(BS10, BS4, BS2)
val FEE_MODE_1 = listOf(BS10, BS4, BS2, FEE1)

/** A saved account: its comment header and its bytes. */
class Saved(val header: String, val bytes: ByteArray) {
    val address: Pubkey =
        Pubkey.fromBase58(Regex(" ([1-9A-HJ-NP-Za-km-z]{32,44}), owner ").find(header)?.groupValues?.get(1) ?: fail("no address in: $header"))
    val slot: Long = Regex("slot (\\d+)").find(header)?.groupValues?.get(1)?.toLong() ?: fail("no slot in: $header")
}

/** A saved base64 fixture in `src/test/resources/fixtures`, e.g. `saved("sol-usdc-bs10-pair")`. */
fun saved(file: String): Saved {
    val lines =
        object {}.javaClass.getResourceAsStream("/fixtures/meteora-dlmm-$file.b64")?.bufferedReader()?.readLines()
            ?: fail("fixture $file is missing")
    return Saved(lines.first(), Base64.getDecoder().decode(lines.filterNot { it.startsWith("#") || it.isBlank() }.joinToString("")))
}

fun arrayFile(
    f: Fx,
    index: Long,
) = "${f.name}-binarray${if (index < 0) "m" else ""}${Math.abs(index)}"

fun le(
    d: ByteArray,
    offset: Int,
    length: Int,
): BigInteger = BigInteger(1, d.copyOfRange(offset, offset + length).reversedArray())

fun leSigned(
    d: ByteArray,
    offset: Int,
    length: Int,
): BigInteger = BigInteger(d.copyOfRange(offset, offset + length).reversedArray())

fun bi(v: Long) = BigInteger.valueOf(v)

fun acc(bytes: ByteArray) = SolanaAccount(PROGRAM, bytes)

/** The same saved pair with pair byte 35 set to 1: a liquidity mining pair (research SOLANADEXA-80 section 1.2). */
fun liquidityMiningPair(pair: ByteArray): ByteArray = pair.copyOf().also { it[35] = 1 }

/** The same saved pair with pair byte 36 set to 1: fee mode 1 ("only Y", research SOLANADEXA-80 section 1.2). */
fun feeMode1Pair(pair: ByteArray): ByteArray = pair.copyOf().also { it[36] = 1 }

/** The same saved pair with pair byte 36 back to 0: fee mode 0, for the comparison with fee mode 1. */
fun feeMode0Pair(pair: ByteArray): ByteArray = pair.copyOf().also { it[36] = 0 }

/** The same saved pair with pair byte 35 = 0 and a reward 0 mint: a liquidity mining pair by its reward mint. */
fun rewardMiningPair(pair: ByteArray): ByteArray =
    pair.copyOf().also {
        it[35] = 0
        Pubkey.fromBase58("LFG1ezantSY2LPX8jRz2qa31pPEhpwN9msFDzZw4T9Q").toBytes().copyInto(it, 264)
    }

/** One saved pair with all its saved accounts. */
class World(val fx: Fx, pairOverride: ByteArray? = null) {
    val pairSaved = saved("${fx.name}-pair")
    val pair: ByteArray = pairOverride ?: pairSaved.bytes
    val address: Pubkey = pairSaved.address
    val extSaved = saved("${fx.name}-extension")
    val reserveX = saved("${fx.name}-reservex")
    val reserveY = saved("${fx.name}-reservey")
    val arrays: Map<Long, Saved> = fx.arrays.associateWith { saved(arrayFile(fx, it)) }
    val slot: Long = pairSaved.slot
    val mintX: Pubkey = Pubkey.fromBytes(pair.copyOfRange(88, 120))
    val activeId: Int = leSigned(pair, 76, 4).toInt()
    val binStep: Int = le(pair, 80, 2).toInt()
    val lastUpdate: Long = leSigned(pair, 56, 8).toLong()
    val filterPeriod: Long = le(pair, 10, 2).toLong()
    val decayPeriod: Long = le(pair, 12, 2).toLong()

    val extensionAddress: Pubkey get() = extSaved.address

    /** Bit p of the 128 bytes at 584 is bin array index p - 512; extension rows at 40 (512 + p) and 808 (-513 - p). */
    val flagged: Set<Long> by lazy {
        val out = mutableSetOf<Long>()
        for (p in 0 until 1024) if ((pair[584 + p / 8].toInt() shr (p % 8)) and 1 == 1) out += p - 512L
        val e = extSaved.bytes
        for (p in 0 until 12 * 512) {
            if ((e[40 + p / 8].toInt() shr (p % 8)) and 1 == 1) out += 512L + p
            if ((e[808 + p / 8].toInt() shr (p % 8)) and 1 == 1) out += -513L - p
        }
        out
    }

    fun staticData(a: MeteoraDlmmAdapter = MeteoraDlmmAdapter(Network.MAINNET)): MeteoraDlmmStatic =
        assertNotNull(a.decodePool(address, acc(pair))) as MeteoraDlmmStatic

    /**
     * The accounts of a read: reserves, extension, and the bin arrays except [without]. [arrayBytes] replaces the saved
     * bytes of the bin arrays it names, by index.
     */
    fun accounts(
        without: Set<Long> = emptySet(),
        withExtension: Boolean = true,
        arrayBytes: Map<Long, ByteArray> = emptyMap(),
    ): Map<Pubkey, SolanaAccount?> {
        val m = LinkedHashMap<Pubkey, SolanaAccount?>()
        m[reserveX.address] = acc(reserveX.bytes)
        m[reserveY.address] = acc(reserveY.bytes)
        m[extensionAddress] = if (withExtension) acc(extSaved.bytes) else null
        for ((i, s) in arrays) if (i !in without) m[s.address] = acc(arrayBytes[i] ?: s.bytes)
        return m
    }

    fun context(
        time: Long,
        slot: Long? = this.slot,
        a: MintData = NO_FEE,
        b: MintData = NO_FEE,
        epoch: Long = 7,
    ) = BuildContext(epoch, Instant.ofEpochSecond(time), DATA_TIME, a, b, slot)

    fun build(
        time: Long,
        pairBytes: ByteArray = pair,
        accounts: Map<Pubkey, SolanaAccount?> = accounts(),
        slot: Long? = this.slot,
        a: MintData = NO_FEE,
        b: MintData = NO_FEE,
    ): BuildResult = MeteoraDlmmAdapter(Network.MAINNET).buildPool(staticData(), acc(pairBytes), accounts, context(time, slot, a, b))

    fun pool(
        time: Long,
        accounts: Map<Pubkey, SolanaAccount?> = accounts(),
        a: MintData = NO_FEE,
        b: MintData = NO_FEE,
    ): SolanaPool {
        val r = build(time, accounts = accounts, a = a, b = b)
        return assertIs<BuildResult.Built>(r, "build failed: $r").pool
    }

    /** The chain times that touch the three edges of the variable fee update: no update, update, full decay. */
    fun times(): List<Long> = listOf(lastUpdate + filterPeriod - 1, lastUpdate + filterPeriod, lastUpdate + decayPeriod)

    /** The bin array index that holds [binId]. */
    fun arrayIndexOf(binId: Int): Long = Math.floorDiv(binId, 70).toLong()

    /** The byte offset of [binId] in its bin array account (the first bin starts at byte 56). */
    fun binOffset(binId: Int): Int = 56 + 144 * (binId - arrayIndexOf(binId).toInt() * 70)
}

/** The result of QA's reference swap: the gross output (null: not enough liquidity) and the bin ids it took from. */
class RefResult(val out: BigInteger?, val touched: List<Int>)

val FEE_PRECISION: BigInteger = bi(1_000_000_000)
val MAX_FEE_RATE: BigInteger = bi(100_000_000)
private val BASIS_POINT_MAX = 10_000L
private val VARIABLE_FEE_SCALE: BigInteger = bi(100_000_000_000)
private val VARIABLE_FEE_ROUNDING: BigInteger = bi(99_999_999_999)

/** True when the pair bytes say that the bins hold limit order state (SDK 1.9.14 `isSupportLimitOrder`). */
fun supportLimitOrder(pair: ByteArray): Boolean {
    val functionType = pair[35].toInt() and 0xff
    val none = ByteArray(32)
    return when (functionType) {
        2 -> true
        1 -> false
        0 -> pair.copyOfRange(264, 296).contentEquals(none) && pair.copyOfRange(408, 440).contentEquals(none)
        else -> fail("pair byte 35 has the unknown value $functionType")
    }
}

/**
 * True when the fee of this direction comes from the input (SDK 1.9.14 `getFeeMode`): always with fee mode 0; with fee
 * mode 1 ("only Y") only when Y is swapped for X, because X to Y takes the fee from the output (architecture.md 6.5).
 */
fun feeOnInput(
    pair: ByteArray,
    swapForY: Boolean,
): Boolean =
    when (pair[36].toInt() and 0xff) {
        0 -> true
        1 -> !swapForY
        else -> fail("pair byte 36 has the value ${pair[36].toInt() and 0xff}; known values are 0 and 1")
    }

/** QA's own exact-input swap of the DLMM program, as SDK 1.9.14 `swapQuote` models it, on the raw bytes. */
fun reference(
    w: World,
    arrays: Map<Long, ByteArray>,
    now: Long,
    aToB: Boolean,
    amountIn: BigInteger,
): RefResult {
    val p = w.pair
    val baseFactor = le(p, 8, 2)
    val filterPeriod = le(p, 10, 2).toLong()
    val decayPeriod = le(p, 12, 2).toLong()
    val reduction = le(p, 14, 2)
    val vfc = le(p, 16, 4)
    val maxVa = le(p, 20, 4)
    val power = le(p, 34, 1).toInt()
    val binStep = bi(w.binStep.toLong())
    var va = le(p, 40, 4)
    var vr = le(p, 44, 4)
    var indexRef = leSigned(p, 48, 4).toInt()
    val elapsed = now - leSigned(p, 56, 8).toLong()
    var active = w.activeId
    if (elapsed >= filterPeriod) {
        indexRef = active
        vr = if (elapsed < decayPeriod) va.multiply(reduction).divide(bi(10_000)) else BigInteger.ZERO
    }
    val baseFee = baseFactor.multiply(binStep).multiply(bi(10)).multiply(bi(10).pow(power))
    fun rate(): BigInteger {
        val sq = va.multiply(binStep).pow(2).multiply(vfc)
        val variable = sq.add(VARIABLE_FEE_ROUNDING).divide(VARIABLE_FEE_SCALE)
        return baseFee.add(variable).min(MAX_FEE_RATE)
    }

    val limitOrder = supportLimitOrder(p)
    val feeIn = feeOnInput(p, aToB)
    var left = amountIn
    var out = BigInteger.ZERO
    val touched = mutableListOf<Int>()
    val up = !aToB
    while (left.signum() > 0) {
        if (Math.abs(active) > 443_636 + 70) return RefResult(null, touched)
        val idx = Math.floorDiv(active, 70).toLong()
        val next = nextFlagged(w, idx, up) ?: return RefResult(null, touched)
        val arr = arrays[next] ?: return RefResult(null, touched)
        if (next != idx) {
            active = if (up) (next * 70).toInt() else (next * 70 + 69).toInt()
            continue
        }
        val o = 56 + 144 * (active - idx * 70).toInt()
        val amountX = le(arr, o, 8)
        val amountY = le(arr, o + 8, 8)
        val price = le(arr, o + 16, 16)
        val marketMaking = if (aToB) amountY else amountX
        var processed = BigInteger.ZERO
        var open = BigInteger.ZERO
        if (limitOrder) {
            val askSide = (arr[o + 140].toInt() and 0xff) == 1
            val counts = if (aToB) !askSide else askSide
            if (counts) {
                open = le(arr, o + 112, 8)
                processed = le(arr, o + 128, 8)
            }
        }
        val maxOut = marketMaking.add(processed).add(open)
        if (maxOut.signum() > 0 && price.signum() > 0) {
            va = maxVa.min(vr.add(bi(Math.abs(indexRef - active).toLong()).multiply(bi(10_000))))
            val r = rate()
            val excluded = if (feeIn) left.subtract(ceilDiv(left.multiply(r), FEE_PRECISION)) else left
            val fill = fillSegments(excluded, listOf(marketMaking, processed, open), price, aToB)
            // With the fee on the output, the bin takes it from its whole output (`getExcludedFeeAmount`, rounded up).
            out =
                out.add(
                    if (feeIn) fill.out else fill.out.subtract(ceilDiv(fill.out.multiply(r), FEE_PRECISION)),
                )
            val usedIn =
                if (fill.left.signum() != 0) {
                    if (feeIn) includedFee(fill.used, r) else fill.used
                } else {
                    left
                }
            if (usedIn.signum() > 0) {
                left = left.subtract(usedIn)
                touched += active
            }
        }
        if (left.signum() > 0) active += if (aToB) -1 else 1
    }
    return RefResult(out, touched)
}

/** The next bin array index with the bitmap bit set from [from] (included) in the direction, or null. */
private fun nextFlagged(
    w: World,
    from: Long,
    up: Boolean,
): Long? {
    var i = from
    while (i in -6656L..6655L) {
        if (i in w.flagged) return i
        i += if (up) 1 else -1
    }
    return null
}

private class Fill(val used: BigInteger, val out: BigInteger, val left: BigInteger)

/** Fills [amount] through the bin's parts in the program order: market making, processed orders, open orders. */
private fun fillSegments(
    amount: BigInteger,
    parts: List<BigInteger>,
    price: BigInteger,
    aToB: Boolean,
): Fill {
    var rest = amount
    var used = BigInteger.ZERO
    var out = BigInteger.ZERO
    for (part in parts) {
        if (rest.signum() == 0) break
        val maxIn = amountInFor(part, price, aToB)
        if (rest >= maxIn) {
            used = used.add(maxIn)
            out = out.add(part)
            rest = rest.subtract(maxIn)
        } else {
            used = used.add(rest)
            out = out.add(amountOutFor(rest, price, aToB))
            rest = BigInteger.ZERO
        }
    }
    return Fill(used, out, rest)
}

/** `getAmountIn` with rounding up: the input that gives [amountOut]. */
private fun amountInFor(
    amountOut: BigInteger,
    price: BigInteger,
    aToB: Boolean,
): BigInteger =
    if (aToB) {
        ceilDiv(amountOut.shiftLeft(64), price)
    } else {
        ceilDiv(amountOut.multiply(price), BigInteger.ONE.shiftLeft(64))
    }

/** `getAmountOut` with rounding down. */
private fun amountOutFor(
    amountIn: BigInteger,
    price: BigInteger,
    aToB: Boolean,
): BigInteger =
    if (aToB) {
        amountIn.multiply(price).shiftRight(64)
    } else {
        amountIn.shiftLeft(64).divide(price)
    }

/** `getIncludedFeeAmount`: the input with its fee, rounded up. */
private fun includedFee(
    excluded: BigInteger,
    feeRate: BigInteger,
): BigInteger {
    val denominator = FEE_PRECISION.subtract(feeRate)
    return excluded.multiply(FEE_PRECISION).add(denominator).subtract(BigInteger.ONE).divide(denominator)
}

fun ceilDiv(
    a: BigInteger,
    b: BigInteger,
): BigInteger = a.add(b).subtract(BigInteger.ONE).divide(b)

fun World.refArrays(without: Set<Long> = emptySet()): Map<Long, ByteArray> =
    arrays.filterKeys { it !in without }.mapValues { it.value.bytes }

/** The world of each pool label in the committed vectors file (SOLANADEXA-101). */
fun vectorWorlds(): Map<String, World> {
    val bs10 = World(BS10)
    val bs4 = World(BS4)
    val bs2 = World(BS2)
    return linkedMapOf(
        "sol-usdc-bs10" to bs10,
        "sol-usdc-bs4" to bs4,
        "extension-bs2" to bs2,
        "sol-usdc-bs10-liquidity-mining" to World(BS10, liquidityMiningPair(bs10.pair)),
        "sol-usdc-bs10-fee-mode-1" to World(BS10, feeMode1Pair(bs10.pair)),
        "sol-usdc-bs4-fee-mode-1" to World(BS4, feeMode1Pair(bs4.pair)),
        "extension-bs2-fee-mode-1" to World(BS2, feeMode1Pair(bs2.pair)),
        "fee-mode-1-bs30" to World(FEE1),
    )
}

fun ladder(): List<BigInteger> = (0..16).flatMap { e -> listOf(bi(1), bi(3)).map { it.multiply(bi(10).pow(e)) } }

fun SolanaPool.quoteDir(
    aToB: Boolean,
    amount: BigInteger,
) = quote(if (aToB) tokenA else tokenB, amount)

/** Checks a product result against an expected gross output (null: not enough liquidity). */
fun expectOut(
    r: dexagg.core.market.QuoteResult,
    expected: BigInteger?,
    what: String,
) {
    if (expected == null) {
        assertEquals(dexagg.core.market.QuoteResult.NotEnoughLiquidity, r, "$what: expected not enough liquidity")
    } else {
        val filled =
            assertIs<dexagg.core.market.QuoteResult.Filled>(r, "$what: expected Filled($expected), got $r")
        assertEquals(expected, filled.amountOut, what)
    }
}

fun writeU64(
    d: ByteArray,
    offset: Int,
    v: Long,
) {
    for (i in 0 until 8) d[offset + i] = ((v ushr (8 * i)) and 0xff).toByte()
}

fun writeU32(
    d: ByteArray,
    offset: Int,
    v: Long,
) {
    for (i in 0 until 4) d[offset + i] = ((v ushr (8 * i)) and 0xff).toByte()
}

/** Sets the 16 bytes of a u128 at [offset]. */
fun writeU128(
    d: ByteArray,
    offset: Int,
    v: BigInteger,
) {
    val bytes = v.toByteArray().reversed().toByteArray()
    for (i in 0 until 16) d[offset + i] = if (i < bytes.size) bytes[i] else 0
}
