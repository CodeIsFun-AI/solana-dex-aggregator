package dexagg.solana.indexer.price

import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.pool.PoolKeys
import dexagg.solana.dex.pool.PriceFraction
import dexagg.solana.indexer.registry.PoolRegistry
import dexagg.solana.indexer.store.InMemoryIndexStore
import dexagg.solana.indexer.store.Saver
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.math.BigInteger
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Unit tests of the price book and its runner (SOLANADEXA-66, architecture.md 7.4). */
class PriceBookTest {
    private fun key(n: Long): Pubkey {
        val bytes = ByteArray(Pubkey.LENGTH)
        var v = (n + 1) * -0x61c8864680b583ebL
        for (i in 0 until 4) {
            v = (v xor (v ushr 29)) * -0x40a7b892e31b1a47L + i
            for (j in 0 until 8) bytes[i * 8 + j] = (v ushr (8 * j)).toByte()
        }
        return Pubkey.fromBytes(bytes)
    }

    private val usdc = key(1)
    private val usdt = key(2)
    private val sol = key(3)
    private val decimals = mapOf(usdc to 6, usdt to 6, sol to 9)
    private val registry = PoolRegistry()
    private var next = 1000L

    private fun units(
        whole: Long,
        dec: Int,
    ): BigInteger = BigInteger.valueOf(whole).multiply(BigInteger.TEN.pow(dec))

    /** Adds a pool; amounts are in whole tokens; spot is given in smallest units (B per A) as a fraction. */
    private fun pool(
        mintA: Pubkey,
        mintB: Pubkey,
        wholeA: Long?,
        wholeB: Long?,
        decA: Int,
        decB: Int,
        spot: PriceFraction? = null,
    ): Pubkey {
        val n = next++
        val address = key(n)
        registry.add(PoolKeys(address, "Raydium AMM v4", mintA, mintB, key(n + 100_000), key(n + 200_000)))
        registry.setAmounts(address, wholeA?.let { units(it, decA) }, wholeB?.let { units(it, decB) }, Instant.EPOCH)
        if (spot != null) registry.setSpotPrice(address, spot)
        return address
    }

    /** Constant-product spot price of a pool with these whole reserves. */
    private fun cpSpot(
        wholeA: Long,
        decA: Int,
        wholeB: Long,
        decB: Int,
    ) = PriceFraction(units(wholeB, decB), units(wholeA, decA))

    private fun book(
        limit: Int = 10_000,
        extra: Map<Pubkey, Int> = emptyMap(),
    ) = PriceBook(registry, setOf(usdc, usdt), BigDecimal(limit), { (decimals + extra)[it] }, collectLiquidity = true)

    @Test
    fun `F-11 AC 7 a pool with no priced token has liquidity 0 and the 7_4 example gives 3827_20`() {
        val token = key(50)
        // SOL = 95.68 USD from a constant-product pool with USDC.
        pool(sol, usdc, 20_000, 1_913_600, 9, 6, cpSpot(20_000, 9, 1_913_600, 6))
        val example = pool(sol, token, 40, 2_000_000, 9, 6)
        val noPrice = pool(key(60), key(61), 5_000_000, 5_000_000, 6, 6)
        val result = book(extra = mapOf(token to 6, key(60) to 6, key(61) to 6)).compute()
        assertEquals(0, BigDecimal("95.68").compareTo(result.prices.getValue(sol)))
        assertEquals(0, BigDecimal("3827.20").compareTo(result.liquidity.getValue(example)))
        assertNull(result.liquidity[noPrice])
        assertFalse(example in result.joined)
        assertFalse(noPrice in result.joined)
    }

    @Test
    fun `F-11 AC 2 only a pool above the limit is indexed`() {
        val above = pool(usdc, key(70), 10_001, 5, 6, 6)
        val at = pool(usdc, key(71), 10_000, 5, 6, 6)
        val below = pool(usdc, key(72), 9_999, 5, 6, 6)
        val result = book().compute()
        assertEquals(listOf(above), result.joined)
        assertFalse(at in result.joined)
        assertFalse(below in result.joined)
        assertEquals(1, result.indexedCount)
    }

    @Test
    fun `a pool that crosses the limit joins and then leaves`() {
        val p = pool(usdc, key(70), 20_000, 5, 6, 6)
        assertEquals(listOf(p), book().compute().joined)
        registry.setIndexed(p, true)
        assertTrue(book().compute().joined.isEmpty())
        registry.setAmounts(p, units(9_000, 6), units(5, 6), Instant.EPOCH)
        val result = book().compute()
        assertEquals(listOf(p), result.left)
        assertEquals(0, result.indexedCount)
    }

    @Test
    fun `a concentrated spot price with other decimals gives the price in both directions`() {
        // 1 smallest SOL = 0.0001 smallest USDC would be 100 USD per SOL: 0.0001 * 1e9 / 1e6 = 0.1 ... use 0.1 => 100 USD.
        val spot = PriceFraction(BigInteger.ONE, BigInteger.TEN) // 0.1 smallest USDC per smallest SOL
        pool(sol, usdc, 100, 20_000, 9, 6, spot)
        val tokenX = key(80) // other = A (USDC as A), target = B
        pool(usdc, tokenX, 20_000, 1, 6, 4, PriceFraction(BigInteger.valueOf(5), BigInteger.valueOf(2)))
        val result = book(extra = mapOf(tokenX to 4)).compute()
        assertEquals(0, BigDecimal(100).compareTo(result.prices.getValue(sol)))
        // 1 smallest USDC = 2.5 smallest X; 1 whole X = 1e4 smallest X = 4000 smallest USDC = 0.004 USDC.
        assertEquals(0, BigDecimal("0.004").compareTo(result.prices.getValue(tokenX)))
    }

    @Test
    fun `a token priced in round 2 keeps that price in round 3`() {
        val s = key(90) // round 1 via USDC
        val u = key(91) // round 2 via S
        val t = key(92) // round 2 via S, and also reachable through U
        pool(usdc, s, 5_000, 5_000, 6, 6, cpSpot(5_000, 6, 5_000, 6)) // S = 1
        pool(s, u, 5_000, 2_500, 6, 6, cpSpot(5_000, 6, 2_500, 6)) // U = 2 = 0.5
        pool(s, t, 2_000, 4_000, 6, 6, cpSpot(2_000, 6, 4_000, 6)) // T = 0.5 (round 2, S vault worth 2,000)
        pool(u, t, 100_000, 10_000, 6, 6, cpSpot(100_000, 6, 10_000, 6))
        val v = key(93)
        pool(u, v, 10_000, 20_000, 6, 6, cpSpot(10_000, 6, 20_000, 6)) // V only via U: round 3, price 1 (U = 2, 2 V per U)
        val w = key(94)
        pool(v, w, 10_000, 10_000, 6, 6, cpSpot(10_000, 6, 10_000, 6)) // W would be round 4: no price
        val all = mapOf(s to 6, u to 6, t to 6, v to 6, w to 6)
        val result = book(extra = all).compute()
        assertEquals(0, BigDecimal("0.5").compareTo(result.prices.getValue(t)))
        assertEquals(0, BigDecimal(1).compareTo(result.prices.getValue(v)))
        assertNull(result.prices[w])
    }

    @Test
    fun `a source pool below 1000 USD is not used and the deepest source wins`() {
        val x = key(95)
        val y = key(96)
        pool(usdc, x, 999, 1_000, 6, 6, cpSpot(999, 6, 1_000, 6)) // other vault worth 999: not used
        pool(usdc, y, 1_000, 500, 6, 6, cpSpot(1_000, 6, 500, 6)) // worth 1,000: used, Y = 2
        pool(usdt, y, 5_000, 1_000, 6, 6, cpSpot(5_000, 6, 1_000, 6)) // deeper: Y = 5
        val result = book(extra = mapOf(x to 6, y to 6)).compute()
        assertNull(result.prices[x])
        assertEquals(0, BigDecimal(5).compareTo(result.prices.getValue(y)))
    }

    @Test
    fun `7_5 only a pool with no spot price yet is a source candidate of a price round`() {
        val tokenWithSpot = key(120)
        val tokenWithoutSpot = key(121)
        // A pool with a spot price and a deep USDC vault: it prices its token at once and is no candidate.
        val hasSpot = pool(usdc, tokenWithSpot, 5_000, 5_000, 6, 6, cpSpot(5_000, 6, 5_000, 6))
        // A pool with no spot price yet and a USDC vault worth 5,000 USD: it is a candidate.
        val noSpot = pool(usdc, tokenWithoutSpot, 5_000, 5_000, 6, 6)
        val result = book(extra = mapOf(tokenWithSpot to 6, tokenWithoutSpot to 6)).compute()

        assertNotNull(result.prices[tokenWithSpot], "the pool with a spot price priced its token in this round")
        assertFalse(hasSpot in result.sourceCandidates, "a pool with a spot price is no source candidate")
        assertTrue(noSpot in result.sourceCandidates, "a pool without a spot price is a source candidate")
    }

    @Test
    fun `7_5 a source candidate below 1000 USD is not named`() {
        val token = key(122)
        val shallow = pool(usdc, token, 999, 5_000, 6, 6)
        val result = book(extra = mapOf(token to 6)).compute()
        assertFalse(shallow in result.sourceCandidates)
    }

    @Test
    fun `a token without known decimals is reported and not priced`() {
        val x = key(97)
        pool(usdc, x, 5_000, 5_000, 6, 6, cpSpot(5_000, 6, 5_000, 6))
        val result = book().compute()
        assertNull(result.prices[x])
        assertEquals(setOf(x), result.missingDecimals)
    }

    @Test
    fun `runner notes the changes to the saver, tells the listener, and uses the clock`() {
        val p = pool(usdc, key(70), 20_000, 5, 6, 6)
        val store = InMemoryIndexStore()
        val clock = Clock.fixed(Instant.parse("2026-11-03T10:00:00Z"), ZoneOffset.UTC)
        val saver = Saver(registry, store, clock)
        saver.noteNewPools(listOf(p))
        var told: Pair<List<Pubkey>, List<Pubkey>>? = null
        val runner =
            PriceRunner(
                registry,
                saver,
                clock,
                setOf(usdc, usdt),
                BigDecimal(10_000),
                Duration.ofSeconds(60),
                { decimals[it] },
                { joined, left -> told = joined to left },
            )
        assertNull(runner.lastRunAt)
        val result = runner.runOnce()
        assertEquals(listOf(p), result.joined)
        assertEquals(listOf(p) to emptyList(), told)
        assertTrue(registry.get(p)!!.indexed)
        assertTrue(saver.flush())
        val saved = mutableListOf<dexagg.solana.indexer.store.StoredPool>()
        store.loadPools { saved.add(it) }
        assertTrue(saved.single { it.address == p }.indexed)
        assertEquals(clock.instant(), runner.lastRunAt)
        // Second run: no change, no call.
        told = null
        assertTrue(runner.runOnce().joined.isEmpty())
        assertNull(told)
    }

    @Test
    fun `computing 1_5 million pools takes less than 5 seconds`() {
        val tokenCount = 200_000L
        for (i in 0 until 1_500_000L) {
            val a = key(10_000_000 + i % tokenCount)
            val b = key(10_000_000 + (i * 7 + 3) % tokenCount)
            val address = key(20_000_000 + i)
            registry.add(PoolKeys(address, "Raydium AMM v4", a, b, key(i), key(i + 1)))
            registry.setAmounts(address, BigInteger.valueOf(i * 1000 + 1), BigInteger.valueOf(i + 5), Instant.EPOCH)
            if (i % 3 == 0L) registry.setSpotPrice(address, PriceFraction(BigInteger.valueOf(i + 1), BigInteger.valueOf(1000)))
        }
        for (i in 0 until 50L) {
            pool(usdc, key(10_000_000 + i), 50_000, 50_000, 6, 6, cpSpot(50_000, 6, 50_000, 6))
        }
        val allDecimals = HashMap<Pubkey, Int>(decimals)
        val lookup = MintDecimals { allDecimals[it] ?: 6 }
        val book = PriceBook(registry, setOf(usdc, usdt), BigDecimal(10_000), lookup)
        val start = System.nanoTime()
        val result = book.compute()
        val seconds = (System.nanoTime() - start) / 1e9
        assertTrue(seconds < 5.0, "took $seconds s")
        assertTrue(result.prices.size > 50)
    }
}
