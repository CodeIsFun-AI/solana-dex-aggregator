package dexagg.solana.dex.orca.whirlpools.qa052

// QA acceptance tests for SOLANADEXA-52: Orca Whirlpools swap math and pool build (architecture.md 6.3 to 6.6).
// Written by QA from the criteria. The expected outputs come from QA's own exact-input swap (below), written from the
// public algorithm of the Whirlpools swap (sqrt price steps, fee on the input, round up for the input and the fee, round
// down for the output, the swap ends at the edge of the last read tick array), from QA's own reading of the raw bytes of the
// saved mainnet accounts, and from the vectors that the Orca SDK made. The adaptive fee is proven only by the SDK vectors.
// The product is used through its public API and for the tick to sqrt price table. Every test name starts with its scenario
// ID. The spec `solanadexa-52-orca-whirlpools.spec.ts` copies this file into a clean clone of the commit under test.

import dexagg.core.market.QuoteResult
import dexagg.solana.dex.keys.ProgramIds
import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.orca.whirlpools.OrcaWhirlpoolsAdapter
import dexagg.solana.dex.orca.whirlpools.OrcaWhirlpoolsStatic
import dexagg.solana.dex.orca.whirlpools.WhirlpoolTickMath
import dexagg.solana.dex.pool.BuildContext
import dexagg.solana.dex.pool.BuildResult
import dexagg.solana.dex.pool.SolanaAccount
import dexagg.solana.dex.pool.SolanaPool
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
import kotlin.test.assertTrue
import kotlin.test.fail
import dexagg.solana.dex.keys.Network

private val PROGRAM = Pubkey.fromBase58("whirLbMiicVdio4qvUfM5KAg6Ct8VwpYzGff3uctyCc")
private val MILLION: BigInteger = BigInteger.valueOf(1_000_000)
private val Q64: BigInteger = BigInteger.ONE.shiftLeft(64)
private val NOW: Instant = Instant.parse("2026-01-01T00:00:00Z")
private val PLAIN = MintData(6, null, null)

private class Fx(val name: String, val address: String, val arrays: List<Long>, val spacing: Int)

private val NORMAL =
    Fx("sol-usdc-ts4", "Czfq3xZZDmsdGdUyrNLtRhGc47cXcZtLG4crryfu44zE", listOf(-22528L, -22880L, -23232L, -23584L, -23936L, -24288L, -24640L, -24992L, -25344L), 4)
private val ADAPTIVE = Fx("adaptive-ts1", "6oFJ2FnsQ89gH2eXgBFEjnKh6YjgwDyvZyxEsRAHWByB", listOf(-13288L, -13376L, -13464L), 1)

private class Saved(val header: String, val bytes: ByteArray) {
    val address: Pubkey =
        Pubkey.fromBase58(Regex(" account ([1-9A-HJ-NP-Za-km-z]{32,44}), owner ").find(header)?.groupValues?.get(1) ?: fail("no address in: $header"))
}

private fun saved(file: String): Saved {
    val lines =
        object {}.javaClass.getResourceAsStream("/fixtures/orca-whirlpools-$file.b64")?.bufferedReader()?.readLines()
            ?: fail("fixture $file is missing")
    return Saved(lines.first(), Base64.getDecoder().decode(lines.filterNot { it.startsWith("#") || it.isBlank() }.joinToString("")))
}

private fun arrayFile(f: Fx, start: Long) = "${f.name}-tickarray${if (start < 0) "m" else "p"}${Math.abs(start)}"

private fun le(d: ByteArray, offset: Int, length: Int, signed: Boolean = false): BigInteger {
    val b = d.copyOfRange(offset, offset + length).reversedArray()
    return if (signed) BigInteger(b) else BigInteger(1, b)
}

private fun bi(v: Long) = BigInteger.valueOf(v)

private val ADAPTER = OrcaWhirlpoolsAdapter(Network.MAINNET)

/** What the adapter reads: the pool account and a mutable map of live accounts. */
private class Read(val static: OrcaWhirlpoolsStatic, val poolAccount: SolanaAccount, val accounts: MutableMap<Pubkey, SolanaAccount?>, val f: Fx)

private fun read(f: Fx, poolBytes: ByteArray = saved("${f.name}-pool").bytes, skip: Set<Long> = emptySet(), withOracle: Boolean = f === ADAPTIVE): Read {
    val poolAccount = SolanaAccount(PROGRAM, poolBytes)
    val static = ADAPTER.decodePool(Pubkey.fromBase58(f.address), poolAccount) as OrcaWhirlpoolsStatic
    val accounts = mutableMapOf<Pubkey, SolanaAccount?>()
    accounts[static.vaultA] = SolanaAccount(ProgramIds.SPL_TOKEN, saved("${f.name}-vaulta").bytes)
    accounts[static.vaultB] = SolanaAccount(ProgramIds.SPL_TOKEN, saved("${f.name}-vaultb").bytes)
    for (s in f.arrays) if (s !in skip) {
        val a = saved(arrayFile(f, s))
        accounts[a.address] = SolanaAccount(PROGRAM, a.bytes)
    }
    if (withOracle) {
        val o = saved("${f.name}-oracle")
        accounts[o.address] = SolanaAccount(PROGRAM, o.bytes)
    }
    return Read(static, poolAccount, accounts, f)
}

private fun ctx(a: MintData = PLAIN, b: MintData = PLAIN, time: Instant = NOW) = BuildContext(5, time, time, a, b)

private fun build(r: Read, c: BuildContext = ctx()) = ADAPTER.buildPool(r.static, r.poolAccount, r.accounts, c)

private fun pool(r: Read, c: BuildContext = ctx()): SolanaPool = assertIs<BuildResult.Built>(build(r, c)).pool

private fun quote(p: SolanaPool, aToB: Boolean, amount: BigInteger) = p.quote(if (aToB) p.tokenA else p.tokenB, amount)

// ---- QA's own reading of the accounts and QA's own exact-input swap ----

private class Tick(val index: Int, val initialized: Boolean, val net: BigInteger)

private class QArray(val start: Long, val ticks: List<Tick>)

private fun parseArray(f: Fx, start: Long): QArray {
    val d = saved(arrayFile(f, start)).bytes
    assertEquals(9988, d.size, "the oracle reads the fixed format only: ${f.name} $start")
    assertEquals(start, le(d, 8, 4, true).toLong())
    return QArray(
        start,
        (0 until 88).map { i ->
            val b = 12 + i * 113
            Tick((start + i.toLong() * f.spacing).toInt(), d[b].toInt() == 1, le(d, b + 1, 16, true))
        },
    )
}

private class State(val sqrt: BigInteger, val liquidity: BigInteger, val tick: Int, val feeRate: Long, val spacing: Int)

private fun stateOf(bytes: ByteArray) = State(le(bytes, 65, 16), le(bytes, 49, 16), le(bytes, 81, 4, true).toInt(), le(bytes, 45, 2).toLong(), le(bytes, 41, 2).toInt())

/** The contiguous arrays of one direction from the accounts given: the first is the array of the current tick (up: of tick + spacing). */
private fun ladder(f: Fx, s: State, aToB: Boolean, present: Set<Long>): List<QArray> {
    val span = 88L * s.spacing
    var start = Math.floorDiv((s.tick + if (aToB) 0 else s.spacing).toLong(), span) * span
    val out = mutableListOf<QArray>()
    while (start in present) {
        out += parseArray(f, start)
        start += if (aToB) -span else span
    }
    return out
}

private fun ceilDiv(a: BigInteger, b: BigInteger): BigInteger = a.add(b).subtract(BigInteger.ONE).divide(b)

private fun delta0(a: BigInteger, b: BigInteger, l: BigInteger, up: Boolean): BigInteger {
    val lo = a.min(b)
    val hi = a.max(b)
    val n = l.shiftLeft(64).multiply(hi.subtract(lo))
    return if (up) ceilDiv(n, hi.multiply(lo)) else n.divide(hi.multiply(lo))
}

private fun delta1(a: BigInteger, b: BigInteger, l: BigInteger, up: Boolean): BigInteger {
    val n = l.multiply(a.subtract(b).abs())
    return if (up) ceilDiv(n, Q64) else n.shiftRight(64)
}

private class Oracle(val out: BigInteger?, val crossed: Int)

/** The swap goes tick by tick over the read arrays; with no initialized tick left it goes to the edge of the last array and then stops. */
private fun oracle(s: State, arrays: List<QArray>, aToB: Boolean, amountIn: BigInteger): Oracle {
    if (arrays.isEmpty()) return Oracle(null, 0)
    // targets in the order of the swap
    val all = arrays.flatMap { it.ticks }
    val edge = if (aToB) arrays.last().ticks.first().index else arrays.last().ticks.last().index
    var sqrt = s.sqrt
    var l = s.liquidity
    var current = s.tick
    var remaining = amountIn
    var out = BigInteger.ZERO
    var crossed = 0
    val fee = bi(s.feeRate)
    while (remaining.signum() > 0) {
        val nextInit = if (aToB) all.filter { it.initialized && it.index <= current }.maxByOrNull { it.index } else all.filter { it.initialized && it.index > current }.minByOrNull { it.index }
        val beyondEdge = if (aToB) nextInit == null || nextInit.index < edge else nextInit == null || nextInit.index > edge
        val targetIndex = if (beyondEdge) edge else nextInit!!.index
        // the edge is already passed or reached: no array left
        if (aToB && current < edge) return Oracle(null, crossed)
        if (!aToB && current >= edge) return Oracle(null, crossed)
        val target = WhirlpoolTickMath.sqrtPriceAtTick(targetIndex)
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
            if (sqrt != target) return Oracle(out, crossed)
        } else {
            sqrt = target
        }
        if (remaining.signum() == 0) return Oracle(out, crossed)
        if (beyondEdge) return Oracle(null, crossed)
        l = if (aToB) l.subtract(nextInit!!.net) else l.add(nextInit!!.net)
        current = if (aToB) targetIndex - 1 else targetIndex
        crossed++
    }
    return Oracle(out, crossed)
}

private fun expectedResult(o: Oracle): QuoteResult = o.out?.let { QuoteResult.Filled(it) } ?: QuoteResult.NotEnoughLiquidity

private fun amounts(): List<BigInteger> {
    val list = mutableListOf<BigInteger>()
    var p = BigInteger.ONE
    repeat(18) {
        for (m in listOf(1L, 2L, 3L, 7L, 12L, 15L, 18L)) list += p.multiply(bi(m))
        p = p.multiply(BigInteger.TEN)
    }
    return list.sorted()
}

private class Ctx(val f: Fx, val state: State, val present: Set<Long>) {
    fun oracle(aToB: Boolean, amount: BigInteger, present: Set<Long> = this.present) = oracle(state, ladder(f, state, aToB, present), aToB, amount)
}

private fun ctxOf(f: Fx) = Ctx(f, stateOf(saved("${f.name}-pool").bytes), f.arrays.toSet())

class Qa052OrcaWhirlpoolsSwapTest {
    @Test
    fun `Q-052-1 F-11 AC 1 a pool is built from real accounts of both tick array formats and quotes in both directions`() {
        for (f in listOf(NORMAL, ADAPTIVE)) {
            val r = read(f)
            val p = pool(r)
            assertEquals("Orca Whirlpools", p.dex)
            assertEquals(r.static.mintA.toBase58(), p.tokenA.address)
            assertEquals(r.static.mintB.toBase58(), p.tokenB.address)
            assertEquals(NOW, p.dataTime)
        }
        val p = pool(read(NORMAL))
        val a = quote(p, true, bi(1_000_000_000))
        val b = quote(p, false, bi(1_000_000))
        assertTrue(a is QuoteResult.Filled && a.amountOut.signum() > 0, "A in: $a")
        assertTrue(b is QuoteResult.Filled && b.amountOut.signum() > 0, "B in: $b")
    }

    @Test
    fun `Q-052-2 F-13 AC 1 the quote equals the exact input swap for many amounts, both directions, tick crossings included`() {
        val c = ctxOf(NORMAL)
        val p = pool(read(NORMAL))
        var notEnough = 0
        val crossedTwoPlus = mutableSetOf<Boolean>()
        for (aToB in listOf(true, false)) {
            for (amount in amounts()) {
                val o = c.oracle(aToB, amount)
                assertEquals(expectedResult(o), quote(p, aToB, amount), "aToB=$aToB amount=$amount")
                if (o.out == null) notEnough++ else if (o.crossed >= 2) crossedTwoPlus += aToB
            }
        }
        assertTrue(notEnough > 0, "the amounts include the not-enough case")
        assertEquals(setOf(true, false), crossedTwoPlus, "both directions cross at least two ticks")
    }

    @Test
    fun `Q-052-3 F-13 AC 1 every committed vector gives exactly the expected output`() {
        val lines = File("test-vectors/orca-whirlpools/vectors.csv").readLines().drop(1).filter { it.isNotBlank() }
        assertTrue(lines.size >= 10, "at least 10 vectors")
        val reads = mapOf(NORMAL.name to read(NORMAL), ADAPTIVE.name to read(ADAPTIVE))
        var crossing2 = 0
        var notEnough = 0
        val directions = mutableSetOf<String>()
        val adaptiveOutputsForOneAmount = mutableMapOf<String, MutableSet<String>>()
        for (line in lines) {
            val v = line.split(",")
            val r = reads.getValue(v[0])
            val p = pool(r, ctx(time = Instant.ofEpochSecond(v[3].toLong())))
            directions += v[1]
            val result = quote(p, v[1] == "a_to_b", BigInteger(v[2]))
            if (v[4] == "NOT_ENOUGH") {
                assertEquals(QuoteResult.NotEnoughLiquidity, result, line)
                notEnough++
            } else {
                assertEquals(QuoteResult.Filled(BigInteger(v[4])), result, line)
                if (v[5].toInt() >= 2) crossing2++
            }
            if (v[0] == ADAPTIVE.name) adaptiveOutputsForOneAmount.getOrPut("${v[1]}/${v[2]}") { mutableSetOf() } += v[4]
        }
        assertEquals(setOf("a_to_b", "b_to_a"), directions)
        assertTrue(crossing2 > 0, "a vector crosses at least two ticks")
        assertTrue(notEnough > 0, "a vector is the not-enough case")
        assertTrue(lines.any { it.startsWith("adaptive-ts1") }, "an adaptive fee vector")
        assertTrue(adaptiveOutputsForOneAmount.values.any { it.size >= 2 }, "the adaptive fee changes the output of one amount with the chain time")
    }

    @Test
    fun `Q-052-4 F-13 AC 1 the output never falls when the input grows, and a tiny input gives zero not a crash`() {
        for (f in listOf(NORMAL, ADAPTIVE)) {
            val p = pool(read(f), ctx(time = Instant.ofEpochSecond(1_759_761_200)))
            for (aToB in listOf(true, false)) {
                var last = BigInteger.ZERO
                var refused = false
                for (amount in amounts()) {
                    when (val r = quote(p, aToB, amount)) {
                        is QuoteResult.NotEnoughLiquidity -> refused = true
                        is QuoteResult.Filled -> {
                            assertTrue(!refused, "${f.name} $aToB $amount filled after a smaller input was refused")
                            assertTrue(r.amountOut >= last, "${f.name} $aToB $amount")
                            last = r.amountOut
                        }
                    }
                }
                if (f === NORMAL) assertEquals(QuoteResult.Filled(BigInteger.ZERO), quote(p, aToB, BigInteger.ONE))
            }
        }
    }

    @Test
    fun `Q-052-5 F-13 AC 8 transfer fee mints change the quote by the rule of 6-3 in both directions`() {
        val cfg = { bp: Int -> TransferFeeConfig(TransferFee(BigInteger.ZERO, BigInteger.TEN.pow(15), bp), TransferFee(BigInteger.ZERO, BigInteger.TEN.pow(15), bp)) }
        val feeA = cfg(250)
        val feeB = cfg(100)
        val c = ctxOf(NORMAL)
        val p = pool(read(NORMAL), ctx(MintData(9, feeA, null), MintData(6, feeB, null)))
        for (aToB in listOf(true, false)) {
            val inCfg = if (aToB) feeA else feeB
            val outCfg = if (aToB) feeB else feeA
            for (amount in listOf(bi(1), bi(100), bi(10_000), bi(1_000_000), bi(250_000_000), bi(3_000_000_000), bi(40_000_000_000), BigInteger.TEN.pow(20))) {
                val net = amount.subtract(inCfg.fee(amount, 5))
                val expected: QuoteResult =
                    if (net.signum() == 0) {
                        QuoteResult.Filled(BigInteger.ZERO)
                    } else {
                        c.oracle(aToB, net).out?.let { QuoteResult.Filled(it.subtract(outCfg.fee(it, 5))) } ?: QuoteResult.NotEnoughLiquidity
                    }
                assertEquals(expected, quote(p, aToB, amount), "aToB=$aToB amount=$amount")
            }
        }
    }

    @Test
    fun `Q-052-6 F-13 AC 9 an input larger than the read tick arrays can take gives NotEnoughLiquidity, with an exact limit`() {
        val c = ctxOf(NORMAL)
        val p = pool(read(NORMAL))
        for (aToB in listOf(true, false)) {
            assertEquals(QuoteResult.NotEnoughLiquidity, quote(p, aToB, BigInteger.TEN.pow(30)))
            var lo = BigInteger.ONE
            var hi = BigInteger.TEN.pow(24)
            assertTrue(c.oracle(aToB, lo).out != null)
            assertTrue(c.oracle(aToB, hi).out == null, "the limit is below 10^24 in this direction")
            while (hi.subtract(lo) > BigInteger.ONE) {
                val mid = lo.add(hi).shiftRight(1)
                if (c.oracle(aToB, mid).out != null) lo = mid else hi = mid
            }
            assertTrue(quote(p, aToB, lo) is QuoteResult.Filled, "$aToB largest $lo")
            assertEquals(QuoteResult.NotEnoughLiquidity, quote(p, aToB, hi), "$aToB one more $hi")
        }
    }

    @Test
    fun `Q-052-7 F-13 AC 9 a pool with no tick array read gives NotEnoughLiquidity`() {
        val r = read(NORMAL, skip = NORMAL.arrays.toSet())
        val p = pool(r)
        assertEquals(QuoteResult.NotEnoughLiquidity, quote(p, true, bi(1_000_000)))
        assertEquals(QuoteResult.NotEnoughLiquidity, quote(p, false, bi(1_000)))
        assertEquals(QuoteResult.NotEnoughLiquidity, quote(p, true, bi(1)))
    }

    private fun gapCase(aToB: Boolean, asNull: Boolean) {
        val c = ctxOf(NORMAL)
        val full = c.present
        val order = ladder(NORMAL, c.state, aToB, full).map { it.start }
        assertTrue(order.size >= 4, "the fixture gives a ladder of at least 4 arrays: $order")
        val missing = order[1]
        val r = read(NORMAL, skip = setOf(missing))
        if (asNull) r.accounts[saved(arrayFile(NORMAL, missing)).address] = null
        val gap = pool(r)
        val whole = pool(read(NORMAL))
        var beyond = 0
        for (amount in amounts()) {
            val o = c.oracle(aToB, amount, full - missing)
            assertEquals(expectedResult(o), quote(gap, aToB, amount), "gap aToB=$aToB amount=$amount")
            if (o.out == null && c.oracle(aToB, amount).out != null) {
                beyond++
                assertTrue(quote(whole, aToB, amount) is QuoteResult.Filled)
            }
        }
        assertTrue(beyond > 0, "some amount needs the arrays beyond the missing one")
    }

    @Test
    fun `Q-052-8 F-13 AC 9 tech a missing tick array has no liquidity and the swap never jumps over it, both directions, absent or null`() {
        for (aToB in listOf(true, false)) for (asNull in listOf(false, true)) gapCase(aToB, asNull)
    }

    @Test
    fun `Q-052-9 tech a pool that is not a Whirlpool account, or has tick spacing 0, is a build failure`() {
        val r = read(NORMAL)
        val bad = BuildContext(5, NOW, NOW, PLAIN, PLAIN)
        assertIs<BuildResult.Failed>(ADAPTER.buildPool(r.static, SolanaAccount(ProgramIds.SPL_TOKEN, r.poolAccount.data), r.accounts, bad))
        assertIs<BuildResult.Failed>(ADAPTER.buildPool(r.static, SolanaAccount(PROGRAM, r.poolAccount.data.copyOf(100)), r.accounts, bad))
        val zero = saved("${NORMAL.name}-pool").bytes.copyOf()
        zero[41] = 0
        zero[42] = 0
        val rz = read(NORMAL, poolBytes = zero)
        assertIs<BuildResult.Failed>(build(rz))
    }

    @Test
    fun `Q-052-10 tech an adaptive fee pool without a valid oracle, or not yet open, is a build failure`() {
        val chain = Instant.ofEpochSecond(1_759_761_200)
        assertIs<BuildResult.Built>(build(read(ADAPTIVE), ctx(time = chain)))
        val noOracle = read(ADAPTIVE, withOracle = false)
        assertIs<BuildResult.Failed>(build(noOracle, ctx(time = chain)))
        val o = saved("${ADAPTIVE.name}-oracle")
        val missing = read(ADAPTIVE)
        missing.accounts[o.address] = null
        assertIs<BuildResult.Failed>(build(missing, ctx(time = chain)))
        // trade_enable_timestamp is the u64 after the pool key (offset 40)
        for ((enable, ok) in listOf(chain.epochSecond to true, chain.epochSecond + 1 to false, chain.epochSecond + 100_000 to false)) {
            val bytes = o.bytes.copyOf()
            BigInteger.valueOf(enable).toByteArray().reversedArray().copyInto(bytes, 40)
            val r = read(ADAPTIVE)
            r.accounts[o.address] = SolanaAccount(PROGRAM, bytes)
            val result = build(r, ctx(time = chain))
            if (ok) assertIs<BuildResult.Built>(result, "open at the chain time") else assertIs<BuildResult.Failed>(result, "not open at $enable")
        }
    }

    @Test
    fun `Q-052-11 F-13 AC 1 the quote is a pure function, the same input gives the same output from many threads`() {
        val p = pool(read(NORMAL))
        val expected = quote(p, true, bi(5_000_000_000))
        val results = java.util.concurrent.ConcurrentLinkedQueue<QuoteResult>()
        val threads = (1..8).map { Thread { repeat(50) { results += quote(p, true, bi(5_000_000_000)) } } }
        threads.forEach { it.start() }
        threads.forEach { it.join() }
        assertEquals(400, results.size)
        assertTrue(results.all { it == expected })
    }

    @Test
    fun `Q-052-12 tech the vector script, package lock and README are committed in test-vectors`() {
        val dir = File("test-vectors/orca-whirlpools")
        for (name in listOf("README.md", "make_vectors.mjs", "package.json", "package-lock.json", "vectors.csv")) {
            assertTrue(File(dir, name).isFile && File(dir, name).length() > 0, "missing $name")
        }
        assertTrue(File(dir, "README.md").readText().contains("make_vectors"), "the README names the script")
        assertTrue(File(dir, "make_vectors.mjs").readText().contains("swapQuoteByInputToken"), "vectors come from the Orca SDK")
    }
}
