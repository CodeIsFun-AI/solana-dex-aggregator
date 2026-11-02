package dexagg.solana.dex.qa035

// QA acceptance tests for SOLANADEXA-35: the constant-product test helper pool of `core`, used from the
// tests of another module (`solana-dex`) through Gradle test fixtures, as the task's "What to Build" says.
// The spec copies this file into a clean clone and adds
// `testImplementation(testFixtures(project(":core")))` to `solana-dex`, as another task would.

import dexagg.core.market.ConstantProductTestPool
import dexagg.core.market.MarketSnapshot
import dexagg.core.market.PoolId
import dexagg.core.market.QuoteResult
import dexagg.core.market.Token
import dexagg.core.market.TokenId
import java.math.BigInteger
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals

class Qa035TestPoolFixtureTest {
    private val a = TokenId("qachain", "a")
    private val b = TokenId("qachain", "b")
    private val t0 = Instant.parse("2026-11-02T10:00:00Z")

    private fun pool(
        feeBps: Int,
        dataTime: Instant? = t0,
        maxAmountIn: BigInteger? = null,
    ) = ConstantProductTestPool(
        id = PoolId("qachain", "pool"),
        tokenA = a,
        tokenB = b,
        reserveA = BigInteger.valueOf(1_000_000),
        reserveB = BigInteger.valueOf(2_000_000),
        feeBps = feeBps,
        dataTime = dataTime,
        maxAmountIn = maxAmountIn,
    )

    private fun amount(value: Long) = BigInteger.valueOf(value)

    @Test
    fun `Q-035-18 the test pool from core gives constant-product output with a fee in basis points`() {
        // 10,000 in, fee 30 bps: 9,970 counts; out = 2,000,000 * 9,970 / 1,009,970 = 19,743 (rounded down)
        assertEquals(QuoteResult.Filled(amount(19_743)), pool(30).quote(a, amount(10_000)))
        // the other way: out = 1,000,000 * 9,970 / 2,009,970 = 4,960
        assertEquals(QuoteResult.Filled(amount(4_960)), pool(30).quote(b, amount(10_000)))
        // no fee: out = 2,000,000 * 10,000 / 1,010,000 = 19,801
        assertEquals(QuoteResult.Filled(amount(19_801)), pool(0).quote(a, amount(10_000)))
    }

    @Test
    fun `Q-035-19 the test pool takes the largest input and refuses 1 more`() {
        val limited = pool(30, maxAmountIn = amount(10_000))
        assertEquals(QuoteResult.Filled(amount(19_743)), limited.quote(a, amount(10_000)))
        assertEquals(QuoteResult.NotEnoughLiquidity, limited.quote(a, amount(10_001)))
    }

    @Test
    fun `Q-035-20 the test pool without dataTime gives NotEnoughLiquidity`() {
        assertEquals(QuoteResult.NotEnoughLiquidity, pool(30, dataTime = null).quote(a, amount(10_000)))
    }

    @Test
    fun `Q-035-21 the test pool goes into a market snapshot`() {
        val snapshot =
            MarketSnapshot(listOf(pool(30)), mapOf(a to Token(a, "A", 6), b to Token(b, "B", 9)))
        assertEquals(listOf("pool"), snapshot.poolsBetween(b, a).map { it.id.address })
    }
}
