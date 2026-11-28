package dexagg.solana.dex.pool

import dexagg.core.market.QuoteResult
import dexagg.solana.dex.keys.Network
import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.token.MintData
import dexagg.solana.dex.token.TransferFee
import dexagg.solana.dex.token.TransferFeeConfig
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.math.BigInteger
import java.time.Instant
import java.util.concurrent.Executors
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SolanaPoolTest {
    private fun key(seed: Int) = Pubkey.fromBytes(ByteArray(32) { seed.toByte() })

    private fun big(value: Long) = BigInteger.valueOf(value)

    private val noFee = MintData(6, null, null)

    private fun feeMint(
        bps: Int,
        max: Long = 1_000_000,
    ): MintData {
        val fee = TransferFee(BigInteger.ZERO, big(max), bps)
        return MintData(6, TransferFeeConfig(fee, fee), null)
    }

    /** Fake math: gross out = net in * 2 for A to B, net in / 2 for B to A; refuses above a limit. Records its inputs. */
    private class FakeMath(
        private val limit: BigInteger = BigInteger.TEN.pow(30),
    ) : DexMath {
        val seen = java.util.concurrent.CopyOnWriteArrayList<BigInteger>()

        override fun swap(
            netAmountIn: BigInteger,
            aToB: Boolean,
        ): DexMathResult {
            seen.add(netAmountIn)
            if (netAmountIn > limit) return DexMathResult.NotEnoughLiquidity
            return DexMathResult.Gross(if (aToB) netAmountIn * BigInteger.TWO else netAmountIn / BigInteger.TWO)
        }
    }

    private fun pool(
        mintDataA: MintData,
        mintDataB: MintData,
        math: DexMath = FakeMath(),
        dataTime: Instant? = Instant.parse("2026-01-01T00:00:00Z"),
        epoch: Long = 10,
    ) = SolanaPool(key(1), "Fake DEX", key(2), key(3), mintDataA, mintDataB, dataTime, epoch, math)

    @Test
    fun `pool shows its id, dex, and tokens`() {
        val p = pool(noFee, noFee)
        assertEquals("solana", p.id.chain)
        assertEquals(key(1).toBase58(), p.id.address)
        assertEquals("Fake DEX", p.dex)
        assertEquals(key(2).toBase58(), p.tokenA.address)
        assertEquals(key(3).toBase58(), p.tokenB.address)
    }

    @Test
    fun `F-13 AC 8 no transfer fee gives the DEX math output`() {
        val p = pool(noFee, noFee)
        assertEquals(QuoteResult.Filled(big(2_000)), p.quote(p.tokenA, big(1_000)))
        assertEquals(QuoteResult.Filled(big(500)), p.quote(p.tokenB, big(1_000)))
    }

    @Test
    fun `F-13 AC 8 fee on the input is taken before the DEX math`() {
        val math = FakeMath()
        val p = pool(feeMint(100), noFee, math) // 1 percent
        // fee = ceil(10,000 * 100 / 10,000) = 100; net 9,900; gross 19,800.
        assertEquals(QuoteResult.Filled(big(19_800)), p.quote(p.tokenA, big(10_000)))
        assertEquals(listOf(big(9_900)), math.seen)
    }

    @Test
    fun `F-13 AC 8 fee on the output is taken after the DEX math`() {
        val p = pool(noFee, feeMint(100))
        // gross 20,000; fee 200.
        assertEquals(QuoteResult.Filled(big(19_800)), p.quote(p.tokenA, big(10_000)))
    }

    @Test
    fun `F-13 AC 8 fees on both mints`() {
        val math = FakeMath()
        val p = pool(feeMint(100), feeMint(50), math)
        // in fee 100 -> net 9,900; gross 19,800; out fee ceil(19,800 * 50 / 10,000) = 99 -> 19,701.
        assertEquals(QuoteResult.Filled(big(19_701)), p.quote(p.tokenA, big(10_000)))
        // B to A: in mint is B (50 bps): fee 50 -> net 9,950; gross 4,975; out mint A (100 bps): fee 50 -> 4,925.
        assertEquals(QuoteResult.Filled(big(4_925)), p.quote(p.tokenB, big(10_000)))
    }

    @Test
    fun `fee uses the epoch of the pool`() {
        val older = TransferFee(BigInteger.ZERO, big(1_000_000), 0)
        val newer = TransferFee(big(20), big(1_000_000), 1_000)
        val mint = MintData(6, TransferFeeConfig(older, newer), null)
        val before = pool(mint, noFee, epoch = 19)
        val after = pool(mint, noFee, epoch = 20)
        assertEquals(QuoteResult.Filled(big(2_000)), before.quote(before.tokenA, big(1_000)))
        assertEquals(QuoteResult.Filled(big(1_800)), after.quote(after.tokenA, big(1_000)))
    }

    @Test
    fun `F-13 AC 8 net input of 0 gives Filled 0 and the math is not called`() {
        val math = FakeMath()
        val p = pool(feeMint(10_000), noFee, math) // 100 percent fee
        assertEquals(QuoteResult.Filled(BigInteger.ZERO), p.quote(p.tokenA, big(500)))
        assertTrue(math.seen.isEmpty())
    }

    @Test
    fun `output fee can leave 0`() {
        val p = pool(noFee, feeMint(10_000))
        assertEquals(QuoteResult.Filled(BigInteger.ZERO), p.quote(p.tokenA, big(500)))
    }

    @Test
    fun `not enough liquidity from the math is passed on`() {
        val p = pool(feeMint(100), noFee, FakeMath(limit = big(100)))
        assertEquals(QuoteResult.NotEnoughLiquidity, p.quote(p.tokenA, big(10_000)))
    }

    @Test
    fun `null data time gives NotEnoughLiquidity`() {
        val math = FakeMath()
        val p = pool(noFee, noFee, math, dataTime = null)
        assertEquals(QuoteResult.NotEnoughLiquidity, p.quote(p.tokenA, big(1_000)))
        assertTrue(math.seen.isEmpty())
    }

    @Test
    fun `wrong input token and non-positive amount are refused`() {
        val p = pool(noFee, noFee)
        assertThrows<IllegalArgumentException> { p.quote(dexagg.core.market.TokenId("solana", "other"), big(1)) }
        assertThrows<IllegalArgumentException> { p.quote(p.tokenA, BigInteger.ZERO) }
    }

    @Test
    fun `quote is pure and safe from many threads`() {
        val p = pool(feeMint(100), feeMint(50))
        val expected = p.quote(p.tokenA, big(10_000))
        assertEquals(p.quote(p.tokenA, big(10_000)), expected)
        val executor = Executors.newFixedThreadPool(8)
        try {
            val results = (1..400).map { executor.submit<QuoteResult> { p.quote(p.tokenA, big(10_000)) } }.map { it.get() }
            assertTrue(results.all { it == expected })
        } finally {
            executor.shutdown()
        }
    }

    @Test
    fun `registry lists adapters with unique names`() {
        val all = DexAdapters.of(Network.MAINNET)
        assertEquals(
            all.size,
            all
                .map { it.dexName }
                .toSet()
                .size,
        )
    }
}
