package dexagg.solana.dex.pool.qa046

// QA acceptance tests for SOLANADEXA-46: SolanaPool with transfer fees and the DEX adapter contract
// (architecture.md 5.2, 6.3, 6.4; SOLANADEXA-13 AC 8, AC 11). Written by QA from the criteria. They use only the public
// API of `solana-dex`: SolanaPool, DexMath, DexMathResult, DexAdapter, DexAdapters, PoolStatic, BuildContext, BuildResult,
// MintData, TransferFee, TransferFeeConfig. The spec `solanadexa-46-solana-pool.spec.ts` copies this file into a clean
// clone of the commit under test and runs it there. Every test name starts with its scenario ID.

import dexagg.core.market.Pool
import dexagg.core.market.QuoteResult
import dexagg.core.market.TokenId
import dexagg.solana.dex.keys.Network
import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.pool.BuildContext
import dexagg.solana.dex.pool.BuildResult
import dexagg.solana.dex.pool.DexAdapter
import dexagg.solana.dex.pool.DexAdapters
import dexagg.solana.dex.pool.DexMath
import dexagg.solana.dex.pool.DexMathResult
import dexagg.solana.dex.pool.PoolDiscovery
import dexagg.solana.dex.pool.PoolKeys
import dexagg.solana.dex.pool.PoolStatic
import dexagg.solana.dex.pool.PriceFraction
import dexagg.solana.dex.pool.SolanaAccount
import dexagg.solana.dex.pool.SolanaPool
import dexagg.solana.dex.token.MintData
import dexagg.solana.dex.token.TransferFee
import dexagg.solana.dex.token.TransferFeeConfig
import java.io.File
import java.math.BigInteger
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private val MINT_A = Pubkey.fromBase58("EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v")
private val MINT_B = Pubkey.fromBase58("2b1kV6DkPAnxd5ixfnxCpjxmKwqjjaYmCZfHsFu24GXo")
private val POOL = Pubkey.fromBase58("Af6CcjXhaJd6tzTrPmPF6jWHGLP9ngAsZUHNez61QcLd")
private val SYSTEM = Pubkey.fromBase58("11111111111111111111111111111111")
private val TIME = Instant.parse("2026-11-02T10:00:00Z")
private val HUGE = BigInteger("18446744073709551615")

private fun big(value: Long) = BigInteger.valueOf(value)

private fun noFee() = MintData(decimals = 6, transferFee = null, tokenMetadataSymbol = null)

private fun feeMint(
    bps: Int,
    max: BigInteger = HUGE,
    epoch: Long = 0,
) = MintData(6, TransferFeeConfig(TransferFee(big(0), max, bps), TransferFee(big(epoch), max, bps)), null)

/** Fake math: gross out = net in × [numerator] / [denominator] (whole numbers). Records every call. */
private class FakeMath(
    private val numerator: Long = 2,
    private val denominator: Long = 1,
    private val limit: BigInteger? = null,
) : DexMath {
    val calls = CopyOnWriteArrayList<Pair<BigInteger, Boolean>>()

    override fun swap(
        netAmountIn: BigInteger,
        aToB: Boolean,
    ): DexMathResult {
        calls.add(netAmountIn to aToB)
        if (limit != null && netAmountIn > limit) return DexMathResult.NotEnoughLiquidity
        val gross = netAmountIn * big(numerator) / big(denominator)
        // A direction marker, so a test can see that A to B and B to A reach the math the right way round.
        return DexMathResult.Gross(if (aToB) gross else gross + big(1))
    }
}

private fun pool(
    math: DexMath,
    a: MintData = noFee(),
    b: MintData = noFee(),
    dataTime: Instant? = TIME,
    epoch: Long = 100,
) = SolanaPool(POOL, "Fake DEX", MINT_A, MINT_B, a, b, dataTime, epoch, math)

private val TOKEN_A = TokenId("solana", MINT_A.toBase58())
private val TOKEN_B = TokenId("solana", MINT_B.toBase58())

private fun filled(result: QuoteResult): BigInteger = (result as QuoteResult.Filled).amountOut

class Qa046SolanaPoolTest {
    @Test
    fun `Q-046-1 AC 13-8 no fee on either mint gives the math output`() {
        assertEquals(big(2000), filled(pool(FakeMath()).quote(TOKEN_A, big(1000))))
    }

    @Test
    fun `Q-046-2 AC 13-8 fee on the input is taken before the math`() {
        val math = FakeMath()
        // 1% of 1000 = 10; net 990; the fake math doubles it.
        assertEquals(big(1980), filled(pool(math, a = feeMint(100)).quote(TOKEN_A, big(1000))))
        assertEquals(listOf(big(990) to true), math.calls)
    }

    @Test
    fun `Q-046-3 AC 13-8 fee on the output is taken after the math`() {
        val math = FakeMath()
        // Math gets 1000 and gives 2000. 1% of 2000 = 20.
        assertEquals(big(1980), filled(pool(math, b = feeMint(100)).quote(TOKEN_A, big(1000))))
        assertEquals(listOf(big(1000) to true), math.calls)
    }

    @Test
    fun `Q-046-4 AC 13-8 fee on both mints`() {
        val math = FakeMath()
        // Net 990; gross 1980; fee ceil(19.8) = 20; out 1960.
        val result = pool(math, a = feeMint(100), b = feeMint(100)).quote(TOKEN_A, big(1000))
        assertEquals(big(1960), filled(result))
        assertEquals(listOf(big(990) to true), math.calls)
    }

    @Test
    fun `Q-046-5 AC 13-8 fees on both mints in the other direction use the right mint for each side`() {
        val math = FakeMath()
        // Input is B (fee 1%): net 990. Math B to A gives 1980 + 1 = 1981. Output is A (fee 10%): ceil(198.1) = 199.
        val result = pool(math, a = feeMint(1000), b = feeMint(100)).quote(TOKEN_B, big(1000))
        assertEquals(big(1981 - 199), filled(result))
        assertEquals(listOf(big(990) to false), math.calls)
    }

    @Test
    fun `Q-046-6 AC 13-8 a fee only on the other mint does not touch the quote`() {
        val math = FakeMath()
        // Input B (no fee) 1000 -> gross 2001 -> A fee 1% = ceil(20.01) = 21 -> 1980.
        assertEquals(big(1980), filled(pool(math, a = feeMint(100)).quote(TOKEN_B, big(1000))))
        assertEquals(listOf(big(1000) to false), math.calls)
    }

    @Test
    fun `Q-046-7 AC 13-8 net input of 0 gives Filled 0 and the math is not called`() {
        val math = FakeMath()
        // 100% fee on the input.
        assertEquals(big(0), filled(pool(math, a = feeMint(10_000)).quote(TOKEN_A, big(1000))))
        // 1 unit with a 1% fee: the fee rounds up to 1, so net is 0.
        assertEquals(big(0), filled(pool(math, a = feeMint(100)).quote(TOKEN_A, big(1))))
        assertTrue(math.calls.isEmpty(), "The math must not be called for a net input of 0: ${math.calls}")
    }

    @Test
    fun `Q-046-8 AC 13-8 net input of 1 goes to the math`() {
        val math = FakeMath()
        // Fee max 1: 1000 gives net 999. For 2 units with fee max 1, net is 1.
        assertEquals(big(2), filled(pool(math, a = feeMint(10_000, max = big(1))).quote(TOKEN_A, big(2))))
        assertEquals(listOf(big(1) to true), math.calls)
    }

    @Test
    fun `Q-046-9 AC 13-8 the maximum fee caps the fee on both sides`() {
        val math = FakeMath()
        // Input fee 50% capped at 5: net 995. Gross 1990. Output fee 50% capped at 7: 1983.
        val result = pool(math, a = feeMint(5000, max = big(5)), b = feeMint(5000, max = big(7))).quote(TOKEN_A, big(1000))
        assertEquals(big(1983), filled(result))
    }

    @Test
    fun `Q-046-10 AC 13-8 the epoch picks the older or the newer fee`() {
        val config =
            TransferFeeConfig(
                older = TransferFee(big(0), HUGE, 100),
                newer = TransferFee(big(50), HUGE, 1000),
            )
        val mint = MintData(6, config, null)
        // Epoch 49: older 1% -> net 990 -> out 1980. Epoch 50: newer 10% -> net 900 -> 1800.
        assertEquals(big(1980), filled(pool(FakeMath(), a = mint, epoch = 49).quote(TOKEN_A, big(1000))))
        assertEquals(big(1800), filled(pool(FakeMath(), a = mint, epoch = 50).quote(TOKEN_A, big(1000))))
        assertEquals(big(1800), filled(pool(FakeMath(), a = mint, epoch = 51).quote(TOKEN_A, big(1000))))
    }

    @Test
    fun `Q-046-11 AC 13-8 an output of 0 after the math gives Filled 0`() {
        // Math gives 0 for a small input (1 × 0 / 1).
        assertEquals(big(0), filled(pool(FakeMath(numerator = 0), b = feeMint(100)).quote(TOKEN_A, big(5))))
    }

    @Test
    fun `Q-046-12 AC 13-8 the output fee can take the whole gross output`() {
        assertEquals(big(0), filled(pool(FakeMath(), b = feeMint(10_000)).quote(TOKEN_A, big(1000))))
    }

    @Test
    fun `Q-046-13 5-2 not enough liquidity from the math is passed on`() {
        val math = FakeMath(limit = big(500))
        assertEquals(QuoteResult.Filled(big(1000)), pool(math).quote(TOKEN_A, big(500)))
        assertEquals(QuoteResult.NotEnoughLiquidity, pool(math).quote(TOKEN_A, big(501)))
        // The limit is on the net amount: a 10% input fee takes 550 down to 495.
        assertEquals(QuoteResult.Filled(big(990)), pool(math, a = feeMint(1000)).quote(TOKEN_A, big(550)))
    }

    @Test
    fun `Q-046-14 5-2 a null data time gives NotEnoughLiquidity and the math is not called`() {
        val math = FakeMath()
        val stale = pool(math, dataTime = null)
        assertNull(stale.dataTime)
        assertEquals(QuoteResult.NotEnoughLiquidity, stale.quote(TOKEN_A, big(1000)))
        assertEquals(QuoteResult.NotEnoughLiquidity, stale.quote(TOKEN_B, big(1000)))
        assertTrue(math.calls.isEmpty())
    }

    @Test
    fun `Q-046-15 5-2 the pool shows its id, dex, tokens and data time`() {
        val p: Pool = pool(FakeMath())
        assertEquals("solana", p.id.chain)
        assertEquals(POOL.toBase58(), p.id.address)
        assertEquals("Fake DEX", p.dex)
        assertEquals(TOKEN_A, p.tokenA)
        assertEquals(TOKEN_B, p.tokenB)
        assertEquals(TIME, p.dataTime)
    }

    @Test
    fun `Q-046-16 Technical quote is pure, the same inputs give the same output`() {
        val p = pool(FakeMath(), a = feeMint(137), b = feeMint(55))
        val first = p.quote(TOKEN_A, big(123_456_789))
        repeat(50) { assertEquals(first, p.quote(TOKEN_A, big(123_456_789))) }
        val back = p.quote(TOKEN_B, big(987_654))
        // A call in the other direction does not change the first one.
        assertEquals(first, p.quote(TOKEN_A, big(123_456_789)))
        assertEquals(back, p.quote(TOKEN_B, big(987_654)))
    }

    @Test
    fun `Q-046-17 Technical quote is safe from many threads`() {
        val p = pool(FakeMath(), a = feeMint(137), b = feeMint(55))
        val expectedA = p.quote(TOKEN_A, big(123_456_789))
        val expectedB = p.quote(TOKEN_B, big(987_654))
        val executor = Executors.newFixedThreadPool(16)
        try {
            val futures =
                (0 until 2000).map { i ->
                    executor.submit<Boolean> {
                        if (i % 2 == 0) {
                            p.quote(TOKEN_A, big(123_456_789)) == expectedA
                        } else {
                            p.quote(TOKEN_B, big(987_654)) == expectedB
                        }
                    }
                }
            assertTrue(futures.all { it.get(30, TimeUnit.SECONDS) })
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `Q-046-18 AC 13-8 amounts at the 64-bit limit are exact`() {
        // No overflow: the math is on BigInteger. 100% fee on both sides would give 0; use 0.01%.
        val p = pool(FakeMath(numerator = 1, denominator = 1), a = feeMint(1), b = feeMint(1))
        val net = HUGE - HUGE.multiply(big(1)).add(big(9999)).divide(big(10_000))
        val gross = net
        val expected = gross - gross.add(big(9999)).divide(big(10_000))
        assertEquals(expected, filled(p.quote(TOKEN_A, HUGE)))
    }

    // ---- The adapter contract (6.4) and the registry ----

    private class FakeStatic(
        override val address: Pubkey,
        override val mintA: Pubkey,
        override val mintB: Pubkey,
        override val vaultA: Pubkey,
        override val vaultB: Pubkey,
    ) : PoolStatic

    private class FakeAdapter(
        override val dexName: String = "Fake DEX",
        private val fail: Boolean = false,
    ) : DexAdapter {
        override val programId: Pubkey = SYSTEM
        override val discovery = PoolDiscovery(dataSize = 10, typeTag = null, sliceOffset = 0, sliceLength = 4)

        override fun decodePool(
            address: Pubkey,
            account: SolanaAccount,
        ): PoolStatic? = if (account.owner == programId) FakeStatic(address, MINT_A, MINT_B, SYSTEM, SYSTEM) else null

        override fun liveAccounts(
            static: PoolStatic,
            poolAccount: SolanaAccount,
            lastAccounts: Map<Pubkey, SolanaAccount?>,
        ): List<Pubkey> = listOf(static.vaultA, static.vaultB)

        override fun buildPool(
            static: PoolStatic,
            poolAccount: SolanaAccount,
            accounts: Map<Pubkey, SolanaAccount?>,
            context: BuildContext,
        ): BuildResult =
            if (fail || accounts.values.any { it == null }) {
                BuildResult.Failed("vault missing")
            } else {
                BuildResult.Built(
                    SolanaPool(
                        static.address,
                        dexName,
                        static.mintA,
                        static.mintB,
                        context.mintDataA,
                        context.mintDataB,
                        context.dataTime,
                        context.epoch,
                        FakeMath(),
                    ),
                )
            }

        override fun decodeKeys(
            address: Pubkey,
            slice: ByteArray,
        ): PoolKeys? = if (slice.size < 4) null else PoolKeys(address, dexName, MINT_A, MINT_B, SYSTEM, SYSTEM)

        override fun spotPrice(
            static: PoolStatic,
            poolAccount: SolanaAccount,
            vaultAmounts: Pair<BigInteger, BigInteger>,
        ): PriceFraction? =
            if (vaultAmounts.first.signum() == 0) null else PriceFraction(vaultAmounts.second, vaultAmounts.first)
    }

    @Test
    fun `Q-046-19 6-4 an adapter written outside the package builds a pool that quotes with the context fees`() {
        val adapter = FakeAdapter()
        val account = SolanaAccount(SYSTEM, ByteArray(10))
        val static = assertNotNull(adapter.decodePool(POOL, account))
        assertEquals(listOf(SYSTEM, SYSTEM), adapter.liveAccounts(static, account, emptyMap()))
        val context = BuildContext(100, TIME, TIME, feeMint(100), noFee())
        val result = adapter.buildPool(static, account, mapOf(SYSTEM to account), context)
        val built = (result as BuildResult.Built).pool
        assertEquals(TIME, built.dataTime)
        assertEquals(big(1980), filled(built.quote(TOKEN_A, big(1000))))
    }

    @Test
    fun `Q-046-20 6-4 a build failure carries a reason and no pool`() {
        val adapter = FakeAdapter()
        val account = SolanaAccount(SYSTEM, ByteArray(10))
        val static = assertNotNull(adapter.decodePool(POOL, account))
        val context = BuildContext(100, TIME, TIME, noFee(), noFee())
        val result = adapter.buildPool(static, account, mapOf(SYSTEM to null), context)
        assertEquals("vault missing", (result as BuildResult.Failed).reason)
    }

    @Test
    fun `Q-046-21 6-4 decodePool gives null for an account of another program, decodeKeys for a short slice`() {
        val adapter = FakeAdapter()
        assertEquals(null, adapter.decodePool(POOL, SolanaAccount(MINT_A, ByteArray(10))))
        assertEquals(null, adapter.decodeKeys(POOL, ByteArray(3)))
        assertNotNull(adapter.decodeKeys(POOL, ByteArray(4)))
        assertEquals(null, adapter.spotPrice(FakeStatic(POOL, MINT_A, MINT_B, SYSTEM, SYSTEM), SolanaAccount(SYSTEM, ByteArray(0)), big(0) to big(5)))
    }

    @Test
    fun `Q-046-22 6-4 the registry is one list of adapters with unique names and programs`() {
        val all = DexAdapters.of(Network.MAINNET)
        assertEquals(all.map { it.dexName }.toSet().size, all.size)
        assertEquals(all.map { it.programId }.toSet().size, all.size)
        assertTrue(all.all { it.dexName.isNotBlank() })
    }

    @Test
    fun `Q-046-23 AC 13-11 core has no Solana type or word in its main code`() {
        val core = File("../core/src/main")
        assertTrue(core.isDirectory, "Cannot find ${core.absolutePath}")
        val imports =
            core
                .walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .filter { Regex("import\\s+dexagg\\.solana").containsMatchIn(it.readText()) }
                .map { it.name }
                .toList()
        assertTrue(imports.isEmpty(), "core imports Solana code: $imports")
    }

    @Test
    fun `Q-046-24 AC 13-11 the build file of core uses no other project module`() {
        val build =
            File("../core/build.gradle.kts").readLines().filterNot { it.trim().startsWith("//") }.joinToString("\n")
        assertTrue(!Regex("project\\(").containsMatchIn(build), "core must not depend on a project module")
    }
}
