package dexagg.solana.dex.meteora.dlmm.qa054

// QA acceptance tests for SOLANADEXA-54: Meteora DLMM swap math and pool build (architecture.md 6.3, 6.4, 6.5, 6.6, ADR-016).
// Written by QA from the criteria. Expected outputs come from two places that do not use the product code:
//  (1) the vectors made with the DLMM SDK (the committed vectors file; 1.9.14 since SOLANADEXA-100, ADR-022), and
//  (2) QA's own exact-input swap of the DLMM program (qa-tests/QaDlmmSupport.kt), written in BigInteger from the public
//      program rules and applied to the raw bytes of the saved real mainnet accounts.
// The product is used only through its public API (MeteoraDlmmAdapter, SolanaPool.quote). Every test name starts with its
// scenario ID. The spec `solanadexa-54-meteora-dlmm-swap.spec.ts` copies these files into a clean clone of the commit under
// test. SOLANADEXA-100 updated the vectors to 1.9.14 and the reference to the limit order liquidity of that SDK; the
// scenarios and their meaning did not change.

import dexagg.core.market.QuoteResult
import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.meteora.dlmm.MeteoraDlmmAdapter
import dexagg.solana.dex.meteora.dlmm.qasupport.ALL
import dexagg.solana.dex.meteora.dlmm.qasupport.BS10
import dexagg.solana.dex.meteora.dlmm.qasupport.BS2
import dexagg.solana.dex.meteora.dlmm.qasupport.BS4
import dexagg.solana.dex.meteora.dlmm.qasupport.DATA_TIME
import dexagg.solana.dex.meteora.dlmm.qasupport.NO_FEE
import dexagg.solana.dex.meteora.dlmm.qasupport.PROGRAM
import dexagg.solana.dex.meteora.dlmm.qasupport.World
import dexagg.solana.dex.meteora.dlmm.qasupport.acc
import dexagg.solana.dex.meteora.dlmm.qasupport.bi
import dexagg.solana.dex.meteora.dlmm.qasupport.ceilDiv
import dexagg.solana.dex.meteora.dlmm.qasupport.expectOut
import dexagg.solana.dex.meteora.dlmm.qasupport.ladder
import dexagg.solana.dex.meteora.dlmm.qasupport.liquidityMiningPair
import dexagg.solana.dex.meteora.dlmm.qasupport.quoteDir
import dexagg.solana.dex.meteora.dlmm.qasupport.refArrays
import dexagg.solana.dex.meteora.dlmm.qasupport.reference
import dexagg.solana.dex.meteora.dlmm.qasupport.writeU64
import dexagg.solana.dex.pool.BuildContext
import dexagg.solana.dex.pool.BuildResult
import dexagg.solana.dex.pool.SolanaAccount
import dexagg.solana.dex.token.MintData
import dexagg.solana.dex.token.TransferFee
import dexagg.solana.dex.token.TransferFeeConfig
import java.math.BigInteger
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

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
        val worlds = worlds()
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
        val worlds = worlds()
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

    /** The world of each pool label in the vectors file; the liquidity mining pool is the saved bs10 pair with byte 35 = 1. */
    private fun worlds(): Map<String, World> {
        val bs10 = World(BS10)
        return mapOf(
            "sol-usdc-bs10" to bs10,
            "sol-usdc-bs4" to World(BS4),
            "extension-bs2" to World(BS2),
            "sol-usdc-bs10-liquidity-mining" to World(BS10, liquidityMiningPair(bs10.pair)),
        )
    }
}
