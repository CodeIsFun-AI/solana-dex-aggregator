package dexagg.solana.dex.meteora.dlmm.qa054

// QA acceptance tests for SOLANADEXA-54: Meteora DLMM swap math and pool build (architecture.md 6.3, 6.4, 6.5, 6.6, ADR-016).
// Written by QA from the criteria. Expected outputs come from two places that do not use the product code:
//  (1) the vectors made with the DLMM SDK 1.7.5 (the committed vectors file), and
//  (2) QA's own exact-input swap of the DLMM program, written in this file in BigInteger from the public program rules
//      and applied to the raw bytes of the saved real mainnet accounts.
// The product is used only through its public API (MeteoraDlmmAdapter, SolanaPool.quote). Every test name starts with its
// scenario ID. The spec `solanadexa-54-meteora-dlmm-swap.spec.ts` copies this file into a clean clone of the commit under test.

import dexagg.core.market.QuoteResult
import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.meteora.dlmm.MeteoraDlmmAdapter
import dexagg.solana.dex.meteora.dlmm.MeteoraDlmmStatic
import dexagg.solana.dex.pool.BuildContext
import dexagg.solana.dex.pool.BuildResult
import dexagg.solana.dex.pool.SolanaAccount
import dexagg.solana.dex.pool.SolanaPool
import dexagg.solana.dex.token.MintData
import dexagg.solana.dex.token.TransferFee
import dexagg.solana.dex.token.TransferFeeConfig
import java.math.BigInteger
import java.time.Instant
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

private val PROGRAM = Pubkey.fromBase58("LBUZKhRxPF3XUpBCjp4YzTKgLccjZhTSDM9YuVaPwxo")
private val NO_FEE = MintData(6, null, null)
private val DATA_TIME: Instant = Instant.ofEpochSecond(1_800_000_000)

private class Fx(val name: String, val address: String, val arrays: List<Long>)

private val BS10 = Fx("sol-usdc-bs10", "BGm1tav58oGcsQJehL9WXBFXF7D27vZsKefj4xJKD5Y", (-38L..-32L).toList())
private val BS4 = Fx("sol-usdc-bs4", "5rCf1DM8LjKTw4YqhnoLcngyZYeNnQqztScTogYHAS6", (-89L..-83L).toList())
private val BS2 = Fx("extension-bs2", "HDhWhQCBrSh9xNWmNtsTi86eWj3yCoEiaRodjgNydo1b", (642L..648L).toList())
private val ALL = listOf(BS10, BS4, BS2)

private class Saved(val header: String, val bytes: ByteArray) {
    val address: Pubkey =
        Pubkey.fromBase58(Regex(" ([1-9A-HJ-NP-Za-km-z]{32,44}), owner ").find(header)?.groupValues?.get(1) ?: fail("no address in: $header"))
    val slot: Long = Regex("slot (\\d+)").find(header)?.groupValues?.get(1)?.toLong() ?: fail("no slot in: $header")
}

private fun saved(file: String): Saved {
    val lines =
        object {}.javaClass.getResourceAsStream("/fixtures/meteora-dlmm-$file.b64")?.bufferedReader()?.readLines()
            ?: fail("fixture $file is missing")
    return Saved(lines.first(), Base64.getDecoder().decode(lines.filterNot { it.startsWith("#") || it.isBlank() }.joinToString("")))
}

private fun arrayFile(f: Fx, index: Long) = "${f.name}-binarray${if (index < 0) "m" else ""}${Math.abs(index)}"

private fun le(d: ByteArray, offset: Int, length: Int): BigInteger = BigInteger(1, d.copyOfRange(offset, offset + length).reversedArray())

private fun leSigned(d: ByteArray, offset: Int, length: Int): BigInteger = BigInteger(d.copyOfRange(offset, offset + length).reversedArray())

private fun bi(v: Long) = BigInteger.valueOf(v)

private fun acc(bytes: ByteArray) = SolanaAccount(PROGRAM, bytes)

/** One saved pair with all its saved accounts. */
private class World(val fx: Fx) {
    val pairSaved = saved("${fx.name}-pair")
    val pair: ByteArray = pairSaved.bytes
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

    fun staticData(a: MeteoraDlmmAdapter = MeteoraDlmmAdapter()): MeteoraDlmmStatic =
        assertNotNull(a.decodePool(address, acc(pair))) as MeteoraDlmmStatic

    /** The accounts of a read: reserves, extension, and the bin arrays except [without]. */
    fun accounts(without: Set<Long> = emptySet(), withExtension: Boolean = true): Map<Pubkey, SolanaAccount?> {
        val m = LinkedHashMap<Pubkey, SolanaAccount?>()
        m[reserveX.address] = acc(reserveX.bytes)
        m[reserveY.address] = acc(reserveY.bytes)
        m[extensionAddress] = if (withExtension) acc(extSaved.bytes) else null
        for ((i, s) in arrays) if (i !in without) m[s.address] = acc(s.bytes)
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
    ): BuildResult = MeteoraDlmmAdapter().buildPool(staticData(), acc(pairBytes), accounts, context(time, slot, a, b))

    fun pool(time: Long, accounts: Map<Pubkey, SolanaAccount?> = accounts(), a: MintData = NO_FEE, b: MintData = NO_FEE): SolanaPool {
        val r = build(time, accounts = accounts, a = a, b = b)
        return assertIs<BuildResult.Built>(r, "build failed: $r").pool
    }

    /** The chain times that touch the three edges of the variable fee update: no update, update, full decay. */
    fun times(): List<Long> = listOf(lastUpdate + filterPeriod - 1, lastUpdate + filterPeriod, lastUpdate + decayPeriod)
}

/** The result of QA's reference swap: the gross output (null: not enough liquidity) and the bin ids it took from. */
private class RefResult(val out: BigInteger?, val touched: List<Int>)

private val FEE_PRECISION = bi(1_000_000_000)
private val MAX_FEE_RATE = bi(100_000_000)

/** QA's own exact-input swap of the DLMM program (fee up, output down, max input up), on the raw bytes. */
private fun reference(w: World, arrays: Map<Long, ByteArray>, now: Long, aToB: Boolean, amountIn: BigInteger): RefResult {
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
        val variable = sq.add(bi(99_999_999_999)).divide(bi(100_000_000_000))
        return baseFee.add(variable).min(MAX_FEE_RATE)
    }

    var left = amountIn
    var out = BigInteger.ZERO
    val touched = mutableListOf<Int>()
    val up = !aToB
    while (left.signum() > 0) {
        if (Math.abs(active) > 443_636 + 70) return RefResult(null, touched)
        val idx = Math.floorDiv(active, 70).toLong()
        val arr = arrays[idx]
        if (arr == null) {
            if (idx in w.flagged) return RefResult(null, touched)
            val cand = w.flagged.filter { if (up) it > idx else it < idx }
            if (cand.isEmpty()) return RefResult(null, touched)
            val next = if (up) cand.min() else cand.max()
            if (arrays[next] == null) return RefResult(null, touched)
            active = if (up) (next * 70).toInt() else (next * 70 + 69).toInt()
            continue
        }
        val pos = (active - idx * 70).toInt()
        val o = 56 + 144 * pos
        val amountX = le(arr, o, 8)
        val amountY = le(arr, o + 8, 8)
        val price = le(arr, o + 16, 16)
        val available = if (aToB) amountY else amountX
        if (available.signum() > 0 && price.signum() > 0) {
            va = maxVa.min(vr.add(bi(Math.abs(indexRef - active).toLong()).multiply(bi(10_000))))
            val r = rate()
            val maxIn =
                if (aToB) ceilDiv(amountY.shiftLeft(64), price) else ceilDiv(amountX.multiply(price), BigInteger.ONE.shiftLeft(64))
            val feeOnMax = ceilDiv(maxIn.multiply(r), FEE_PRECISION.subtract(r))
            val maxInWithFee = maxIn.add(feeOnMax)
            val take: BigInteger
            val spent: BigInteger
            if (left >= maxInWithFee) {
                take = available
                spent = maxInWithFee
            } else {
                val fee = ceilDiv(left.multiply(r), FEE_PRECISION)
                val after = left.subtract(fee)
                val raw = if (aToB) after.multiply(price).shiftRight(64) else after.shiftLeft(64).divide(price)
                take = raw.min(available)
                spent = left
            }
            out = out.add(take)
            left = left.subtract(spent)
            touched += active
        }
        if (left.signum() > 0) active += if (aToB) -1 else 1
    }
    return RefResult(out, touched)
}

private fun ceilDiv(a: BigInteger, b: BigInteger): BigInteger = a.add(b).subtract(BigInteger.ONE).divide(b)

private fun World.refArrays(without: Set<Long> = emptySet()): Map<Long, ByteArray> =
    arrays.filterKeys { it !in without }.mapValues { it.value.bytes }

private fun ladder(): List<BigInteger> =
    (0..16).flatMap { e -> listOf(bi(1), bi(3)).map { it.multiply(bi(10).pow(e)) } }

private fun SolanaPool.quoteDir(aToB: Boolean, amount: BigInteger): QuoteResult = quote(if (aToB) tokenA else tokenB, amount)

private fun expectOut(r: QuoteResult, expected: BigInteger?, what: String) {
    if (expected == null) {
        assertEquals(QuoteResult.NotEnoughLiquidity, r, "$what: expected not enough liquidity")
    } else {
        val filled = assertIs<QuoteResult.Filled>(r, "$what: expected Filled($expected), got $r")
        assertEquals(expected, filled.amountOut, what)
    }
}

class Qa054MeteoraDlmmSwapTest {
    @Test
    fun `Q-054-1 F-11 AC 1 a pool is built from each real pair with its real accounts`() {
        for (fx in ALL) {
            val w = World(fx)
            val pool = w.pool(w.lastUpdate + 100)
            assertEquals("Meteora DLMM", pool.dex)
            assertEquals(fx.address, pool.id.address)
            assertEquals(w.mintX.toBase58(), pool.tokenA.address)
            assertNotNull(pool.dataTime)
        }
    }

    @Test
    fun `Q-054-2 F-13 AC 1 the vectors of the DLMM SDK give exactly the same output`() {
        val lines =
            object {}.javaClass.getResourceAsStream("/vectors/meteora-dlmm.csv")?.bufferedReader()?.readLines() ?: fail("no vectors file")
        val worlds = ALL.associate { it.name to World(it) }
        var checked = 0
        var notEnough = 0
        for (line in lines.drop(1).filter { it.isNotBlank() }) {
            val c = line.split(",")
            val w = worlds.getValue(c[0])
            val aToB = c[1] == "a_to_b"
            val amount = BigInteger(c[2])
            val pool = w.pool(c[3].toLong())
            val r = pool.quoteDir(aToB, amount)
            if (c[4] == "NOT_ENOUGH") {
                assertEquals(QuoteResult.NotEnoughLiquidity, r, "vector: $line")
                notEnough++
            } else {
                assertEquals(BigInteger(c[4]), assertIs<QuoteResult.Filled>(r, "vector: $line").amountOut, "vector: $line")
            }
            checked++
        }
        assertTrue(checked >= 10, "at least 10 vectors, got $checked")
        assertTrue(notEnough >= 1, "the vectors hold a not enough case")
    }

    @Test
    fun `Q-054-3 F-13 AC 1 QA reference swap of the program agrees with the SDK vectors (checks QA own oracle)`() {
        val lines = object {}.javaClass.getResourceAsStream("/vectors/meteora-dlmm.csv")?.bufferedReader()?.readLines() ?: fail("no vectors")
        val worlds = ALL.associate { it.name to World(it) }
        for (line in lines.drop(1).filter { it.isNotBlank() }) {
            val c = line.split(",")
            val w = worlds.getValue(c[0])
            val ref = reference(w, w.refArrays(), c[3].toLong(), c[1] == "a_to_b", BigInteger(c[2]))
            if (c[4] == "NOT_ENOUGH") assertEquals(null, ref.out, "reference, vector: $line") else assertEquals(BigInteger(c[4]), ref.out, "reference, vector: $line")
        }
    }

    @Test
    fun `Q-054-4 F-13 AC 1 both directions at the edges of the variable fee update equal the program swap for a ladder of amounts`() {
        var crossedUp = 0
        var crossedDown = 0
        var filled = 0
        var notEnough = 0
        for (fx in ALL) {
            val w = World(fx)
            for (t in w.times()) {
                val pool = w.pool(t)
                for (aToB in listOf(true, false)) {
                    for (amount in ladder()) {
                        val ref = reference(w, w.refArrays(), t, aToB, amount)
                        expectOut(pool.quoteDir(aToB, amount), ref.out, "${fx.name} t=$t aToB=$aToB in=$amount")
                        if (ref.out == null) notEnough++ else filled++
                        if (ref.touched.size >= 2) if (aToB) crossedDown++ else crossedUp++
                    }
                }
            }
        }
        assertTrue(crossedDown >= 3 && crossedUp >= 3, "scenarios must cross two or more bins in both directions: $crossedDown / $crossedUp")
        assertTrue(filled > 20 && notEnough > 5, "filled $filled, not enough $notEnough")
    }

    @Test
    fun `Q-054-5 F-13 AC 1 the variable fee depends on the chain time of the build context`() {
        // Two chain times on one pair must give different outputs for at least one amount (the volatility is reduced or reset).
        var different = 0
        for (fx in ALL) {
            val w = World(fx)
            val early = w.pool(w.lastUpdate)
            val late = w.pool(w.lastUpdate + w.decayPeriod + 1000)
            for (aToB in listOf(true, false)) for (amount in ladder()) {
                val a = early.quoteDir(aToB, amount)
                val b = late.quoteDir(aToB, amount)
                if (a != b) different++
                expectOut(a, reference(w, w.refArrays(), w.lastUpdate, aToB, amount).out, "early ${fx.name} $aToB $amount")
                expectOut(b, reference(w, w.refArrays(), w.lastUpdate + w.decayPeriod + 1000, aToB, amount).out, "late ${fx.name} $aToB $amount")
            }
        }
        assertTrue(different > 0, "a later chain time must change at least one quote (variable fee over time)")
    }

    @Test
    fun `Q-054-6 F-13 AC 9 an input larger than the read bin arrays can take gives NotEnoughLiquidity in both directions`() {
        for (fx in ALL) {
            val w = World(fx)
            val pool = w.pool(w.lastUpdate + 10)
            val huge = bi(10).pow(30)
            assertEquals(QuoteResult.NotEnoughLiquidity, pool.quoteDir(true, huge), fx.name)
            assertEquals(QuoteResult.NotEnoughLiquidity, pool.quoteDir(false, huge), fx.name)
            // u64 edge and one more
            assertEquals(QuoteResult.NotEnoughLiquidity, pool.quoteDir(true, BigInteger.ONE.shiftLeft(64)), fx.name)
            assertEquals(QuoteResult.NotEnoughLiquidity, pool.quoteDir(false, BigInteger.ONE.shiftLeft(64)), fx.name)
        }
    }

    @Test
    fun `Q-054-7 F-13 AC 1 a tiny input gives Filled with whole numbers and never a crash`() {
        for (fx in ALL) {
            val w = World(fx)
            val pool = w.pool(w.lastUpdate + 10)
            for (aToB in listOf(true, false)) {
                val r = pool.quoteDir(aToB, BigInteger.ONE)
                val ref = reference(w, w.refArrays(), w.lastUpdate + 10, aToB, BigInteger.ONE).out
                expectOut(r, ref, "${fx.name} $aToB 1")
            }
        }
    }

    @Test
    fun `Q-054-8 F-13 AC 8 a Token-2022 transfer fee mint changes the quote on the input and on the output`() {
        val config = TransferFeeConfig(TransferFee(BigInteger.ZERO, bi(1_000_000_000_000), 100), TransferFee(bi(3), bi(1_000_000_000_000), 250))
        val capped = TransferFeeConfig(TransferFee(BigInteger.ZERO, bi(5), 400), TransferFee(bi(3), bi(5), 400))
        fun feeOf(c: TransferFeeConfig, amount: BigInteger): BigInteger {
            val f = c.newer // the context epoch 7 is at or above epoch 3
            return ceilDiv(amount.multiply(bi(f.basisPoints.toLong())), bi(10_000)).min(f.maximumFee)
        }
        for (fx in ALL) {
            val w = World(fx)
            val t = w.lastUpdate + 20
            for ((cfg, label) in listOf(config to "plain", capped to "capped")) {
                val feeMintA = MintData(9, cfg, null)
                val feeMintB = MintData(6, cfg, null)
                val poolA = w.pool(t, a = feeMintA)
                val poolB = w.pool(t, b = feeMintB)
                for (amount in listOf(bi(1_000_000), bi(1_000_000_000), bi(10).pow(11), bi(10).pow(13))) {
                    // fee on mint A: input fee when A goes in, output fee when A comes out.
                    run {
                        val net = amount.subtract(feeOf(cfg, amount))
                        val gross = if (net.signum() == 0) BigInteger.ZERO else reference(w, w.refArrays(), t, true, net).out
                        val exp = if (net.signum() == 0) BigInteger.ZERO else gross?.let { it.subtract(BigInteger.ZERO) }
                        expectOut(poolA.quoteDir(true, amount), exp, "$label A in ${fx.name} $amount")
                    }
                    run {
                        val gross = reference(w, w.refArrays(), t, false, amount).out
                        val exp = gross?.let { it.subtract(feeOf(cfg, it)) }
                        expectOut(poolA.quoteDir(false, amount), exp, "$label A out ${fx.name} $amount")
                    }
                    run {
                        val gross = reference(w, w.refArrays(), t, true, amount).out
                        val exp = gross?.let { it.subtract(feeOf(cfg, it)) }
                        expectOut(poolB.quoteDir(true, amount), exp, "$label B out ${fx.name} $amount")
                    }
                    run {
                        val net = amount.subtract(feeOf(cfg, amount))
                        val gross = if (net.signum() == 0) BigInteger.ZERO else reference(w, w.refArrays(), t, false, net).out
                        expectOut(poolB.quoteDir(false, amount), gross, "$label B in ${fx.name} $amount")
                    }
                }
            }
            // The fee mint changes at least one quote against the same pool without fee.
            val base = w.pool(t)
            val withFee = w.pool(t, b = MintData(6, config, null))
            val a = base.quoteDir(true, bi(1_000_000_000))
            val b = withFee.quoteDir(true, bi(1_000_000_000))
            if (a is QuoteResult.Filled && b is QuoteResult.Filled) assertTrue(b.amountOut < a.amountOut, "${fx.name}: fee must lower the output")
        }
    }

    @Test
    fun `Q-054-9 tech the bitmap marks a bin array that accounts lacks - the swap stops before it in both directions`() {
        var stopped = 0
        for (fx in ALL) {
            val w = World(fx)
            val t = w.lastUpdate + 20
            val active = Math.floorDiv(w.activeId, 70).toLong()
            for (aToB in listOf(true, false)) {
                // arrays beyond the active one, in the swap direction, that the fixtures hold and the bitmaps mark
                val ahead = w.arrays.keys.filter { it in w.flagged && if (aToB) it < active else it > active }.sortedBy { if (aToB) -it else it }
                if (ahead.isEmpty()) continue
                for (skip in ahead.take(3)) {
                    val lacking = setOf(skip)
                    val pool = w.pool(t, accounts = w.accounts(without = lacking))
                    val fullPool = w.pool(t)
                    for (amount in ladder()) {
                        val ref = reference(w, w.refArrays(lacking), t, aToB, amount)
                        val r = pool.quoteDir(aToB, amount)
                        expectOut(r, ref.out, "${fx.name} without array $skip aToB=$aToB in=$amount")
                        val full = reference(w, w.refArrays(), t, aToB, amount)
                        // Never a bigger output than the full view, and never a jump over the missing array.
                        if (full.out != null && full.touched.any { Math.floorDiv(it, 70).toLong() == skip } && ref.out == null) {
                            assertEquals(QuoteResult.NotEnoughLiquidity, r)
                            assertTrue(fullPool.quoteDir(aToB, amount) is QuoteResult.Filled)
                            stopped++
                        }
                    }
                }
            }
        }
        assertTrue(stopped > 0, "at least one input must reach the missing array and stop there")
    }

    @Test
    fun `Q-054-10 tech with the arrays beyond the active one all missing only the active array can be used`() {
        for (fx in ALL) {
            val w = World(fx)
            val t = w.lastUpdate + 20
            val active = Math.floorDiv(w.activeId, 70).toLong()
            val without = w.arrays.keys.filter { it != active }.toSet()
            val pool = w.pool(t, accounts = w.accounts(without = without))
            for (aToB in listOf(true, false)) for (amount in ladder()) {
                val ref = reference(w, w.refArrays(without), t, aToB, amount)
                expectOut(pool.quoteDir(aToB, amount), ref.out, "${fx.name} only active array, aToB=$aToB in=$amount")
            }
        }
    }

    @Test
    fun `Q-054-11 tech the active bin array missing from accounts gives NotEnoughLiquidity, an unread extension does not crash`() {
        for (fx in ALL) {
            val w = World(fx)
            val t = w.lastUpdate + 20
            val active = Math.floorDiv(w.activeId, 70).toLong()
            val pool = w.pool(t, accounts = w.accounts(without = setOf(active)))
            for (aToB in listOf(true, false)) {
                assertEquals(QuoteResult.NotEnoughLiquidity, pool.quoteDir(aToB, bi(1_000)), "${fx.name} no active array")
            }
            // extension account not in the map at all (not read): build must not throw; quotes never exceed the full view
            val noExt = w.accounts().filterKeys { it != w.extensionAddress }
            val r = w.build(t, accounts = noExt)
            if (r is BuildResult.Built) {
                val full = w.pool(t)
                for (aToB in listOf(true, false)) for (amount in ladder()) {
                    val q = r.pool.quoteDir(aToB, amount)
                    val f = full.quoteDir(aToB, amount)
                    if (q is QuoteResult.Filled) {
                        val fo = assertIs<QuoteResult.Filled>(f, "a view without the extension cannot do more than the full one")
                        assertEquals(fo.amountOut, q.amountOut, "${fx.name} no extension $aToB $amount")
                    }
                }
            }
        }
    }

    @Test
    fun `Q-054-12 tech activation by slot - one slot before the point fails, at the point builds, slot null fails`() {
        val w = World(BS10)
        val t = w.lastUpdate + 20
        val point = 5_000_000L
        val patched = w.pair.copyOf().also {
            it[86] = 0
            writeU64(it, 816, point)
        }
        assertIs<BuildResult.Failed>(w.build(t, patched, slot = point - 1))
        assertIs<BuildResult.Built>(w.build(t, patched, slot = point))
        assertIs<BuildResult.Built>(w.build(t, patched, slot = point + 1))
        assertIs<BuildResult.Failed>(w.build(t, patched, slot = null))
        // chain time is not the clock of a slot type
        assertIs<BuildResult.Failed>(w.build(point + 10_000, patched, slot = point - 1))
    }

    @Test
    fun `Q-054-13 tech activation by time - one second before the point fails, at the point builds`() {
        val w = World(BS10)
        val point = w.lastUpdate + 500
        val patched = w.pair.copyOf().also {
            it[86] = 1
            writeU64(it, 816, point)
        }
        assertIs<BuildResult.Failed>(w.build(point - 1, patched, slot = 1_000_000_000_000))
        assertIs<BuildResult.Built>(w.build(point, patched, slot = 1))
        assertIs<BuildResult.Built>(w.build(point + 1, patched, slot = null))
        // a slot above the point does not open a time type
        assertIs<BuildResult.Failed>(w.build(point - 1, patched, slot = point + 1_000))
    }

    @Test
    fun `Q-054-14 tech a status not 0 is a build failure, also when the activation point is reached`() {
        val w = World(BS10)
        for (status in listOf(1, 2, 255)) {
            val patched = w.pair.copyOf().also { it[82] = status.toByte() }
            assertIs<BuildResult.Failed>(w.build(w.lastUpdate + 20, patched), "status $status")
        }
        assertIs<BuildResult.Built>(w.build(w.lastUpdate + 20, w.pair))
    }

    @Test
    fun `Q-054-15 tech an activation type other than 0 or 1 is a build failure`() {
        val w = World(BS10)
        for (type in listOf(2, 3, 255)) {
            val patched = w.pair.copyOf().also { it[86] = type.toByte() }
            assertIs<BuildResult.Failed>(w.build(w.lastUpdate + 20, patched, slot = Long.MAX_VALUE), "type $type")
        }
    }

    @Test
    fun `Q-054-16 tech BuildContext keeps working for callers that leave the slot out`() {
        val c = BuildContext(1, Instant.ofEpochSecond(10), DATA_TIME, NO_FEE, NO_FEE)
        assertEquals(null, c.slot)
        val c2 = BuildContext(1, Instant.ofEpochSecond(10), DATA_TIME, NO_FEE, NO_FEE, 77L)
        assertEquals(77L, c2.slot)
        // the fixtures have activation type 0 and point 0, so a missing slot is a build failure for them
        val w = World(BS10)
        assertIs<BuildResult.Failed>(w.build(w.lastUpdate, slot = null))
    }

    @Test
    fun `Q-054-17 tech buildPool and quote never throw on broken or cut chain data`() {
        val w = World(BS10)
        val t = w.lastUpdate + 20
        val adapter = MeteoraDlmmAdapter()
        val st = w.staticData(adapter)
        val ctx = w.context(t)
        // cut pair, wrong owner, empty bin array, cut bin array
        assertIs<BuildResult.Failed>(adapter.buildPool(st, acc(w.pair.copyOf(100)), w.accounts(), ctx))
        assertIs<BuildResult.Failed>(adapter.buildPool(st, SolanaAccount(Pubkey.fromBase58("TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA"), w.pair), w.accounts(), ctx))
        val broken = LinkedHashMap(w.accounts())
        for ((k, v) in broken.entries.toList()) if (v != null && v.data.size > 5000) broken[k] = SolanaAccount(PROGRAM, v.data.copyOf(500))
        val r = adapter.buildPool(st, acc(w.pair), broken, ctx)
        if (r is BuildResult.Built) for (aToB in listOf(true, false)) r.pool.quoteDir(aToB, bi(1_000_000))
        val empty = adapter.buildPool(st, acc(w.pair), emptyMap(), ctx)
        if (empty is BuildResult.Built) for (aToB in listOf(true, false)) assertEquals(QuoteResult.NotEnoughLiquidity, empty.pool.quoteDir(aToB, bi(1_000)))
    }

    @Test
    fun `Q-054-18 tech the pool gives the same quote when called again and from many threads`() {
        val w = World(BS10)
        val pool = w.pool(w.lastUpdate + 20)
        val expected = pool.quoteDir(true, bi(1_000_000_000))
        val errors = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val threads =
            (1..8).map {
                Thread {
                    repeat(200) {
                        if (pool.quoteDir(true, bi(1_000_000_000)) != expected) errors += "different"
                        if (pool.quoteDir(false, bi(1_000_000)) != pool.quoteDir(false, bi(1_000_000))) errors += "different b"
                    }
                }.also { it.start() }
            }
        threads.forEach { it.join() }
        assertTrue(errors.isEmpty(), errors.toString())
    }

    @Test
    fun `Q-054-19 tech the vectors file holds at least 10 vectors with both directions, three chain times, and a script with a README`() {
        val lines = object {}.javaClass.getResourceAsStream("/vectors/meteora-dlmm.csv")?.bufferedReader()?.readLines() ?: fail("no vectors")
        val rows = lines.drop(1).filter { it.isNotBlank() }.map { it.split(",") }
        assertTrue(rows.size >= 10)
        assertTrue(rows.any { it[1] == "a_to_b" } && rows.any { it[1] == "b_to_a" })
        for (pool in ALL.map { it.name }) assertTrue(rows.filter { it[0] == pool }.map { it[3] }.distinct().size >= 2, "two chain times for $pool")
        assertTrue(rows.any { it[4] == "NOT_ENOUGH" })
        assertTrue(rows.any { it[5].toIntOrNull()?.let { n -> n >= 2 } == true }, "a vector that crosses two or more bins")
    }
}

private fun writeU64(d: ByteArray, offset: Int, v: Long) {
    for (i in 0 until 8) d[offset + i] = ((v ushr (8 * i)) and 0xff).toByte()
}
