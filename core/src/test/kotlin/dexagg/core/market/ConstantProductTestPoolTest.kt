package dexagg.core.market

import java.math.BigInteger
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals

class ConstantProductTestPoolTest {
    private val base =
        ConstantProductTestPool(
            id = PoolId("test", "cp"),
            tokenA = tokenId("a"),
            tokenB = tokenId("b"),
            reserveA = BigInteger.valueOf(1_000_000),
            reserveB = BigInteger.valueOf(2_000_000),
            feeBps = 30,
            dataTime = Instant.parse("2026-11-02T10:00:00Z"),
        )

    @Test
    fun `quote follows x times y equals k with the fee`() {
        // in after fee = 10,000 * 9,970 / 10,000 = 9,970; out = 2,000,000 * 9,970 / 1,009,970 = 19,743 (rounded down)
        assertEquals(QuoteResult.Filled(BigInteger.valueOf(19_743)), base.quote(tokenId("a"), BigInteger.valueOf(10_000)))
        // in after fee = 9,970; out = 1,000,000 * 9,970 / 2,009,970 = 4,960 (rounded down)
        assertEquals(QuoteResult.Filled(BigInteger.valueOf(4_960)), base.quote(tokenId("b"), BigInteger.valueOf(10_000)))
    }

    @Test
    fun `tiny input gives 0`() {
        assertEquals(QuoteResult.Filled(BigInteger.ZERO), base.quote(tokenId("a"), BigInteger.ONE))
    }

    @Test
    fun `no dataTime gives not enough liquidity`() {
        assertEquals(QuoteResult.NotEnoughLiquidity, base.copy(dataTime = null).quote(tokenId("a"), BigInteger.TEN))
    }

    @Test
    fun `input above the largest input gives not enough liquidity`() {
        val limited = base.copy(maxAmountIn = BigInteger.valueOf(500))
        assertEquals(QuoteResult.NotEnoughLiquidity, limited.quote(tokenId("a"), BigInteger.valueOf(501)))
        assertEquals(QuoteResult.Filled(BigInteger.valueOf(995)), limited.quote(tokenId("a"), BigInteger.valueOf(500)))
    }
}
