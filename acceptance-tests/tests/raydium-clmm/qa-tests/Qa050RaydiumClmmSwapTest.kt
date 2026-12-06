package dexagg.solana.dex.raydium.clmm.qa050

// QA acceptance tests for SOLANADEXA-50: Raydium CLMM swap math and pool build (architecture.md 6.3 to 6.6, ADR-016, ADR-017).
// Written by QA from the criteria. The expected outputs come from QA's own exact-input swap (below), written from the public
// algorithm of the concentrated liquidity swap (sqrt price steps, fee on the input, round up for the input and the fee, round
// down for the output). It reads the saved real mainnet accounts only. It uses the product only for the tick to sqrt price
// table. Every test name starts with its scenario ID. The spec `solanadexa-50-raydium-clmm.spec.ts` copies this file into a
// clean clone of the commit under test.

import dexagg.core.market.QuoteResult
import dexagg.solana.dex.keys.ProgramIds
import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.pool.BuildContext
import dexagg.solana.dex.pool.BuildResult
import dexagg.solana.dex.pool.DexAdapter
import dexagg.solana.dex.pool.SolanaAccount
import dexagg.solana.dex.pool.SolanaPool
import dexagg.solana.dex.raydium.clmm.ClmmAmmConfig
import dexagg.solana.dex.raydium.clmm.ClmmDecoder
import dexagg.solana.dex.raydium.clmm.ClmmPoolState
import dexagg.solana.dex.raydium.clmm.ClmmSqrtMath
import dexagg.solana.dex.raydium.clmm.ClmmTick
import dexagg.solana.dex.raydium.clmm.ClmmTickArrays
import dexagg.solana.dex.raydium.clmm.RaydiumClmmAdapter
import dexagg.solana.dex.raydium.clmm.RaydiumClmmStatic
import dexagg.solana.dex.token.MintData
import dexagg.solana.dex.token.TransferFee
import dexagg.solana.dex.token.TransferFeeConfig
import java.io.File
import java.math.BigInteger
import java.time.Instant
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail
import dexagg.solana.dex.keys.Network

private val Q64: BigInteger = BigInteger.ONE.shiftLeft(64)
private val MILLION: BigInteger = BigInteger.valueOf(1_000_000)
private val NOW: Instant = Instant.parse("2026-01-01T00:00:00Z")

private class Fx(val name: String, val address: String, val starts: List<Long>, val spacing: Int)

private val TS1 = Fx("sol-usdc-ts1", "8sLbNZoA1cfnvMJLPfp98ZLAnFSYCFApfJKMbiXNLwxj", listOf(-23940, -23760, -23700, -23640, -24000, -24060, -24120), 1)
private val TS10 = Fx("sol-usdc-ts10", "2QdhepnKRTLjjSqPL1PtKNwqrUkoLee5Gqs8bvZhRdMv", listOf(-24000, -23400, -22800, -22200, -24600, -25200, -25800), 10)
private val FIXTURES = listOf(TS1, TS10)

private fun fixtureBytes(file: String): ByteArray {
    val text =
        object {}.javaClass.getResourceAsStream("/fixtures/$file.b64")?.bufferedReader()?.readLines()
            ?: fail("fixture $file is missing")
    return Base64.getDecoder().decode(text.filterNot { it.startsWith("#") || it.isBlank() }.joinToString(""))
}

private val ADAPTER = RaydiumClmmAdapter(Network.MAINNET)
private val PROGRAM = ADAPTER.programId

private fun acc(file: String) = SolanaAccount(PROGRAM, fixtureBytes("raydium-clmm-$file"))

private fun arrayFile(f: Fx, start: Long) = "${f.name}-tickarray${if (start < 0) "m" else "p"}${Math.abs(start)}"

private class Read(val static: RaydiumClmmStatic, val poolAccount: SolanaAccount, val accounts: MutableMap<Pubkey, SolanaAccount?>)

private fun read(f: Fx, poolAccount: SolanaAccount = acc("${f.name}-pool"), skip: Set<Long> = emptySet()): Read {
    val static = ADAPTER.decodePool(Pubkey.fromBase58(f.address), poolAccount) as RaydiumClmmStatic
    val accounts = mutableMapOf<Pubkey, SolanaAccount?>()
    accounts[static.vaultA] = SolanaAccount(ProgramIds.SPL_TOKEN, fixtureBytes("raydium-clmm-${f.name}-vault0"))
    accounts[static.vaultB] = SolanaAccount(ProgramIds.SPL_TOKEN, fixtureBytes("raydium-clmm-${f.name}-vault1"))
    accounts[static.ammConfig] = acc("${f.name}-config")
    accounts[ClmmTickArrays.bitmapExtensionAddress(static.address, PROGRAM)] = acc("${f.name}-bitmap-extension")
    for (s in f.starts) if (s !in skip) accounts[ClmmTickArrays.tickArrayAddress(static.address, s, PROGRAM)] = acc(arrayFile(f, s))
    return Read(static, poolAccount, accounts)
}

private val PLAIN = MintData(6, null, null)

private fun ctx(a: MintData = PLAIN, b: MintData = PLAIN, time: Instant = NOW) = BuildContext(5, time, time, a, b)

private fun build(r: Read, c: BuildContext = ctx()) = ADAPTER.buildPool(r.static, r.poolAccount, r.accounts, c)

private fun pool(r: Read, c: BuildContext = ctx()): SolanaPool = assertIs<BuildResult.Built>(build(r, c)).pool

private fun quote(p: SolanaPool, aToB: Boolean, amount: BigInteger) = p.quote(if (aToB) p.tokenA else p.tokenB, amount)

private fun bi(v: Long) = BigInteger.valueOf(v)

// ---- QA's own exact-input swap ----

private fun ceilDiv(a: BigInteger, b: BigInteger): BigInteger = a.add(b).subtract(BigInteger.ONE).divide(b)

private fun delta0(a: BigInteger, b: BigInteger, l: BigInteger, up: Boolean): BigInteger {
    val lo = a.min(b)
    val hi = a.max(b)
    val n = l.shiftLeft(64).multiply(hi.subtract(lo))
    return if (up) ceilDiv(ceilDiv(n, hi), lo) else n.divide(hi).divide(lo)
}

private fun delta1(a: BigInteger, b: BigInteger, l: BigInteger, up: Boolean): BigInteger {
    val n = l.multiply(a.subtract(b).abs())
    return if (up) ceilDiv(n, Q64) else n.shiftRight(64)
}

private class Oracle(val out: BigInteger?, val finalSqrt: BigInteger, val crossed: Int)

/** [ticks] are the initialized ticks that are known (read), any order. [feeRate] is parts per million. */
private fun oracle(p: ClmmPoolState, feeRate: Long, ticks: List<ClmmTick>, aToB: Boolean, amountIn: BigInteger): Oracle {
    val sorted = ticks.sortedBy { it.tick }
    var sqrt = p.sqrtPriceX64
    var l = p.liquidity
    var tickCurrent = p.tickCurrent
    var remaining = amountIn
    var out = BigInteger.ZERO
    var crossed = 0
    val fee = bi(feeRate)
    while (remaining.signum() > 0) {
        val next = if (aToB) sorted.lastOrNull { it.tick <= tickCurrent } else sorted.firstOrNull { it.tick > tickCurrent }
        if (next == null) return Oracle(null, sqrt, crossed)
        val target = ClmmSqrtMath.sqrtPriceAtTick(next.tick)
        if (l.signum() > 0) {
            val lessFee = remaining.multiply(MILLION.subtract(fee)).divide(MILLION)
            val toTarget = if (aToB) delta0(target, sqrt, l, true) else delta1(sqrt, target, l, true)
            val newSqrt: BigInteger
            val used: BigInteger
            val feeAmount: BigInteger
            if (lessFee >= toTarget) {
                newSqrt = target
                used = toTarget
                feeAmount = ceilDiv(used.multiply(fee), MILLION.subtract(fee))
            } else {
                newSqrt =
                    if (aToB) {
                        val num = l.shiftLeft(64)
                        ceilDiv(num.multiply(sqrt), num.add(lessFee.multiply(sqrt)))
                    } else {
                        sqrt.add(lessFee.shiftLeft(64).divide(l))
                    }
                used = if (aToB) delta0(newSqrt, sqrt, l, true) else delta1(sqrt, newSqrt, l, true)
                feeAmount = remaining.subtract(used)
            }
            out = out.add(if (aToB) delta1(newSqrt, sqrt, l, false) else delta0(sqrt, newSqrt, l, false))
            remaining = remaining.subtract(used).subtract(feeAmount)
            sqrt = newSqrt
            if (sqrt != target) return Oracle(out, sqrt, crossed)
        } else {
            sqrt = target
        }
        // cross the tick
        if (aToB) {
            l = l.subtract(next.liquidityNet)
            tickCurrent = next.tick - 1
        } else {
            l = l.add(next.liquidityNet)
            tickCurrent = next.tick
        }
        crossed++
    }
    return Oracle(out, sqrt, crossed)
}

private class Ctx(val f: Fx, val state: ClmmPoolState, val config: ClmmAmmConfig, val ticks: List<ClmmTick>)

private fun ctxOf(f: Fx, starts: List<Long> = f.starts): Ctx {
    val state = assertNotNull(ClmmDecoder.pool(acc("${f.name}-pool"), PROGRAM))
    val config = assertNotNull(ClmmDecoder.config(acc("${f.name}-config"), PROGRAM))
    val ticks = starts.flatMap { assertNotNull(ClmmDecoder.tickArray(acc(arrayFile(f, it)), PROGRAM)).ticks.filter { t -> t.initialized } }
    return Ctx(f, state, config, ticks)
}

private fun amounts(): List<BigInteger> {
    val list = mutableListOf<BigInteger>()
    var p = BigInteger.ONE
    repeat(15) {
        for (m in listOf(1L, 2L, 3L, 7L, 12L, 15L, 18L)) list += p.multiply(bi(m))
        p = p.multiply(BigInteger.TEN)
    }
    return list.sorted()
}

private fun expected(r: QuoteResult): BigInteger? = (r as? QuoteResult.Filled)?.amountOut

private fun expectedResult(o: Oracle): QuoteResult = o.out?.let { QuoteResult.Filled(it) } ?: QuoteResult.NotEnoughLiquidity

class Qa050RaydiumClmmSwapTest {
    @Test
    fun `Q-050-1 F-11 AC 1 a pool is built from real accounts and quotes in both directions`() {
        for (f in FIXTURES) {
            val r = read(f)
            val p = pool(r)
            assertEquals("Raydium CLMM", p.dex)
            assertEquals(r.static.mintA.toBase58(), p.tokenA.address)
            assertEquals(NOW, p.dataTime)
            val a = quote(p, true, bi(1_000_000_000))
            val b = quote(p, false, bi(1_000_000))
            assertTrue(a is QuoteResult.Filled && a.amountOut.signum() > 0, "SOL in gives USDC out: $a")
            assertTrue(b is QuoteResult.Filled && b.amountOut.signum() > 0, "USDC in gives SOL out: $b")
        }
    }

    @Test
    fun `Q-050-2 F-13 AC 1 the quote equals the exact input swap for many amounts, both directions, tick crossings included`() {
        var crossedTwoPlus = mutableSetOf<String>()
        var notEnough = 0
        for (f in FIXTURES) {
            val c = ctxOf(f)
            val p = pool(read(f))
            for (aToB in listOf(true, false)) {
                for (amount in amounts()) {
                    val o = oracle(c.state, c.config.tradeFeeRate, c.ticks, aToB, amount)
                    assertEquals(expectedResult(o), quote(p, aToB, amount), "${f.name} aToB=$aToB amount=$amount")
                    if (o.out == null) notEnough++ else if (o.crossed >= 2) crossedTwoPlus += "${f.name}/$aToB"
                }
            }
        }
        assertTrue(notEnough > 0, "the amounts include the not-enough case")
        assertTrue(crossedTwoPlus.size >= 4, "both directions of both pools cross at least two ticks: $crossedTwoPlus")
    }

    @Test
    fun `Q-050-3 F-13 AC 1 every committed vector gives exactly the expected output`() {
        val lines = File("test-vectors/raydium-clmm/vectors.csv").readLines().drop(1).filter { it.isNotBlank() }
        assertTrue(lines.size >= 10, "at least 10 vectors")
        val pools = FIXTURES.associate { it.name to pool(read(it)) }
        var crossing2 = 0
        for (line in lines) {
            val v = line.split(",")
            val p = pools.getValue(v[0])
            val result = quote(p, v[1] == "a_to_b", BigInteger(v[2]))
            if (v[3] == "NOT_ENOUGH") {
                assertEquals(QuoteResult.NotEnoughLiquidity, result, line)
            } else {
                assertEquals(QuoteResult.Filled(BigInteger(v[3])), result, line)
                if (v[4].toInt() >= 2) crossing2++
            }
        }
        assertTrue(crossing2 > 0, "a vector crosses at least two ticks")
    }

    @Test
    fun `Q-050-4 F-13 AC 1 the output never falls when the input grows, and a tiny input gives zero not a crash`() {
        for (f in FIXTURES) {
            val p = pool(read(f))
            for (aToB in listOf(true, false)) {
                var last = BigInteger.ZERO
                var refused = false
                for (amount in amounts()) {
                    val r = quote(p, aToB, amount)
                    if (r is QuoteResult.NotEnoughLiquidity) {
                        refused = true
                    } else {
                        assertTrue(!refused, "a bigger input is never filled after a smaller one was refused")
                        val out = expected(r)!!
                        assertTrue(out >= last, "${f.name} $aToB $amount")
                        last = out
                    }
                }
                assertEquals(QuoteResult.Filled(BigInteger.ZERO), quote(p, aToB, BigInteger.ONE))
            }
        }
    }

    @Test
    fun `Q-050-5 F-13 AC 8 transfer fee mints change the quote by the rule of 6-3 in both directions`() {
        val cfg = { bp: Int -> TransferFeeConfig(TransferFee(BigInteger.ZERO, BigInteger.TEN.pow(15), bp), TransferFee(BigInteger.ZERO, BigInteger.TEN.pow(15), bp)) }
        val feeA = cfg(250)
        val feeB = cfg(100)
        val mintA = MintData(9, feeA, null)
        val mintB = MintData(6, feeB, null)
        for (f in FIXTURES) {
            val c = ctxOf(f)
            val p = pool(read(f), ctx(mintA, mintB))
            for (aToB in listOf(true, false)) {
                val inCfg = if (aToB) feeA else feeB
                val outCfg = if (aToB) feeB else feeA
                for (amount in listOf(bi(1), bi(100), bi(10_000), bi(1_000_000), bi(250_000_000), bi(3_000_000_000), bi(40_000_000_000))) {
                    val net = amount.subtract(inCfg.fee(amount, 5))
                    val expected: QuoteResult =
                        if (net.signum() == 0) {
                            QuoteResult.Filled(BigInteger.ZERO)
                        } else {
                            val o = oracle(c.state, c.config.tradeFeeRate, c.ticks, aToB, net)
                            o.out?.let { QuoteResult.Filled(it.subtract(outCfg.fee(it, 5))) } ?: QuoteResult.NotEnoughLiquidity
                        }
                    assertEquals(expected, quote(p, aToB, amount), "${f.name} aToB=$aToB amount=$amount")
                }
            }
        }
    }

    @Test
    fun `Q-050-6 F-13 AC 9 an input larger than the read tick arrays can take gives NotEnoughLiquidity, with an exact limit`() {
        for (f in FIXTURES) {
            val c = ctxOf(f)
            val p = pool(read(f))
            for (aToB in listOf(true, false)) {
                assertEquals(QuoteResult.NotEnoughLiquidity, quote(p, aToB, BigInteger.TEN.pow(18)))
                assertEquals(QuoteResult.NotEnoughLiquidity, quote(p, aToB, BigInteger.TEN.pow(30)))
                // find the largest filled input by halving search with the oracle, then check the product on both sides of it
                var lo = BigInteger.ONE
                var hi = BigInteger.TEN.pow(18)
                assertTrue(oracle(c.state, c.config.tradeFeeRate, c.ticks, aToB, lo).out != null)
                while (hi.subtract(lo) > BigInteger.ONE) {
                    val mid = lo.add(hi).shiftRight(1)
                    if (oracle(c.state, c.config.tradeFeeRate, c.ticks, aToB, mid).out != null) lo = mid else hi = mid
                }
                assertTrue(quote(p, aToB, lo) is QuoteResult.Filled, "${f.name} $aToB largest $lo")
                assertEquals(QuoteResult.NotEnoughLiquidity, quote(p, aToB, hi), "${f.name} $aToB one more $hi")
            }
        }
    }

    @Test
    fun `Q-050-7 F-13 AC 9 a pool with no tick array read gives NotEnoughLiquidity`() {
        val f = TS10
        val r = read(f, skip = f.starts.toSet())
        val p = pool(r)
        assertEquals(QuoteResult.NotEnoughLiquidity, quote(p, true, bi(1_000_000)))
        assertEquals(QuoteResult.NotEnoughLiquidity, quote(p, false, bi(1_000)))
    }

    private fun gapCase(f: Fx, missing: Long, aToB: Boolean, nullInsteadOfAbsent: Boolean) {
        val c = ctxOf(f)
        val full = pool(read(f))
        val r = read(f, skip = setOf(missing))
        if (nullInsteadOfAbsent) r.accounts[ClmmTickArrays.tickArrayAddress(r.static.address, missing, PROGRAM)] = null
        val gap = pool(r)
        val perArray = 60L * f.spacing
        val currentStart = Math.floorDiv(c.state.tickCurrent.toLong(), perArray) * perArray
        // the missing array is the one next to the current one in this direction, so every tick beyond the current array is unknown
        val limit =
            if (aToB) {
                ClmmSqrtMath.sqrtPriceAtTick((currentStart - f.spacing).toInt())
            } else {
                ClmmSqrtMath.sqrtPriceAtTick((currentStart + perArray).toInt())
            }
        val lastKnown =
            c.ticks.filter { it.tick >= currentStart && it.tick < currentStart + perArray }
                .let { inCurrent -> if (aToB) inCurrent.filter { it.tick <= c.state.tickCurrent }.minOfOrNull { it.tick } else inCurrent.filter { it.tick > c.state.tickCurrent }.maxOfOrNull { it.tick } }
        var checkedNotEnough = 0
        var checkedEqual = 0
        for (amount in amounts()) {
            val o = oracle(c.state, c.config.tradeFeeRate, c.ticks, aToB, amount)
            val got = quote(gap, aToB, amount)
            val beyond = if (aToB) o.finalSqrt < limit else o.finalSqrt > limit
            if (o.out == null || beyond) {
                assertEquals(QuoteResult.NotEnoughLiquidity, got, "${f.name} aToB=$aToB amount=$amount must stop before the unread array")
                checkedNotEnough++
            } else {
                // the swap ends before the first unread tick could be reached: same answer as with every array
                val safeEnd = lastKnown?.let { ClmmSqrtMath.sqrtPriceAtTick(it) }
                val inside = safeEnd != null && (if (aToB) o.finalSqrt > safeEnd else o.finalSqrt < safeEnd)
                if (inside) {
                    assertEquals(quote(full, aToB, amount), got, "${f.name} aToB=$aToB amount=$amount")
                    checkedEqual++
                }
            }
        }
        assertTrue(checkedNotEnough > 0, "some amounts need the unread array")
        // with no known tick in this direction, the criteria do not say what a swap inside the unread array range gives
        if (lastKnown != null) assertTrue(checkedEqual > 0, "some amounts end before it")
    }

    @Test
    fun `Q-050-8 tech the swap stops before an initialized array that is not in accounts, going down`() {
        // ts10: the array at -24000 holds the price; -24600 is the next one down and is initialized in the pool bitmap
        gapCase(TS10, -24600, aToB = true, nullInsteadOfAbsent = false)
        gapCase(TS10, -24600, aToB = true, nullInsteadOfAbsent = true)
        gapCase(TS1, -24000, aToB = true, nullInsteadOfAbsent = false)
    }

    @Test
    fun `Q-050-9 tech the swap stops before an initialized array that is not in accounts, going up`() {
        gapCase(TS10, -23400, aToB = false, nullInsteadOfAbsent = false)
        gapCase(TS10, -23400, aToB = false, nullInsteadOfAbsent = true)
        gapCase(TS1, -23760, aToB = false, nullInsteadOfAbsent = false)
    }

    private fun movedPool(f: Fx, tick: Int): SolanaAccount {
        val data = fixtureBytes("raydium-clmm-${f.name}-pool").copyOf()
        for (i in 0 until 4) data[269 + i] = ((tick shr (8 * i)) and 0xff).toByte()
        for (i in 904 until 1032) data[i] = 0
        return SolanaAccount(PROGRAM, data)
    }

    private fun lastWith(f: Fx, extension: ByteArray): Map<Pubkey, SolanaAccount?> {
        val address = ClmmTickArrays.bitmapExtensionAddress(Pubkey.fromBase58(f.address), PROGRAM)
        return mapOf(address to SolanaAccount(PROGRAM, extension))
    }

    @Test
    fun `Q-050-10 tech lastAccounts holds an extension, liveAccounts names the arrays beyond the pool bitmap`() {
        val f = TS1
        val static = ADAPTER.decodePool(Pubkey.fromBase58(f.address), acc("${f.name}-pool")) as RaydiumClmmStatic
        val poolKey = Pubkey.fromBase58(f.address)
        fun array(start: Long) = ClmmTickArrays.tickArrayAddress(poolKey, start, PROGRAM)
        val base = fixtureBytes("raydium-clmm-${f.name}-bitmap-extension").copyOf()
        for (i in 40 until base.size) base[i] = 0

        // price far above the pool bitmap (tick 40,000, spacing 1): positive group 0 bit 5 is start 31,020, bit 20 is 31,920
        val up = base.copyOf()
        up[40] = 0x20
        up[42] = 0x10
        val movedUp = movedPool(f, 40_000)
        val withExt = ADAPTER.liveAccounts(static, movedUp, lastWith(f, up))
        val without = ADAPTER.liveAccounts(static, movedUp, emptyMap())
        assertTrue(array(31_020) in withExt && array(31_920) in withExt, "arrays from the extension are named: $withExt")
        assertTrue(array(39_960) in withExt, "the array of the current price is named")
        assertTrue(array(31_020) !in without && array(31_920) !in without, "no extension, no far arrays")
        assertEquals(withExt.size, withExt.toSet().size)

        // price far below (tick -40,000): negative group 0, start -31,020 is bit 512 - 5 = 507 (byte 63, bit 3)
        val down = base.copyOf()
        down[40 + 64 * 14 + 63] = 0x08
        val movedDown = movedPool(f, -40_000)
        val liveDown = ADAPTER.liveAccounts(static, movedDown, lastWith(f, down))
        assertTrue(array(-31_020) in liveDown, "negative side: $liveDown")
        assertTrue(array(-31_020) !in ADAPTER.liveAccounts(static, movedDown, emptyMap()))

        // an extension of another pool in lastAccounts is not used
        val other = base.copyOf()
        other[8] = (other[8] + 1).toByte()
        assertTrue(array(31_020) !in ADAPTER.liveAccounts(static, movedUp, lastWith(f, other.also { it[40] = 0x20 })))
    }

    @Test
    fun `Q-050-11 tech liveAccounts is a three argument interface method and other adapters ignore lastAccounts`() {
        val asInterface: DexAdapter = ADAPTER
        val r = read(TS10)
        val noLast = asInterface.liveAccounts(r.static, r.poolAccount, emptyMap())
        val withLast = asInterface.liveAccounts(r.static, r.poolAccount, r.accounts)
        assertEquals(noLast, withLast, "an extension without bits beyond the pool bitmap changes nothing")
        assertTrue(DexAdapter::class.java.methods.filter { it.name == "liveAccounts" }.all { it.parameterCount == 3 }, "no old overload")
        assertTrue(RaydiumClmmAdapter::class.java.methods.filter { it.name == "liveAccounts" }.all { it.parameterCount == 3 }, "no CLMM overload")
    }

    private fun changed(f: Fx, edit: (ByteArray) -> Unit): Read {
        val data = fixtureBytes("raydium-clmm-${f.name}-pool").copyOf()
        edit(data)
        return read(f, SolanaAccount(PROGRAM, data))
    }

    @Test
    fun `Q-050-12 tech a pool with swaps off, not open yet, a fixed-token fee, or no AmmConfig is a build failure`() {
        val f = TS10
        assertIs<BuildResult.Built>(build(read(f)))
        // pool status bit 4 (value 16) switches swaps off
        assertIs<BuildResult.Failed>(build(changed(f) { it[389] = (it[389].toInt() or 16).toByte() }))
        // other status bits do not stop a swap
        assertIs<BuildResult.Built>(build(changed(f) { it[389] = (it[389].toInt() or 1).toByte() }))
        fun openAt(seconds: Long) = changed(f) { d -> for (i in 0 until 8) d[1080 + i] = ((seconds shr (8 * i)) and 0xff).toByte() }
        assertIs<BuildResult.Failed>(build(openAt(NOW.epochSecond + 1)))
        assertIs<BuildResult.Failed>(build(openAt(NOW.epochSecond + 86_400)))
        assertIs<BuildResult.Built>(build(openAt(NOW.epochSecond - 1)))
        assertIs<BuildResult.Built>(build(openAt(0)))
        // ADR-017: fee_on not 0
        assertIs<BuildResult.Failed>(build(changed(f) { it[390] = 1 }))
        assertIs<BuildResult.Failed>(build(changed(f) { it[390] = 2 }))
        val noConfig = read(f)
        noConfig.accounts[noConfig.static.ammConfig] = null
        assertIs<BuildResult.Failed>(build(noConfig))
        val failed = build(changed(f) { it[389] = (it[389].toInt() or 16).toByte() }) as BuildResult.Failed
        assertTrue(failed.reason.isNotBlank() && !failed.reason.contains("Exception") && !failed.reason.contains("\tat "), failed.reason)
    }

    @Test
    fun `Q-050-13 tech a tick with limit orders ends the swap before it (ADR-017)`() {
        val f = TS10
        val c = ctxOf(f)
        val perArray = 60L * f.spacing
        val currentStart = Math.floorDiv(c.state.tickCurrent.toLong(), perArray) * perArray
        for (aToB in listOf(true, false)) {
            val target =
                (if (aToB) c.ticks.filter { it.tick <= c.state.tickCurrent && it.tick >= currentStart }.maxByOrNull { it.tick }
                else c.ticks.filter { it.tick > c.state.tickCurrent && it.tick < currentStart + perArray }.minByOrNull { it.tick })
                    ?: continue
            val index = (target.tick - currentStart).toInt() / f.spacing
            val data = fixtureBytes("raydium-clmm-${f.name}-tickarray${if (currentStart < 0) "m" else "p"}${Math.abs(currentStart)}").copyOf()
            data[44 + index * 168 + 124] = 1 // orders_amount of that tick
            val r = read(f)
            r.accounts[ClmmTickArrays.tickArrayAddress(r.static.address, currentStart, PROGRAM)] = SolanaAccount(PROGRAM, data)
            val p = pool(r)
            val full = pool(read(f))
            val edge = ClmmSqrtMath.sqrtPriceAtTick(target.tick)
            var before = 0
            var after = 0
            for (amount in amounts()) {
                val o = oracle(c.state, c.config.tradeFeeRate, c.ticks, aToB, amount)
                val reachedTick = o.out == null || (if (aToB) o.finalSqrt <= edge else o.finalSqrt >= edge)
                val stays = o.out != null && (if (aToB) o.finalSqrt > edge else o.finalSqrt < edge)
                if (reachedTick && o.crossed > 0 || (o.out == null)) {
                    assertEquals(QuoteResult.NotEnoughLiquidity, quote(p, aToB, amount), "aToB=$aToB amount=$amount")
                    after++
                } else if (stays) {
                    assertEquals(quote(full, aToB, amount), quote(p, aToB, amount), "aToB=$aToB amount=$amount")
                    before++
                }
            }
            assertTrue(before > 0 && after > 0, "aToB=$aToB before=$before after=$after")
        }
    }

    @Test
    fun `Q-050-14 tech the vector script and README are committed with enough vectors of every kind`() {
        val dir = File("test-vectors/raydium-clmm")
        assertTrue(File(dir, "README.md").readText().length > 200, "README")
        assertTrue(File(dir, "make_vectors.py").readText().isNotBlank(), "script")
        val rows = File(dir, "vectors.csv").readLines().drop(1).filter { it.isNotBlank() }.map { it.split(",") }
        assertTrue(rows.size >= 10)
        assertTrue(rows.any { it[1] == "a_to_b" } && rows.any { it[1] == "b_to_a" })
        assertTrue(rows.any { it[3] == "NOT_ENOUGH" })
        assertTrue(rows.any { it[3] != "NOT_ENOUGH" && it[4].toInt() >= 2 })
        assertTrue(rows.any { it[2].toBigInteger() < bi(100) } && rows.any { it[2].toBigInteger() > bi(1_000_000_000) })
        assertEquals(rows.size, rows.map { it.take(3) }.toSet().size, "no vector twice")
    }
}
