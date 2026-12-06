package dexagg.solana.dex.meteora.dlmm.qa100

// QA acceptance tests for SOLANADEXA-100: Meteora DLMM pair kinds and limit order liquidity of the 0.12.0 program
// (architecture.md 5.2, 6.3, 6.4, 6.5, 6.6; ADR-022). Written by QA from the criteria.
// Expected outputs come from three places that do not use the product code:
//  (1) the vectors made with the DLMM SDK 1.9.14 (the committed vectors file),
//  (2) QA's own exact-input swap of the program as 1.9.14 models it (qa-tests/QaDlmmSupport.kt), applied to the raw bytes
//      of the saved real mainnet accounts, and
//  (3) the 1.7.5 outputs of the saved bs10 pair, kept here as text, for the liquidity mining rows.
// The product is used only through its public API (MeteoraDlmmAdapter, MeteoraDlmmStatic, DlmmDecoder, SolanaPool.quote).
// Every test name starts with its scenario ID. The spec `solanadexa-100-meteora-dlmm-pair-kinds.spec.ts` copies these
// files into a clean clone of the commit under test and runs them there with Gradle. No product file is changed.

import dexagg.core.market.QuoteResult
import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.meteora.dlmm.DlmmDecoder
import dexagg.solana.dex.meteora.dlmm.DlmmPair
import dexagg.solana.dex.meteora.dlmm.DlmmPairKind
import dexagg.solana.dex.meteora.dlmm.MeteoraDlmmAdapter
import dexagg.solana.dex.meteora.dlmm.qasupport.ALL
import dexagg.solana.dex.meteora.dlmm.qasupport.BS10
import dexagg.solana.dex.meteora.dlmm.qasupport.World
import dexagg.solana.dex.meteora.dlmm.qasupport.acc
import dexagg.solana.dex.meteora.dlmm.qasupport.bi
import dexagg.solana.dex.meteora.dlmm.qasupport.expectOut
import dexagg.solana.dex.meteora.dlmm.qasupport.ladder
import dexagg.solana.dex.meteora.dlmm.qasupport.liquidityMiningPair
import dexagg.solana.dex.meteora.dlmm.qasupport.quoteDir
import dexagg.solana.dex.meteora.dlmm.qasupport.refArrays
import dexagg.solana.dex.meteora.dlmm.qasupport.reference
import dexagg.solana.dex.meteora.dlmm.qasupport.rewardMiningPair
import dexagg.solana.dex.meteora.dlmm.qasupport.saved
import dexagg.solana.dex.meteora.dlmm.qasupport.vectorWorlds
import dexagg.solana.dex.meteora.dlmm.qasupport.writeU64
import dexagg.solana.dex.pool.BuildResult
import dexagg.solana.dex.pool.SolanaPool
import java.math.BigInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail
import dexagg.solana.dex.keys.Network
import dexagg.solana.dex.meteora.dlmm.qasupport.PROGRAM

private const val LIMIT_ORDER_POOL = "sol-usdc-bs10"
private const val MINTING_POOL = "sol-usdc-bs10-liquidity-mining"

class Qa100MeteoraDlmmPairKindsTest {
    @Test
    fun `Q-100-1 F-13 AC 1 every row of the SDK 1-9-14 vectors gives exactly the expected output`() {
        val lines = vectors()
        val worlds = vectorWorlds()
        val pools = mutableMapOf<Pair<String, Long>, SolanaPool>()
        var checked = 0
        val labels = mutableSetOf<String>()
        for (line in lines.drop(1).filter { it.isNotBlank() }) {
            val c = line.split(",")
            labels += c[0]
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
        // Since SOLANADEXA-101 the file also has fee mode 1 vectors for the three saved pairs and a real fee mode 1 pair.
        assertEquals(
            setOf(LIMIT_ORDER_POOL, MINTING_POOL, "sol-usdc-bs4", "extension-bs2") +
                setOf("sol-usdc-bs10-fee-mode-1", "sol-usdc-bs4-fee-mode-1", "extension-bs2-fee-mode-1", "fee-mode-1-bs30"),
            labels,
        )
        assertTrue(checked >= 384, "the 1.9.14 vectors hold eight pools of 48 rows: $checked")
        assertEquals(48, lines.drop(1).count { it.startsWith("$MINTING_POOL,") })
    }

    @Test
    fun `Q-100-2 F-13 AC 1 QA reference swap of the SDK 1-9-14 program agrees with every vector row`() {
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
    fun `Q-100-3 F-13 AC 9 an input larger than the read bin arrays with their order liquidity gives NotEnoughLiquidity`() {
        // The saved pairs: a huge input cannot be used up within the seven read arrays, also with their order liquidity.
        for (fx in ALL) {
            val w = World(fx)
            val pool = w.pool(w.lastUpdate + 10)
            val huge = bi(10).pow(30)
            for (aToB in listOf(true, false)) {
                assertEquals(QuoteResult.NotEnoughLiquidity, pool.quoteDir(aToB, huge), "${fx.name} aToB=$aToB")
                assertEquals(QuoteResult.NotEnoughLiquidity, pool.quoteDir(aToB, BigInteger.ONE.shiftLeft(64)), "${fx.name} u64 edge aToB=$aToB")
            }
        }
        // Every bin holds only order liquidity: the side that counts can take a small input, but not a huge one.
        val w = World(BS10)
        val orders = w.arrays.mapValues { (_, s) ->
            s.bytes.copyOf().also { d ->
                for (k in 0 until 70) {
                    val o = 56 + 144 * k
                    writeU64(d, o, 0) // amount X
                    writeU64(d, o + 8, 0) // amount Y
                    writeU64(d, o + 112, 1_000) // open orders
                    writeU64(d, o + 128, 0)
                    d[o + 140] = 1 // ask side: these orders sell X, so they count for B to A
                }
            }
        }
        val pool = w.pool(w.lastUpdate + 10, accounts = w.accounts(arrayBytes = orders))
        assertIs<QuoteResult.Filled>(pool.quoteDir(false, bi(1_000)), "the order-only bins must take a small input")
        assertEquals(QuoteResult.NotEnoughLiquidity, pool.quoteDir(false, bi(10).pow(30)))
        // X to Y has no liquidity at all: the orders sell X and do not count for that direction.
        assertEquals(QuoteResult.NotEnoughLiquidity, pool.quoteDir(true, bi(1_000)))
    }

    @Test
    fun `Q-100-4 F-11 AC 1 real pairs decode to the right pair kind`() {
        for (fx in ALL) {
            val w = World(fx)
            val pair = assertNotNull(DlmmDecoder.pair(acc(w.pair), PROGRAM), fx.name)
            assertEquals(0, pair.functionType, fx.name)
            assertEquals(0, pair.collectFeeMode, fx.name)
            assertTrue(pair.rewardMints.all { it == DlmmPair.NO_REWARD_MINT }, "${fx.name}: the saved pairs have no reward mint")
            assertEquals(DlmmPairKind.LIMIT_ORDER, pair.kind, fx.name)
            // The adapter's own decode still gives the keys of the pair.
            assertNotNull(MeteoraDlmmAdapter(Network.MAINNET).decodePool(w.address, acc(w.pair)), fx.name)
        }
        // A real mainnet pair with byte 35 = 0 and reward 0 mint set is a liquidity mining pair (architecture.md 6.5).
        val reward = saved("reward-pair")
        val pair = assertNotNull(DlmmDecoder.pair(acc(reward.bytes), PROGRAM), "reward-pair")
        assertEquals(0, pair.functionType)
        assertEquals(Pubkey.fromBase58("LFG1ezantSY2LPX8jRz2qa31pPEhpwN9msFDzZw4T9Q"), pair.rewardMints[0])
        assertEquals(DlmmPair.NO_REWARD_MINT, pair.rewardMints[1])
        assertEquals(DlmmPairKind.LIQUIDITY_MINING, pair.kind)
        // Byte 35 = 1 alone is also a liquidity mining pair.
        val w = World(BS10)
        assertEquals(DlmmPairKind.LIQUIDITY_MINING, assertNotNull(DlmmDecoder.pair(acc(liquidityMiningPair(w.pair)), PROGRAM)).kind)
    }

    @Test
    fun `Q-100-5 tech byte 35 = 0, 1, 2 build and 3 fails naming the field, byte 36 = 0, 1 build and 2 fails naming the field`() {
        val w = World(BS10)
        val t = w.lastUpdate + 20
        for (functionType in listOf(0, 1, 2)) {
            val pair = w.pair.copyOf().also { it[35] = functionType.toByte() }
            assertIs<BuildResult.Built>(w.build(t, pair), "byte 35 = $functionType must build")
        }
        for (functionType in listOf(3, 4, 255)) {
            val pair = w.pair.copyOf().also { it[35] = functionType.toByte() }
            val failed = assertIs<BuildResult.Failed>(w.build(t, pair), "byte 35 = $functionType must fail")
            assertTrue(failed.reason.contains("function_type"), "the reason names the field: ${failed.reason}")
            assertTrue(failed.reason.contains("$functionType"), "the reason names the value: ${failed.reason}")
        }
        // SOLANADEXA-101: fee mode 1 builds now; a value above 1 is still a build failure.
        for (feeMode in listOf(0, 1)) {
            val pair = w.pair.copyOf().also { it[36] = feeMode.toByte() }
            assertIs<BuildResult.Built>(w.build(t, pair), "byte 36 = $feeMode must build")
        }
        for (feeMode in listOf(2, 255)) {
            val pair = w.pair.copyOf().also { it[36] = feeMode.toByte() }
            val failed = assertIs<BuildResult.Failed>(w.build(t, pair), "byte 36 = $feeMode must fail")
            assertTrue(failed.reason.contains("collect_fee_mode"), "the reason names the field: ${failed.reason}")
            assertTrue(failed.reason.contains("$feeMode"), "the reason names the value: ${failed.reason}")
        }
    }

    @Test
    fun `Q-100-6 tech order liquidity on the side that does not count for the direction is not used`() {
        val w = World(BS10)
        val t = w.lastUpdate + 20
        val index = w.arrayIndexOf(w.activeId)
        val base = w.arrays.getValue(index).bytes
        fun binWithOrders(
            open: Long,
            askSide: Int,
        ): ByteArray =
            base.copyOf().also { d ->
                val o = w.binOffset(w.activeId)
                writeU64(d, o, 0) // amount X
                writeU64(d, o + 8, 0) // amount Y
                writeU64(d, o + 112, open) // open orders
                writeU64(d, o + 128, 0)
                d[o + 140] = askSide.toByte()
            }
        // A to B counts bid orders (ask side 0). Ask side 1 sells X and must not count, whatever its amount.
        val withWrongSide = binWithOrders(1_000_000_000, askSide = 1)
        val zeroed = binWithOrders(0, askSide = 1)
        val accountsWith = w.accounts(arrayBytes = mapOf(index to withWrongSide))
        val accountsZero = w.accounts(arrayBytes = mapOf(index to zeroed))
        val poolWith = w.pool(t, accounts = accountsWith)
        val poolZero = w.pool(t, accounts = accountsZero)
        var filled = 0
        for (amount in ladder()) {
            val ref = reference(w, w.refArrays().toMutableMap().also { it[index] = withWrongSide }, t, true, amount)
            expectOut(poolWith.quoteDir(true, amount), ref.out, "wrong side A to B in=$amount")
            assertEquals(poolZero.quoteDir(true, amount), poolWith.quoteDir(true, amount), "wrong side orders changed the quote at in=$amount")
            if (poolWith.quoteDir(true, amount) is QuoteResult.Filled) filled++
        }
        assertTrue(filled > 5, "the scenario must give filled quotes from the other bins: $filled")
    }

    @Test
    fun `Q-100-7 tech a bin with only order liquidity is used, including the processed orders`() {
        val w = World(BS10)
        val t = w.lastUpdate + 20
        val index = w.arrayIndexOf(w.activeId)
        val base = w.arrays.getValue(index).bytes
        fun binWithOrders(
            open: Long,
            processed: Long,
        ): ByteArray =
            base.copyOf().also { d ->
                val o = w.binOffset(w.activeId)
                writeU64(d, o, 0) // amount X
                writeU64(d, o + 8, 0) // amount Y
                writeU64(d, o + 112, open)
                writeU64(d, o + 128, processed)
                d[o + 140] = 1 // ask side: the orders sell X and count for B to A
            }
        val cases =
            listOf(
                "open orders" to binWithOrders(1_000_000_000, 0),
                "processed orders" to binWithOrders(0, 1_000_000_000),
            )
        val zeroed = binWithOrders(0, 0)
        val poolZero = w.pool(t, accounts = w.accounts(arrayBytes = mapOf(index to zeroed)))
        for ((label, bytes) in cases) {
            val ref = reference(w, w.refArrays().toMutableMap().also { it[index] = bytes }, t, false, bi(1_000_000))
            assertNotNull(ref.out, "$label: the reference must fill from the order-only bin")
            val pool = w.pool(t, accounts = w.accounts(arrayBytes = mapOf(index to bytes)))
            val withOrders = pool.quoteDir(false, bi(1_000_000))
            expectOut(withOrders, ref.out, "$label order-only bin")
            assertTrue(withOrders != poolZero.quoteDir(false, bi(1_000_000)), "$label: the order-only bin must change the quote")
        }
    }

    @Test
    fun `Q-100-8 tech a bin with pool, processed, and open liquidity is filled in the program order`() {
        val w = World(BS10)
        val t = w.lastUpdate + 20
        val index = w.arrayIndexOf(w.activeId)
        val base = w.arrays.getValue(index).bytes
        // A to B fills the market making amount, then processed orders, then open orders.
        val bytes =
            base.copyOf().also { d ->
                val o = w.binOffset(w.activeId)
                writeU64(d, o, 0) // amount X
                writeU64(d, o + 8, 1_000_000) // amount Y
                writeU64(d, o + 112, 2_000_000_000) // open orders
                writeU64(d, o + 128, 1_000_000_000) // processed orders
                d[o + 140] = 0 // bid side: these orders sell Y and count for A to B
            }
        val arrays = w.refArrays().toMutableMap().also { it[index] = bytes }
        val pool = w.pool(t, accounts = w.accounts(arrayBytes = mapOf(index to bytes)))
        // One amount stops inside the processed orders, a larger one inside the open orders.
        for (amount in listOf(bi(100_000_000), bi(2_000_000_000), bi(30_000_000_000))) {
            val ref = reference(w, arrays, t, true, amount)
            assertNotNull(ref.out, "amount $amount must be filled")
            assertEquals(ref.out, assertIs<QuoteResult.Filled>(pool.quoteDir(true, amount)).amountOut, "fill order at in=$amount")
        }
    }

    @Test
    fun `Q-100-9 tech a liquidity mining pair ignores non-zero bin bytes 112 to 143`() {
        val w = World(BS10)
        val t = w.lastUpdate + 20
        val zeroed =
            w.arrays.mapValues { (_, s) ->
                s.bytes.copyOf().also { d ->
                    for (k in 0 until 70) {
                        val o = 56 + 144 * k
                        for (b in 112 until 144) d[o + b] = 0
                    }
                }
            }
        val savedAccounts = w.accounts()
        val zeroAccounts = w.accounts(arrayBytes = zeroed)
        val byByte = assertIs<BuildResult.Built>(w.build(t, liquidityMiningPair(w.pair), savedAccounts)).pool
        val byByteZero = assertIs<BuildResult.Built>(w.build(t, liquidityMiningPair(w.pair), zeroAccounts)).pool
        val byReward = assertIs<BuildResult.Built>(w.build(t, rewardMiningPair(w.pair), savedAccounts)).pool
        val limitOrder = w.pool(t, savedAccounts)
        var differentFromLimitOrder = 0
        for (aToB in listOf(true, false)) for (amount in ladder()) {
            val expected = byByteZero.quoteDir(aToB, amount)
            assertEquals(expected, byByte.quoteDir(aToB, amount), "saved order bytes changed the liquidity mining quote, aToB=$aToB in=$amount")
            assertEquals(expected, byReward.quoteDir(aToB, amount), "a reward mint did not make the pair liquidity mining, aToB=$aToB in=$amount")
            if (expected != limitOrder.quoteDir(aToB, amount)) differentFromLimitOrder++
        }
        assertTrue(differentFromLimitOrder > 0, "the saved order bytes must change the quote of the limit order pair")
    }

    @Test
    fun `Q-100-10 tech the byte-35=1 vectors pass and equal the SDK 1-7-5 outputs of that pair`() {
        val old = OLD_BS10.map { it.split("|") }.associate { (d, amount, time, out) -> "$d|$amount|$time" to out }
        assertEquals(48, old.size)
        val w = World(BS10)
        val lmPair = liquidityMiningPair(w.pair)
        val rows = vectors().drop(1).filter { it.startsWith("$MINTING_POOL,") }.map { it.split(",") }
        assertEquals(48, rows.size, "the liquidity mining vectors must exist")
        val pools = mutableMapOf<Long, SolanaPool>()
        for (c in rows) {
            val key = "${c[1]}|${c[2]}|${c[3]}"
            val expected = assertNotNull(old[key], "no 1.7.5 row for $key")
            assertEquals(expected, c[4], "the liquidity mining vector differs from the 1.7.5 output: ${c.joinToString(",")}")
            // The product, quoted from the same accounts with byte 35 = 1, gives the 1.7.5 output too.
            val pool = pools.getOrPut(c[3].toLong()) { World(BS10, lmPair).pool(c[3].toLong()) }
            val quote = pool.quoteDir(c[1] == "a_to_b", BigInteger(c[2]))
            // QA's reference with no limit orders is the same 1.7.5 math.
            val ref = reference(World(BS10, lmPair), w.refArrays(), c[3].toLong(), c[1] == "a_to_b", BigInteger(c[2]))
            if (expected == "NOT_ENOUGH") {
                assertEquals(QuoteResult.NotEnoughLiquidity, quote, "product $key")
                assertEquals(null, ref.out, "reference $key")
            } else {
                assertEquals(BigInteger(expected), assertIs<QuoteResult.Filled>(quote).amountOut, "product $key")
                assertEquals(BigInteger(expected), ref.out, "reference $key")
            }
        }
    }

    private fun vectors(): List<String> =
        object {}.javaClass.getResourceAsStream("/vectors/meteora-dlmm.csv")?.bufferedReader()?.readLines() ?: fail("no vectors file")

    private companion object {
        /** The 48 vectors of the saved bs10 pair made with SDK 1.7.5 (the vectors of main before SOLANADEXA-100). */
        val OLD_BS10 =
            listOf(
                "a_to_b|1|1793662263|0",
                "a_to_b|1000|1793662263|91",
                "a_to_b|1000000|1793662263|91555",
                "a_to_b|1000000000|1793662263|91555512",
                "a_to_b|100000000000|1793662263|9155551212",
                "a_to_b|3000000000000|1793662263|270260305994",
                "a_to_b|5000000000000|1793662263|439954744220",
                "a_to_b|100000000000000|1793662263|NOT_ENOUGH",
                "b_to_a|1|1793662263|0",
                "b_to_a|1000|1793662263|10889",
                "b_to_a|1000000|1793662263|10900414",
                "b_to_a|1000000000|1793662263|10889596388",
                "b_to_a|100000000000|1793662263|1085773209039",
                "b_to_a|300000000000|1793662263|3232768464942",
                "b_to_a|1000000000000|1793662263|10443821108419",
                "b_to_a|3000000000000|1793662263|NOT_ENOUGH",
                "a_to_b|1|1793662363|0",
                "a_to_b|1000|1793662363|91",
                "a_to_b|1000000|1793662363|91555",
                "a_to_b|1000000000|1793662363|91555787",
                "a_to_b|100000000000|1793662363|9155578706",
                "a_to_b|3000000000000|1793662363|270274343868",
                "a_to_b|5000000000000|1793662363|439967536034",
                "a_to_b|100000000000000|1793662363|NOT_ENOUGH",
                "b_to_a|1|1793662363|0",
                "b_to_a|1000|1793662363|10889",
                "b_to_a|1000000|1793662363|10900446",
                "b_to_a|1000000000|1793662363|10889498633",
                "b_to_a|100000000000|1793662363|1085725976626",
                "b_to_a|300000000000|1793662363|3232356983570",
                "b_to_a|1000000000000|1793662363|10442893019619",
                "b_to_a|3000000000000|1793662363|NOT_ENOUGH",
                "a_to_b|1|1793663263|0",
                "a_to_b|1000|1793663263|91",
                "a_to_b|1000000|1793663263|91555",
                "a_to_b|1000000000|1793663263|91555878",
                "a_to_b|100000000000|1793663263|9155587871",
                "a_to_b|3000000000000|1793663263|270287883942",
                "a_to_b|5000000000000|1793663263|439979874234",
                "a_to_b|100000000000000|1793663263|NOT_ENOUGH",
                "b_to_a|1|1793663263|0",
                "b_to_a|1000|1793663263|10900",
                "b_to_a|1000000|1793663263|10900457",
                "b_to_a|1000000000|1793663263|10889553026",
                "b_to_a|100000000000|1793663263|1085743887281",
                "b_to_a|300000000000|1793663263|3232500531896",
                "b_to_a|1000000000000|1793663263|10443201009152",
                "b_to_a|3000000000000|1793663263|NOT_ENOUGH",
            )
    }
}
