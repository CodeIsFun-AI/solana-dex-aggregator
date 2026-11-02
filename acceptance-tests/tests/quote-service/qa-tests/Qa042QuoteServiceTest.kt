package dexagg.core.quote.qa042

// QA acceptance tests for SOLANADEXA-42: quote service and its outcomes (architecture.md 5.7, SOLANADEXA-13 AC 6, 7, 9).
// Written by QA from the criteria. They use only the public API of `core`: QuoteService, QuoteOutcome, MarketStore,
// MarketSnapshot, Token, TokenId, Pool, ChainRules. The pool is QA's own, with whole-number output.
// The spec `acceptance-tests/tests/quote-service/solanadexa-42-quote-service.spec.ts` copies this file into a clean
// clone of the commit under test and runs it there. Every test name starts with its scenario ID.

import dexagg.core.market.ChainRules
import dexagg.core.market.MarketSnapshot
import dexagg.core.market.MarketStore
import dexagg.core.market.Pool
import dexagg.core.market.PoolId
import dexagg.core.market.QuoteResult
import dexagg.core.market.Token
import dexagg.core.market.TokenId
import dexagg.core.quote.QuoteOutcome
import dexagg.core.quote.QuoteService
import java.math.BigInteger
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

private val NOW: Instant = Instant.parse("2026-11-02T12:00:00Z")
private val LIMIT: Duration = Duration.ofSeconds(10)
private val MAX: BigInteger = BigInteger("18446744073709551615")
private val CLOCK: Clock = Clock.fixed(NOW, ZoneOffset.UTC)

private object QaRules : ChainRules {
    override val chain: String = "qachain"
    override val maxTokenAmount: BigInteger = MAX

    override fun looksLikeAddress(text: String): Boolean = text.length >= 3
}

private fun tok(name: String) = TokenId("qachain", name)

private class QaPool(
    address: String,
    override val tokenA: TokenId,
    override val tokenB: TokenId,
    private val mul: Long,
    ageMs: Long?,
    private val maxIn: BigInteger?,
) : Pool {
    override val id: PoolId = PoolId("qachain", address)
    override val dex: String = "QA DEX"
    override val dataTime: Instant? = ageMs?.let { NOW.minusMillis(it) }

    override fun quote(
        input: TokenId,
        amountIn: BigInteger,
    ): QuoteResult {
        if (maxIn != null && amountIn > maxIn) return QuoteResult.NotEnoughLiquidity
        return QuoteResult.Filled(amountIn.multiply(BigInteger.valueOf(mul)))
    }
}

private fun pool(
    address: String,
    a: String,
    b: String,
    mul: Long = 2,
    ageMs: Long? = 1000,
    maxIn: BigInteger? = null,
): Pool = QaPool(address, tok(a), tok(b), mul, ageMs, maxIn)

private fun service(
    pools: List<Pool>,
    extraTokens: List<String> = emptyList(),
    hopLimit: Int = 3,
): QuoteService {
    val tokens = HashMap<TokenId, Token>()
    for (p in pools) for (id in listOf(p.tokenA, p.tokenB)) tokens[id] = Token(id, id.address, 6)
    for (name in extraTokens) tokens[tok(name)] = Token(tok(name), name, 6)
    val store = MarketStore()
    store.publish(MarketSnapshot(pools, tokens))
    return QuoteService(hopLimit, LIMIT, QaRules, store, CLOCK)
}

private fun big(n: Long) = BigInteger.valueOf(n)

class Qa042QuoteServiceTest {
    // ---- AC 6: each outcome for its case ----

    @Test
    fun `Q-042-1 AC 6 found gives the best route and output`() {
        val s = service(listOf(pool("p1", "AAA", "BBB", 3)))
        val out = assertIs<QuoteOutcome.Found>(s.quote("AAA", "BBB", big(100)))
        assertEquals(big(300), out.route.amountOut)
        assertEquals(big(100), out.route.amountIn)
        assertEquals(1, out.route.hops.size)
    }

    @Test
    fun `Q-042-2 AC 6 amount zero gives AmountNotValid`() {
        val s = service(listOf(pool("p1", "AAA", "BBB")))
        assertEquals(QuoteOutcome.AmountNotValid, s.quote("AAA", "BBB", BigInteger.ZERO))
    }

    @Test
    fun `Q-042-3 AC 6 amount below zero gives AmountNotValid`() {
        val s = service(listOf(pool("p1", "AAA", "BBB")))
        assertEquals(QuoteOutcome.AmountNotValid, s.quote("AAA", "BBB", big(-1)))
        assertEquals(QuoteOutcome.AmountNotValid, s.quote("AAA", "BBB", MAX.negate()))
    }

    @Test
    fun `Q-042-4 AC 6 amount above max gives AmountNotValid`() {
        val s = service(listOf(pool("p1", "AAA", "BBB")))
        assertEquals(QuoteOutcome.AmountNotValid, s.quote("AAA", "BBB", MAX.add(BigInteger.ONE)))
        assertEquals(QuoteOutcome.AmountNotValid, s.quote("AAA", "BBB", MAX.multiply(big(1000))))
    }

    @Test
    fun `Q-042-5 AC 6 exactly max is allowed and amounts above 64 bits are exact`() {
        val s = service(listOf(pool("p1", "AAA", "BBB", 2)))
        val out = assertIs<QuoteOutcome.Found>(s.quote("AAA", "BBB", MAX))
        assertEquals(MAX, out.route.amountIn)
        assertEquals(MAX.multiply(big(2)), out.route.amountOut)
        // One below max is allowed too, and amount 1 is the smallest allowed amount.
        assertIs<QuoteOutcome.Found>(s.quote("AAA", "BBB", MAX.subtract(BigInteger.ONE)))
        assertIs<QuoteOutcome.Found>(s.quote("AAA", "BBB", BigInteger.ONE))
    }

    @Test
    fun `Q-042-6 AC 6 unknown input token gives TokenNotFound`() {
        val s = service(listOf(pool("p1", "AAA", "BBB")))
        assertEquals(QuoteOutcome.TokenNotFound, s.quote("ZZZ", "BBB", big(5)))
    }

    @Test
    fun `Q-042-7 AC 6 unknown output token gives TokenNotFound`() {
        val s = service(listOf(pool("p1", "AAA", "BBB")))
        assertEquals(QuoteOutcome.TokenNotFound, s.quote("AAA", "ZZZ", big(5)))
    }

    @Test
    fun `Q-042-8 AC 6 token address with other case is not found`() {
        val s = service(listOf(pool("p1", "AAA", "BBB")))
        assertEquals(QuoteOutcome.TokenNotFound, s.quote("aaa", "BBB", big(5)))
    }

    @Test
    fun `Q-042-9 AC 6 same known token gives SameToken`() {
        val s = service(listOf(pool("p1", "AAA", "BBB")))
        assertEquals(QuoteOutcome.SameToken, s.quote("AAA", "AAA", big(5)))
    }

    @Test
    fun `Q-042-10 AC 6 no path gives NoRouteFound`() {
        val s = service(listOf(pool("p1", "AAA", "BBB"), pool("p2", "CCC", "DDD")))
        assertEquals(QuoteOutcome.NoRouteFound, s.quote("AAA", "DDD", big(5)))
    }

    @Test
    fun `Q-042-11 AC 6 path longer than the hop limit gives NoRouteFound`() {
        val pools = listOf(pool("p1", "AAA", "BBB"), pool("p2", "BBB", "CCC"), pool("p3", "CCC", "DDD"))
        assertEquals(QuoteOutcome.NoRouteFound, service(pools, hopLimit = 2).quote("AAA", "DDD", big(5)))
        assertIs<QuoteOutcome.Found>(service(pools, hopLimit = 3).quote("AAA", "DDD", big(5)))
    }

    @Test
    fun `Q-042-12 AC 6 only old pools give DataTooOld, not NoRouteFound`() {
        val s = service(listOf(pool("p1", "AAA", "BBB", ageMs = 60_000)))
        assertEquals(QuoteOutcome.DataTooOld, s.quote("AAA", "BBB", big(5)))
    }

    @Test
    fun `Q-042-13 AC 6 pool with no data time gives DataTooOld`() {
        val s = service(listOf(pool("p1", "AAA", "BBB", ageMs = null)))
        assertEquals(QuoteOutcome.DataTooOld, s.quote("AAA", "BBB", big(5)))
    }

    @Test
    fun `Q-042-14 AC 6 pool age equal to the limit is fresh, one ms more is old`() {
        assertIs<QuoteOutcome.Found>(service(listOf(pool("p1", "AAA", "BBB", ageMs = 10_000))).quote("AAA", "BBB", big(5)))
        assertEquals(QuoteOutcome.DataTooOld, service(listOf(pool("p1", "AAA", "BBB", ageMs = 10_001))).quote("AAA", "BBB", big(5)))
    }

    @Test
    fun `Q-042-15 AC 6 an old pool on one hop gives DataTooOld`() {
        val pools = listOf(pool("p1", "AAA", "BBB"), pool("p2", "BBB", "CCC", ageMs = 60_000))
        assertEquals(QuoteOutcome.DataTooOld, service(pools).quote("AAA", "CCC", big(5)))
    }

    @Test
    fun `Q-042-16 AC 6 a fresh route is used even if an old pool gives more`() {
        val pools = listOf(pool("fresh", "AAA", "BBB", 2), pool("old", "AAA", "BBB", 9, ageMs = 60_000))
        val out = assertIs<QuoteOutcome.Found>(service(pools).quote("AAA", "BBB", big(10)))
        assertEquals(big(20), out.route.amountOut)
        assertEquals("fresh", out.route.hops[0].pool.id.address)
    }

    // ---- AC 9: not enough liquidity ----

    @Test
    fun `Q-042-17 AC 9 fresh pools that cannot take the amount give NotEnoughLiquidity`() {
        val s = service(listOf(pool("p1", "AAA", "BBB", maxIn = big(50))))
        assertEquals(QuoteOutcome.NotEnoughLiquidity, s.quote("AAA", "BBB", big(51)))
        assertIs<QuoteOutcome.Found>(s.quote("AAA", "BBB", big(50)))
    }

    @Test
    fun `Q-042-18 AC 9 a pool that cannot take the amount is never chosen`() {
        val pools = listOf(pool("big", "AAA", "BBB", 9, maxIn = big(50)), pool("small", "AAA", "BBB", 2))
        val out = assertIs<QuoteOutcome.Found>(service(pools).quote("AAA", "BBB", big(100)))
        assertEquals("small", out.route.hops[0].pool.id.address)
        assertEquals(big(200), out.route.amountOut)
    }

    @Test
    fun `Q-042-19 AC 9 not enough liquidity on the second hop`() {
        val pools = listOf(pool("p1", "AAA", "BBB", 2), pool("p2", "BBB", "CCC", 2, maxIn = big(100)))
        assertEquals(QuoteOutcome.NotEnoughLiquidity, service(pools).quote("AAA", "CCC", big(60)))
    }

    @Test
    fun `Q-042-20 AC 9 old pools do not hide the fresh liquidity failure`() {
        val pools = listOf(pool("fresh", "AAA", "BBB", maxIn = big(10)), pool("old", "AAA", "BBB", ageMs = 60_000))
        assertEquals(QuoteOutcome.NotEnoughLiquidity, service(pools).quote("AAA", "BBB", big(11)))
    }

    // ---- AC 6: order of the checks ----

    @Test
    fun `Q-042-21 AC 6 order same unknown token twice gives TokenNotFound, not SameToken`() {
        val s = service(listOf(pool("p1", "AAA", "BBB")))
        assertEquals(QuoteOutcome.TokenNotFound, s.quote("ZZZ", "ZZZ", big(5)))
    }

    @Test
    fun `Q-042-22 AC 6 order amount check comes before token checks`() {
        val s = service(listOf(pool("p1", "AAA", "BBB")))
        assertEquals(QuoteOutcome.AmountNotValid, s.quote("ZZZ", "YYY", BigInteger.ZERO))
        assertEquals(QuoteOutcome.AmountNotValid, s.quote("AAA", "AAA", BigInteger.ZERO))
        assertEquals(QuoteOutcome.AmountNotValid, s.quote("AAA", "AAA", MAX.add(BigInteger.ONE)))
    }

    @Test
    fun `Q-042-23 AC 6 order token check comes before SameToken for one unknown token`() {
        val s = service(listOf(pool("p1", "AAA", "BBB")))
        assertEquals(QuoteOutcome.TokenNotFound, s.quote("AAA", "ZZZ", big(5)))
        assertEquals(QuoteOutcome.TokenNotFound, s.quote("ZZZ", "AAA", big(5)))
    }

    @Test
    fun `Q-042-24 AC 6 order SameToken comes before route checks`() {
        // CCC is in the snapshot but has an old pool only; the same token is still SameToken.
        val s = service(listOf(pool("p1", "CCC", "DDD", ageMs = 60_000)))
        assertEquals(QuoteOutcome.SameToken, s.quote("CCC", "CCC", big(5)))
    }

    @Test
    fun `Q-042-25 AC 6 order NoRouteFound comes before DataTooOld`() {
        // Old pool AAA-BBB, and CCC-DDD with no link: no path at all.
        val s = service(listOf(pool("p1", "AAA", "BBB", ageMs = 60_000), pool("p2", "CCC", "DDD")))
        assertEquals(QuoteOutcome.NoRouteFound, s.quote("AAA", "DDD", big(5)))
    }

    @Test
    fun `Q-042-26 AC 6 order DataTooOld comes before NotEnoughLiquidity`() {
        // Two paths: one has no fresh pool on a hop, the other has fresh pools but no liquidity.
        val pools =
            listOf(
                pool("a1", "AAA", "MMM", ageMs = 60_000),
                pool("a2", "MMM", "BBB"),
                pool("b1", "AAA", "NNN", maxIn = big(1)),
                pool("b2", "NNN", "BBB"),
            )
        // Path via NNN has fresh pools that cannot take the amount, so this is NotEnoughLiquidity (a fresh path exists).
        assertEquals(QuoteOutcome.NotEnoughLiquidity, service(pools).quote("AAA", "BBB", big(5)))
        // Without the liquidity path, only the old-hop path remains: DataTooOld.
        val old = listOf(pool("a1", "AAA", "MMM", ageMs = 60_000), pool("a2", "MMM", "BBB"))
        assertEquals(QuoteOutcome.DataTooOld, service(old).quote("AAA", "BBB", big(5)))
    }

    @Test
    fun `Q-042-27 AC 6 all seven outcomes are different values`() {
        val route = (service(listOf(pool("p1", "AAA", "BBB"))).quote("AAA", "BBB", big(5)))
        val all =
            listOf(
                QuoteOutcome.AmountNotValid,
                QuoteOutcome.TokenNotFound,
                QuoteOutcome.SameToken,
                QuoteOutcome.NoRouteFound,
                QuoteOutcome.DataTooOld,
                QuoteOutcome.NotEnoughLiquidity,
                route,
            )
        assertEquals(7, all.map { it::class }.toSet().size)
    }

    // ---- AC 7: only exact input ----

    @Test
    fun `Q-042-28 AC 7 the service has one public quote function`() {
        val names =
            QuoteService::class.java.methods
                .filter { it.declaringClass == QuoteService::class.java }
                .map { it.name }
        assertEquals(listOf("quote"), names.distinct(), "public functions: $names")
        assertEquals(1, names.size, "public functions: $names")
    }

    // ---- other technical checks ----

    @Test
    fun `Q-042-29 the quote follows a new snapshot of the market store and the clock`() {
        val p = pool("p1", "AAA", "BBB", 2)
        val store = MarketStore()
        val moved = MutableClock(NOW)
        val s = QuoteService(3, LIMIT, QaRules, store, moved)
        assertEquals(QuoteOutcome.TokenNotFound, s.quote("AAA", "BBB", big(5)))
        store.publish(MarketSnapshot(listOf(p), mapOf(tok("AAA") to Token(tok("AAA"), "AAA", 6), tok("BBB") to Token(tok("BBB"), "BBB", 6))))
        assertIs<QuoteOutcome.Found>(s.quote("AAA", "BBB", big(5)))
        // Pool data time is NOW - 1 s. Move the clock so its age is 10 s (fresh) and then 10.001 s (old).
        moved.now = NOW.plusMillis(9_000)
        assertIs<QuoteOutcome.Found>(s.quote("AAA", "BBB", big(5)))
        moved.now = NOW.plusMillis(9_001)
        assertEquals(QuoteOutcome.DataTooOld, s.quote("AAA", "BBB", big(5)))
    }

    @Test
    fun `Q-042-30 data age of the route is within the limit and comes from the clock`() {
        val s = service(listOf(pool("p1", "AAA", "BBB", ageMs = 4_000), pool("p2", "BBB", "CCC", ageMs = 7_000)))
        val out = assertIs<QuoteOutcome.Found>(s.quote("AAA", "CCC", big(5)))
        assertEquals(Duration.ofMillis(7_000), out.route.dataAge)
        assertTrue(out.route.dataAge <= LIMIT)
    }
}

private class MutableClock(
    var now: Instant,
) : Clock() {
    override fun getZone() = ZoneOffset.UTC

    override fun withZone(zone: java.time.ZoneId?): Clock = this

    override fun instant(): Instant = now
}
