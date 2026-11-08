package dexagg.core.quote

import dexagg.core.market.ChainRules
import dexagg.core.market.MarketSnapshot
import dexagg.core.market.MarketStore
import dexagg.core.market.Pool
import dexagg.core.search.NOW
import dexagg.core.search.cp
import dexagg.core.search.snapshotOf
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.math.BigInteger
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

class QuoteServiceTest {
    private val maxAmount = BigInteger("18446744073709551615")

    private val rules =
        object : ChainRules {
            override val chain = "test"
            override val maxTokenAmount: BigInteger = maxAmount

            override fun looksLikeAddress(text: String) = false
        }

    private fun service(
        pools: List<Pool>,
        hopLimit: Int = 3,
    ): QuoteService {
        val store = MarketStore()
        store.publish(if (pools.isEmpty()) MarketSnapshot.EMPTY else snapshotOf(pools))
        return QuoteService(hopLimit, Duration.ofSeconds(10), rules, store, Clock.fixed(NOW, ZoneOffset.UTC))
    }

    private val direct = listOf(cp("p1", "a", "b", 1_000_000, 1_000_000))

    private fun QuoteService.q(
        from: String,
        to: String,
        amount: Long,
    ) = quote(from, to, BigInteger.valueOf(amount))

    @Test
    fun `SOLANADEXA-13 AC 6 amount 0 and below 0 give AmountNotValid`() {
        assertEquals(QuoteOutcome.AmountNotValid, service(direct).q("a", "b", 0))
        assertEquals(QuoteOutcome.AmountNotValid, service(direct).q("a", "b", -5))
    }

    @Test
    fun `SOLANADEXA-13 AC 6 amount above max gives AmountNotValid and exactly max is allowed`() {
        assertEquals(QuoteOutcome.AmountNotValid, service(direct).quote("a", "b", maxAmount.add(BigInteger.ONE)))
        val atMax = service(direct).quote("a", "b", maxAmount)
        assertTrue(atMax !is QuoteOutcome.AmountNotValid, "max amount must pass check 1, got $atMax")
    }

    @Test
    fun `SOLANADEXA-13 AC 6 unknown token gives TokenNotFound`() {
        assertEquals(QuoteOutcome.TokenNotFound, service(direct).q("a", "zzz", 100))
        assertEquals(QuoteOutcome.TokenNotFound, service(direct).q("zzz", "b", 100))
        assertEquals(QuoteOutcome.TokenNotFound, service(emptyList()).q("a", "b", 100))
    }

    @Test
    fun `SOLANADEXA-13 AC 6 same token gives SameToken`() {
        assertEquals(QuoteOutcome.SameToken, service(direct).q("a", "a", 100))
    }

    @Test
    fun `SOLANADEXA-13 AC 6 order - same unknown token twice gives TokenNotFound not SameToken`() {
        assertEquals(QuoteOutcome.TokenNotFound, service(direct).q("zzz", "zzz", 100))
    }

    @Test
    fun `SOLANADEXA-13 AC 6 order - amount 0 wins over unknown and same token`() {
        assertEquals(QuoteOutcome.AmountNotValid, service(direct).q("zzz", "zzz", 0))
        assertEquals(QuoteOutcome.AmountNotValid, service(direct).q("a", "a", 0))
    }

    @Test
    fun `SOLANADEXA-13 AC 6 no path gives NoRouteFound`() {
        val pools = listOf(cp("p1", "a", "b", 1_000, 1_000), cp("p2", "c", "d", 1_000, 1_000))
        assertEquals(QuoteOutcome.NoRouteFound, service(pools).q("a", "d", 10))
    }

    @Test
    fun `SOLANADEXA-13 AC 6 path longer than the hop limit gives NoRouteFound`() {
        val pools = listOf(cp("p1", "a", "b", 1_000, 1_000), cp("p2", "b", "c", 1_000, 1_000))
        assertEquals(QuoteOutcome.NoRouteFound, service(pools, hopLimit = 1).q("a", "c", 10))
    }

    @Test
    fun `SOLANADEXA-13 AC 6 old pool counts for NoRouteFound check so only old pools give DataTooOld`() {
        val old = listOf(cp("p1", "a", "b", 1_000, 1_000, ageSeconds = 60))
        assertEquals(QuoteOutcome.DataTooOld, service(old).q("a", "b", 10))
        val noTime = listOf(cp("p1", "a", "b", 1_000, 1_000, ageSeconds = null))
        assertEquals(QuoteOutcome.DataTooOld, service(noTime).q("a", "b", 10))
    }

    @Test
    fun `SOLANADEXA-13 AC 9 fresh pools that cannot take the amount give NotEnoughLiquidity`() {
        val pools = listOf(cp("p1", "a", "b", 1_000, 1_000, maxAmountIn = 50))
        assertEquals(QuoteOutcome.NotEnoughLiquidity, service(pools).q("a", "b", 100))
    }

    @Test
    fun `SOLANADEXA-13 AC 6 found gives the route`() {
        val outcome = service(direct).q("a", "b", 1_000)
        val route = (outcome as QuoteOutcome.Found).route
        assertEquals(1, route.hops.size)
        assertEquals(BigInteger.valueOf(1_000), route.amountIn)
        assertEquals(Duration.ofSeconds(1), route.dataAge)
    }

    @Test
    fun `ADR-020 Found holds the snapshot the quote read even when another one is current before quote returns`() {
        val store = MarketStore()
        val first = snapshotOf(direct)
        val later = MarketSnapshot.EMPTY
        store.publish(first)
        // The store is read first; this clock publishes the later snapshot when the route search asks for the time.
        val clock =
            object : Clock() {
                override fun getZone(): ZoneId = ZoneOffset.UTC

                override fun withZone(zone: ZoneId): Clock = this

                override fun instant(): Instant {
                    store.publish(later)
                    return NOW
                }
            }
        val outcome = QuoteService(3, Duration.ofSeconds(10), rules, store, clock).quote("a", "b", BigInteger.valueOf(1_000))
        assertSame(first, (outcome as QuoteOutcome.Found).snapshot)
        assertSame(later, store.current())
    }

    @Test
    fun `SOLANADEXA-13 AC 7 the service has only one quote function with an exact input`() {
        val names =
            QuoteService::class.java.declaredMethods
                .filter { it.name.startsWith("quote") }
                .map { it.name }
        assertEquals(listOf("quote"), names)
    }
}
