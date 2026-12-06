package dexagg.solana.dex.meteora.dlmm.qa101

// QA acceptance tests for SOLANADEXA-101: Meteora DLMM fee mode 1 ("only Y", architecture.md 5.2, 6.3, 6.5; ADR-022).
// Written by QA from the criteria. Expected outputs come from three places that do not use the product code:
//  (1) the vectors made with the DLMM SDK 1.9.14 (the committed vectors file; the fee mode 1 rows are new here),
//  (2) QA's own exact-input swap of the program as 1.9.14 models it (qa-tests/QaDlmmSupport.kt), which now takes the fee
//      from the output when X is swapped for Y in fee mode 1, applied to the raw bytes of the saved accounts,
//  (3) one expected output of `swapQuote` 1.9.14 for the processed-order bin, kept here as text.
// The product is used only through its public API (MeteoraDlmmAdapter, DlmmDecoder, MeteoraDlmmStatic, SolanaPool.quote).
// Every test name starts with its scenario ID. The spec `solanadexa-101-meteora-dlmm-fee-mode-1.spec.ts` copies these
// files into a clean clone of the commit under test and runs them there with Gradle. No product file is changed.

import dexagg.core.market.QuoteResult
import dexagg.solana.dex.meteora.dlmm.DlmmDecoder
import dexagg.solana.dex.meteora.dlmm.DlmmPairKind
import dexagg.solana.dex.meteora.dlmm.qasupport.BS10
import dexagg.solana.dex.meteora.dlmm.qasupport.BS2
import dexagg.solana.dex.meteora.dlmm.qasupport.BS4
import dexagg.solana.dex.meteora.dlmm.qasupport.FEE1
import dexagg.solana.dex.meteora.dlmm.qasupport.World
import dexagg.solana.dex.meteora.dlmm.qasupport.acc
import dexagg.solana.dex.meteora.dlmm.qasupport.bi
import dexagg.solana.dex.meteora.dlmm.qasupport.ceilDiv
import dexagg.solana.dex.meteora.dlmm.qasupport.expectOut
import dexagg.solana.dex.meteora.dlmm.qasupport.feeMode0Pair
import dexagg.solana.dex.meteora.dlmm.qasupport.feeMode1Pair
import dexagg.solana.dex.meteora.dlmm.qasupport.quoteDir
import dexagg.solana.dex.meteora.dlmm.qasupport.refArrays
import dexagg.solana.dex.meteora.dlmm.qasupport.reference
import dexagg.solana.dex.meteora.dlmm.qasupport.vectorWorlds
import dexagg.solana.dex.meteora.dlmm.qasupport.writeU64
import dexagg.solana.dex.pool.BuildResult
import dexagg.solana.dex.pool.SolanaPool
import dexagg.solana.dex.token.MintData
import dexagg.solana.dex.token.TransferFee
import dexagg.solana.dex.token.TransferFeeConfig
import java.math.BigInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail
import dexagg.solana.dex.keys.Network
import dexagg.solana.dex.meteora.dlmm.qasupport.PROGRAM

private const val NEW_PAIR = "fee-mode-1-bs30"

/** The four pool labels of fee mode 1 in the vectors file: a real mainnet pair and the three saved pairs with byte 36 = 1. */
private val FEE_MODE_1_LABELS =
    listOf("sol-usdc-bs10-fee-mode-1", "sol-usdc-bs4-fee-mode-1", "extension-bs2-fee-mode-1", NEW_PAIR)

/** The three saved pairs and their fee mode 0 labels, for the comparison with fee mode 1. */
private val SAVED = listOf("sol-usdc-bs10" to BS10, "sol-usdc-bs4" to BS4, "extension-bs2" to BS2)

class Qa101MeteoraDlmmFeeMode1Test {
    @Test
    fun `Q-101-1 F-13 AC 1 every row of the vectors file gives exactly the expected output, also every fee mode 1 row`() {
        val lines = vectors()
        val worlds = vectorWorlds()
        val pools = mutableMapOf<Pair<String, Long>, SolanaPool>()
        var checked = 0
        for (line in lines.drop(1).filter { it.isNotBlank() }) {
            val c = line.split(",")
            val w = worlds.getValue(c[0])
            val key = c[0] to c[3].toLong()
            val pool = pools.getOrPut(key) { w.pool(c[3].toLong()) }
            val aToB = c[1] == "a_to_b"
            val amount = BigInteger(c[2])
            val r = pool.quoteDir(aToB, amount)
            if (c[4] == "NOT_ENOUGH") {
                assertEquals(QuoteResult.NotEnoughLiquidity, r, "vector: $line")
            } else {
                assertEquals(BigInteger(c[4]), assertIs<QuoteResult.Filled>(r, "vector: $line").amountOut, "vector: $line")
            }
            checked++
        }
        // Eight pools of 48 rows: the four of SOLANADEXA-100 and the four fee mode 1 pools of this task.
        assertEquals(384, checked, "the vectors file holds eight pools of 48 rows")
        for (label in FEE_MODE_1_LABELS) {
            assertEquals(48, lines.drop(1).count { it.startsWith("$label,") }, "the fee mode 1 vectors of $label")
        }
    }

    @Test
    fun `Q-101-2 F-13 AC 1 QA reference swap with the fee from the output agrees with every vector row`() {
        val lines = vectors()
        val worlds = vectorWorlds()
        for (line in lines.drop(1).filter { it.isNotBlank() }) {
            val c = line.split(",")
            val w = worlds.getValue(c[0])
            val ref = reference(w, w.refArrays(), c[3].toLong(), c[1] == "a_to_b", BigInteger(c[2]))
            if (c[4] == "NOT_ENOUGH") {
                assertEquals(null, ref.out, "reference, vector: $line")
            } else {
                assertEquals(BigInteger(c[4]), ref.out, "reference, vector: $line")
            }
        }
    }

    @Test
    fun `Q-101-3 F-13 AC 1 the three saved pairs with byte 36 = 1 build and their 144 vectors pass`() {
        val worlds = vectorWorlds()
        val rows = rowMap()
        var differing = 0
        var sameReverse = 0
        for ((base, _) in SAVED) {
            val mode0 = rows.getValue(base)
            val mode1 = rows.getValue("$base-fee-mode-1")
            assertEquals(mode0.keys, mode1.keys, "$base: the same rows in both fee modes")
            for ((key, out0) in mode0) {
                val out1 = mode1.getValue(key)
                if (key.startsWith("b_to_a")) {
                    // Y to X takes the fee from the input in both modes, so the output is exactly the same.
                    assertEquals(out0, out1, "$base Y to X must not change with fee mode 1: $key")
                    sameReverse++
                } else if (out0 != out1) {
                    differing++
                }
            }
            // The product, quoted from the same accounts with byte 36 = 1, gives the expected outputs (also in Q-101-1).
            val w = worlds.getValue("$base-fee-mode-1")
            assertNotNull(w.pool(w.lastUpdate + 20), "$base must build with byte 36 = 1")
        }
        assertEquals(72, sameReverse, "the 72 Y to X rows of the three saved pairs take the fee from the input")
        assertTrue(differing >= 30, "fee mode 1 must change at least 30 X to Y rows of the three saved pairs: $differing")
        // A small amount shows the fee side: 1,000 in from X to Y gives 90, not 91 (research SOLANADEXA-80 section 1.2).
        for (base in listOf("sol-usdc-bs10", "sol-usdc-bs4")) {
            val mode0 = rows.getValue(base).filterKeys { it.startsWith("a_to_b|1000|") }
            val mode1 = rows.getValue("$base-fee-mode-1").filterKeys { it.startsWith("a_to_b|1000|") }
            assertTrue(mode0.isNotEmpty() && mode0.values.all { it == "91" }, "$base: the fee mode 0 small output is 91: $mode0")
            assertTrue(mode1.values.all { it == "90" }, "$base: the fee mode 1 small output is 90: $mode1")
        }
    }

    @Test
    fun `Q-101-4 tech fee mode 1 X to Y takes the fee from the output of a bin whose only liquidity is processed orders`() {
        // The saved bs10 pair with byte 36 = 1, every bin emptied, the active bin holding only processed orders that sell
        // token Y: they count for X to Y (SDK 1.9.14 getLimitOrderAmountsBySwapDirection).
        val w = World(BS10, feeMode1Pair(World(BS10).pair))
        val activeIndex = w.arrayIndexOf(w.activeId)
        val zeroed =
            w.arrays.mapValues { (_, saved) ->
                saved.bytes.copyOf().also { d ->
                    for (k in 0 until 70) {
                        val o = 56 + 144 * k
                        writeU64(d, o, 0)
                        writeU64(d, o + 8, 0)
                        writeU64(d, o + 112, 0)
                        writeU64(d, o + 128, 0)
                        d[o + 140] = 0
                    }
                }
            }
        val activeArray = zeroed.getValue(activeIndex).copyOf()
        val offset = w.binOffset(w.activeId)
        writeU64(activeArray, offset + 128, 1_000_000_000) // processedOrderRemainingAmount
        activeArray[offset + 140] = 0 // bid orders: they sell Y
        val arrays = zeroed + (activeIndex to activeArray)
        val t = 1_793_662_300L
        val pool = w.pool(t, accounts = w.accounts(arrayBytes = arrays))
        val amount = bi(2_000_000_000)
        // The expected gross output of `swapQuote` of @meteora-ag/dlmm 1.9.14 on the same accounts at that chain time.
        val expected = BigInteger("183111573")
        assertEquals(expected, assertIs<QuoteResult.Filled>(pool.quoteDir(true, amount)).amountOut)
        val ref = reference(w, arrays, t, true, amount)
        assertEquals(expected, ref.out, "QA's reference must also give the SDK output")
        assertEquals(listOf(w.activeId), ref.touched, "the input must fill only the processed-order bin")
        // The same bin in fee mode 0 takes the fee from the input, so its output differs.
        val w0 = World(BS10)
        val pool0 = w0.pool(t, accounts = w0.accounts(arrayBytes = arrays))
        assertEquals(BigInteger("183111574"), assertIs<QuoteResult.Filled>(pool0.quoteDir(true, amount)).amountOut)
    }

    @Test
    fun `Q-101-5 F-13 AC 9 the not enough liquidity rows of the fee mode 1 pairs give NotEnoughLiquidity`() {
        val worlds = vectorWorlds()
        var notEnough = 0
        var newPairRows = 0
        for (line in vectors().drop(1).filter { it.isNotBlank() }) {
            val c = line.split(",")
            if (c[4] != "NOT_ENOUGH") continue
            val w = worlds.getValue(c[0])
            val pool = w.pool(c[3].toLong())
            assertEquals(QuoteResult.NotEnoughLiquidity, pool.quoteDir(c[1] == "a_to_b", BigInteger(c[2])), "vector: $line")
            if (c[0] in FEE_MODE_1_LABELS) notEnough++
            if (c[0] == NEW_PAIR) newPairRows++
        }
        assertEquals(9, newPairRows, "the nine not enough rows of the real fee mode 1 pair")
        assertEquals(45, notEnough, "the not enough rows of the four fee mode 1 pools")
        // An input beyond any liquidity gives NotEnoughLiquidity in both directions, also at the u64 edge.
        for (label in FEE_MODE_1_LABELS) {
            val w = worlds.getValue(label)
            val pool = w.pool(w.lastUpdate + 20)
            for (aToB in listOf(true, false)) {
                assertEquals(QuoteResult.NotEnoughLiquidity, pool.quoteDir(aToB, bi(10).pow(30)), "$label aToB=$aToB")
                assertEquals(
                    QuoteResult.NotEnoughLiquidity,
                    pool.quoteDir(aToB, BigInteger.ONE.shiftLeft(64)),
                    "$label u64 edge aToB=$aToB",
                )
            }
        }
    }

    @Test
    fun `Q-101-6 F-13 AC 8 with fee mode 1 the output transfer fee comes after the DEX fee`() {
        val config =
            TransferFeeConfig(
                TransferFee(BigInteger.ZERO, bi(1_000_000_000_000), 100),
                TransferFee(bi(3), bi(1_000_000_000_000), 250), // 2.5 %, at most 1e12
            )
        fun feeOf(amount: BigInteger): BigInteger =
            ceilDiv(amount.multiply(bi(250)), bi(10_000)).min(bi(1_000_000_000_000))

        val w = World(FEE1)
        val t = 1_794_178_848L
        val feeMintA = MintData(9, config, null)
        val feeMintB = MintData(6, config, null)
        val poolB = w.pool(t, b = feeMintB)
        val poolA = w.pool(t, a = feeMintA)
        var checked = 0
        // The amounts that the read bin arrays of this pair can take in each direction (see the vectors file).
        for (amount in listOf(bi(1_000_000), bi(1_000_000_000), bi(100_000_000_000), bi(3_000_000_000_000))) {
            // X to Y: the DEX fee comes from the output (fee mode 1), then the transfer fee of mint B.
            val grossXtoY = assertNotNull(reference(w, w.refArrays(), t, true, amount).out, "X to Y $amount")
            assertTrue(feeOf(grossXtoY).signum() > 0, "the transfer fee must be above 0 at $amount")
            expectOut(
                poolB.quoteDir(true, amount),
                grossXtoY.subtract(feeOf(grossXtoY)),
                "fee mode 1 X to Y with a transfer fee on mint B, in=$amount",
            )
            checked++
        }
        for (amount in listOf(bi(1_000_000), bi(1_000_000_000), bi(100_000_000_000), bi(300_000_000_000))) {
            // Y to X: the DEX fee comes from the input, and the transfer fee of mint A comes after the DEX math.
            val grossYtoX = assertNotNull(reference(w, w.refArrays(), t, false, amount).out, "Y to X $amount")
            assertTrue(feeOf(grossYtoX).signum() > 0, "the transfer fee must be above 0 at $amount")
            expectOut(
                poolA.quoteDir(false, amount),
                grossYtoX.subtract(feeOf(grossYtoX)),
                "fee mode 1 Y to X with a transfer fee on mint A, in=$amount",
            )
            checked++
        }
        assertEquals(8, checked)
    }

    @Test
    fun `Q-101-7 tech byte 36 = 1 builds and byte 36 = 2 is still a build failure naming the field`() {
        for ((label, fx) in listOf("sol-usdc-bs10" to BS10, "sol-usdc-bs4" to BS4, "extension-bs2" to BS2)) {
            val w = World(fx)
            assertIs<BuildResult.Built>(w.build(w.lastUpdate + 20, feeMode1Pair(w.pair)), "$label with byte 36 = 1 must build")
        }
        val w = World(FEE1)
        val pair = assertNotNull(DlmmDecoder.pair(acc(w.pair), PROGRAM), "the real pair")
        assertEquals(1, pair.collectFeeMode, "the real pair has collect_fee_mode 1")
        assertEquals(DlmmPairKind.LIMIT_ORDER, pair.kind)
        assertIs<BuildResult.Built>(w.build(w.lastUpdate + 20), "the real fee mode 1 pair must build")
        for (feeMode in listOf(2, 3, 255)) {
            val patched = w.pair.copyOf().also { it[36] = feeMode.toByte() }
            val failed = assertIs<BuildResult.Failed>(w.build(w.lastUpdate + 20, patched), "byte 36 = $feeMode must fail")
            assertTrue(failed.reason.contains("collect_fee_mode"), "the reason names the field: ${failed.reason}")
            assertTrue(failed.reason.contains("$feeMode"), "the reason names the value: ${failed.reason}")
        }
        // The function type check of the task before still holds.
        for (functionType in listOf(3, 255)) {
            val patched = w.pair.copyOf().also { it[35] = functionType.toByte() }
            val failed = assertIs<BuildResult.Failed>(w.build(w.lastUpdate + 20, patched), "byte 35 = $functionType must fail")
            assertTrue(failed.reason.contains("function_type"), "the reason names the field: ${failed.reason}")
        }
    }

    @Test
    fun `Q-101-8 tech the new pair vectors cover both directions, a small differing amount, crossed bins, two times, and not enough`() {
        val rows = vectors().drop(1).filter { it.startsWith("$NEW_PAIR,") }.map { it.split(",") }
        assertEquals(48, rows.size, "the vectors of the real fee mode 1 pair")
        assertTrue(rows.any { it[1] == "a_to_b" } && rows.any { it[1] == "b_to_a" }, "both directions")
        assertTrue(rows.map { it[3] }.distinct().size >= 2, "at least two chain times: ${rows.map { it[3] }.distinct()}")
        for (direction in listOf("a_to_b", "b_to_a")) {
            assertTrue(
                rows.any { it[1] == direction && it[5].toIntOrNull()?.let { n -> n >= 2 } == true },
                "$direction must cross at least two bins",
            )
            assertTrue(rows.any { it[1] == direction && it[4] == "NOT_ENOUGH" }, "$direction must have a not enough row")
        }
        // QA's reference, not the information column of the script, must cross two or more bins in each direction.
        val w = World(FEE1)
        var crossedDown = 0
        var crossedUp = 0
        for (c in rows) {
            val ref = reference(w, w.refArrays(), c[3].toLong(), c[1] == "a_to_b", BigInteger(c[2]))
            if (ref.touched.size >= 2) if (c[1] == "a_to_b") crossedDown++ else crossedUp++
        }
        assertTrue(crossedDown >= 3 && crossedUp >= 3, "crossed bins: a_to_b $crossedDown, b_to_a $crossedUp")
        // A small amount where fee mode 1 gives another output than fee mode 0: 1,000 X in gives 55, not 56.
        val mode1 = w.pool(1_794_178_848L)
        val mode0 = World(FEE1, feeMode0Pair(World(FEE1).pair)).pool(1_794_178_848L)
        assertEquals(BigInteger("55"), assertIs<QuoteResult.Filled>(mode1.quoteDir(true, bi(1_000))).amountOut)
        assertEquals(BigInteger("56"), assertIs<QuoteResult.Filled>(mode0.quoteDir(true, bi(1_000))).amountOut)
        // Y to X takes the fee from the input in both modes, so the small output is the same.
        assertEquals(mode0.quoteDir(false, bi(1_000)), mode1.quoteDir(false, bi(1_000)))
    }

    private fun vectors(): List<String> =
        object {}.javaClass.getResourceAsStream("/vectors/meteora-dlmm.csv")?.bufferedReader()?.readLines() ?: fail("no vectors file")

    /** The vectors by pool label: `direction|amount|time` to the expected output. */
    private fun rowMap(): Map<String, Map<String, String>> =
        vectors()
            .drop(1)
            .filter { it.isNotBlank() }
            .map { it.split(",") }
            .groupBy({ it[0] }, { "${it[1]}|${it[2]}|${it[3]}" to it[4] })
            .mapValues { (_, rows) -> rows.toMap() }
}
