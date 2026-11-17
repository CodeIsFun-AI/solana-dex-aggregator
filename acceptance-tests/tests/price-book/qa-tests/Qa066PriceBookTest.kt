package dexagg.solana.indexer.qa066

import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.pool.PoolKeys
import dexagg.solana.dex.pool.PriceFraction
import dexagg.solana.indexer.price.IndexedSetListener
import dexagg.solana.indexer.price.MintDecimals
import dexagg.solana.indexer.price.PriceRunResult
import dexagg.solana.indexer.price.PriceRunner
import dexagg.solana.indexer.registry.PoolRegistry
import dexagg.solana.indexer.store.InMemoryIndexStore
import dexagg.solana.indexer.store.Saver
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.math.BigDecimal
import java.math.BigInteger
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** QA acceptance tests of SOLANADEXA-66. Scenario IDs Q-066-n are the first word of each test name. Everything goes through the public PriceRunner and PoolRegistry. */
class Qa066PriceBookTest {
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
    private val now = Instant.parse("2026-11-03T12:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private var next = 1000L
    private val runners = mutableListOf<PriceRunner>()
    private val savers = mutableListOf<Saver>()
    private var lastSaver: Saver? = null

    @AfterEach
    fun tearDown() {
        runners.forEach { it.close() }
        savers.forEach { it.close() }
    }

    private fun token() = key(next++)

    private fun usd(units: Long): BigInteger = BigInteger.valueOf(units).multiply(BigInteger.valueOf(1_000_000))

    /** Adds a pool; amounts are in smallest units; spot is price of one unit of A in units of B (null: no price source). */
    private fun PoolRegistry.pool(
        a: Pubkey,
        b: Pubkey,
        amountA: BigInteger?,
        amountB: BigInteger?,
        spot: PriceFraction? = null,
    ): Pubkey {
        val address = key(next++)
        add(PoolKeys(address, "Raydium AMM v4", a, b, key(next++), key(next++)))
        setAmounts(address, amountA, amountB, now)
        if (spot != null) setSpotPrice(address, spot)
        return address
    }

    private fun frac(
        n: Long,
        d: Long = 1,
    ) = PriceFraction(BigInteger.valueOf(n), BigInteger.valueOf(d))

    private fun runner(
        registry: PoolRegistry,
        limit: String,
        decimals: MintDecimals = MintDecimals { 6 },
        store: InMemoryIndexStore = InMemoryIndexStore(),
        listener: IndexedSetListener = IndexedSetListener.NONE,
        interval: Duration = Duration.ofSeconds(60),
    ): PriceRunner {
        // The runner notes the indexed flags to the saver now (architecture.md 7.10, ADR-019); the tests flush
        // before they read the store.
        val saver = Saver(registry, store, clock).also { savers += it }
        lastSaver = saver
        return PriceRunner(registry, saver, clock, setOf(usdc, usdt), BigDecimal(limit), interval, decimals, listener)
            .also { runners += it }
    }

    // Q-066-1: limit boundary, above / at / below.
    @Test
    fun `Q-066-1 F-11 AC 2 only a pool above the limit is indexed`() {
        val registry = PoolRegistry()
        val above = registry.pool(usdc, token(), BigInteger.valueOf(10_000_010_000L), null)
        val at = registry.pool(usdc, token(), BigInteger.valueOf(10_000_000_000L), null)
        val below = registry.pool(usdc, token(), BigInteger.valueOf(9_999_990_000L), null)
        val result = runner(registry, "10000").runOnce()
        assertEquals(listOf(above), result.joined)
        assertEquals(1, result.indexedCount)
        assertTrue(registry.get(above)!!.indexed)
        assertFalse(registry.get(at)!!.indexed)
        assertFalse(registry.get(below)!!.indexed)
    }

    // Q-066-2: crossing the limit and back; listener, registry flag, store flag, clock.
    @Test
    fun `Q-066-2 F-11 AC 2 a pool that crosses the limit joins and then leaves and the runner reports it`() {
        val registry = PoolRegistry()
        val store = InMemoryIndexStore()
        val told = CopyOnWriteArrayList<Pair<List<Pubkey>, List<Pubkey>>>()
        val pool = registry.pool(usdc, token(), usd(5_000), null)
        store.savePools(listOf(registry.get(pool)!!.toStored()))
        val runner = runner(registry, "10000", store = store, listener = { j, l -> told += j to l })
        assertEquals(emptyList(), runner.runOnce().joined)
        assertEquals(0, told.size)
        registry.setAmounts(pool, usd(20_000), null, now)
        val up = runner.runOnce()
        assertEquals(listOf(pool), up.joined)
        assertEquals(listOf(listOf(pool) to emptyList<Pubkey>()), told.toList())
        assertTrue(registry.get(pool)!!.indexed)
        assertTrue(savedIndexed(store, pool))
        assertEquals(emptyList(), runner.runOnce().joined, "no change: nobody joins twice")
        assertEquals(1, told.size)
        registry.setAmounts(pool, usd(5_000), null, now)
        val down = runner.runOnce()
        assertEquals(listOf(pool), down.left)
        assertEquals(0, down.indexedCount)
        assertFalse(registry.get(pool)!!.indexed)
        assertFalse(savedIndexed(store, pool))
        assertEquals(2, told.size)
        assertEquals(emptyList<Pubkey>() to listOf(pool), told[1])
        assertEquals(now, runner.lastRunAt)
    }

    private fun savedIndexed(
        store: InMemoryIndexStore,
        pool: Pubkey,
    ): Boolean {
        // The indexed flag is only noted; flush writes it before the store is read.
        lastSaver?.flush()
        var found = false
        store.loadPools { if (it.address == pool) found = it.indexed }
        return found
    }

    // Q-066-3: AC 7 example 3,827.20; exact boundary through the limit.
    @Test
    fun `Q-066-3 F-11 AC 7 the 7_4 example gives 3827_20 USD and is not indexed`() {
        val sol = token()
        val unknown = token()
        fun build(): Pair<PoolRegistry, Pubkey> {
            val registry = PoolRegistry()
            // 1 SOL = 95.68 USDC; SOL has 9 decimals, USDC 6: price of one lamport in USDC units = 95.68e6 / 1e9 = 9568/100000.
            registry.pool(sol, usdc, BigInteger.valueOf(1_000_000_000_000L), usd(95_680), frac(9568, 100_000))
            val example = registry.pool(sol, unknown, BigInteger.valueOf(40_000_000_000L), usd(2_000_000))
            return registry to example
        }
        val decimals = MintDecimals { if (it == sol) 9 else 6 }
        val (r1, e1) = build()
        runner(r1, "3827.20", decimals).runOnce()
        assertFalse(r1.get(e1)!!.indexed, "liquidity 3827.20 is not above a limit of 3827.20")
        val (r2, e2) = build()
        runner(r2, "3827.19", decimals).runOnce()
        assertTrue(r2.get(e2)!!.indexed, "liquidity is above 3827.19, so it is at least 3827.20")
        val (r3, e3) = build()
        runner(r3, "10000", decimals).runOnce()
        assertFalse(r3.get(e3)!!.indexed)
    }

    // Q-066-4: no priced token.
    @Test
    fun `Q-066-4 F-11 AC 7 a pool where no token has a price has liquidity 0 and is not indexed`() {
        val registry = PoolRegistry()
        val a = token()
        val b = token()
        val pool = registry.pool(a, b, usd(9_000_000), usd(9_000_000), frac(1))
        val result = runner(registry, "0").runOnce()
        assertFalse(registry.get(pool)!!.indexed)
        assertEquals(0, result.indexedCount)
        assertEquals(emptyList(), result.joined)
    }

    // Q-066-5: no price in the public surface.
    @Test
    fun `Q-066-5 F-11 AC 6 no public type of the price package gives a price`() {
        val forbidden = setOf(BigDecimal::class.java, PriceFraction::class.java, Double::class.javaPrimitiveType, Float::class.javaPrimitiveType, java.lang.Double::class.java, java.lang.Float::class.java)
        val types = listOf(PriceRunner::class.java, PriceRunResult::class.java, IndexedSetListener::class.java, IndexedSetListener.Companion::class.java)
        for (type in types) {
            val methods: List<Method> = type.methods.filter { Modifier.isPublic(it.modifiers) && it.declaringClass != Any::class.java }
            for (m in methods) {
                assertFalse(m.returnType in forbidden, "${type.simpleName}.${m.name} returns ${m.returnType}")
                m.parameterTypes.forEach { assertFalse(it in forbidden, "${type.simpleName}.${m.name} takes $it") }
                val generic = m.genericReturnType.toString() + m.genericParameterTypes.joinToString()
                assertFalse(generic.contains("BigDecimal") || generic.contains("PriceFraction"), "${type.simpleName}.${m.name}: $generic")
            }
        }
        // The result holds only pool addresses, counts, and token addresses.
        val result = PriceRunResult(emptyList(), emptyList(), 0, emptySet())
        assertNotNull(result)
    }

    // Q-066-6: a price from round 2 is kept in round 3.
    @Test
    fun `Q-066-6 Technical a token priced in round 2 keeps that price when a round 3 path exists`() {
        fun build(): Pair<PoolRegistry, Pubkey> {
            val registry = PoolRegistry()
            val a = token()
            val b = token()
            val z = token()
            val x = token()
            val unknown = token()
            registry.pool(a, usdc, usd(2_500), usd(5_000), frac(2)) // A = 2, round 1
            registry.pool(b, usdc, usd(1_000), usd(5_000), frac(3)) // B = 3, round 1
            registry.pool(x, a, usd(1), usd(2_000), frac(5)) // X = 10 via A (A vault worth 4,000), round 2
            registry.pool(x, b, usd(1), usd(1_000), frac(7)) // X = 21 via B (3,000), round 2, less deep
            registry.pool(z, a, usd(1), usd(1_000), frac(1)) // Z = 2, round 2
            registry.pool(x, z, usd(1), usd(1_000_000), frac(100)) // X = 200 via Z in round 3: must not be used
            val observer = registry.pool(x, unknown, usd(1_000), null)
            return registry to observer
        }
        val (r1, o1) = build()
        runner(r1, "9999.99").runOnce()
        assertTrue(r1.get(o1)!!.indexed, "X must be worth at least 10 USD")
        val (r2, o2) = build()
        runner(r2, "10000").runOnce()
        assertFalse(r2.get(o2)!!.indexed, "X must be worth exactly 10 USD (round 2), not 200 (round 3)")
    }

    // Q-066-7: source pool below 1,000 USD; exactly 1,000; the deepest wins.
    @Test
    fun `Q-066-7 Technical a source pool below 1000 USD is not used`() {
        fun liquidityIndexed(
            usdcUnits: Long,
            limit: String,
        ): Boolean {
            val registry = PoolRegistry()
            val x = token()
            registry.pool(x, usdc, usd(1), BigInteger.valueOf(usdcUnits), frac(4))
            val observer = registry.pool(x, token(), usd(1_000), null)
            runner(registry, limit).runOnce()
            return registry.get(observer)!!.indexed
        }
        assertFalse(liquidityIndexed(999_990_000L, "0"), "999.99 USD of USDC: not a source")
        assertTrue(liquidityIndexed(1_000_000_000L, "0"), "exactly 1,000 USD of USDC: a source")
    }

    @Test
    fun `Q-066-8 Technical the deepest source pool gives the price`() {
        fun build(): Pair<PoolRegistry, Pubkey> {
            val registry = PoolRegistry()
            val x = token()
            registry.pool(x, usdc, usd(1), usd(1_500), frac(4))
            registry.pool(x, usdt, usd(1), usd(3_000), frac(5))
            registry.pool(x, token(), usd(1), usd(9_999_999), frac(9)) // other token has no price: not a source
            return registry to registry.pool(x, token(), usd(1_000), null)
        }
        val (r1, o1) = build()
        runner(r1, "4999.99").runOnce()
        assertTrue(r1.get(o1)!!.indexed)
        val (r2, o2) = build()
        runner(r2, "5000").runOnce()
        assertFalse(r2.get(o2)!!.indexed, "X must be 5 USD, not 4")
    }

    // Q-066-9: decimals and concentrated style spot (B has more decimals than A, A is the token to price).
    @Test
    fun `Q-066-9 the price uses the decimals of both tokens in both pool directions`() {
        val decimals = HashMap<Pubkey, Int>()
        fun build(xIsA: Boolean): Pair<PoolRegistry, Pubkey> {
            val registry = PoolRegistry()
            val x = token()
            val unknown = token()
            decimals[x] = 9
            // 1 X = 0.5 USDC. One lamport of X = 0.5e6 / 1e9 = 1/2000 USDC unit.
            if (xIsA) {
                registry.pool(x, usdc, usd(1), usd(2_000), frac(1, 2000))
            } else {
                registry.pool(usdc, x, usd(2_000), usd(1), frac(2000))
            }
            return registry to registry.pool(x, unknown, BigInteger.valueOf(8_000_000_000_000L), null) // 8,000 X = 4,000 USD
        }
        val lookup = MintDecimals { decimals[it] ?: 6 }
        for (xIsA in listOf(true, false)) {
            val (r1, o1) = build(xIsA)
            runner(r1, "3999.99", lookup).runOnce()
            assertTrue(r1.get(o1)!!.indexed, "xIsA=$xIsA: 4,000 USD is above 3999.99")
            val (r2, o2) = build(xIsA)
            runner(r2, "4000", lookup).runOnce()
            assertFalse(r2.get(o2)!!.indexed, "xIsA=$xIsA: 4,000 USD is not above 4000")
        }
    }

    // Q-066-10: unknown decimals do not crash and are reported.
    @Test
    fun `Q-066-10 unknown decimals give no price and no crash and are reported`() {
        val registry = PoolRegistry()
        val x = token()
        registry.pool(x, usdc, usd(1), usd(5_000), frac(4))
        val observer = registry.pool(x, token(), usd(1_000), null)
        val result = runner(registry, "0", MintDecimals { if (it == usdc) 6 else null }).runOnce()
        assertFalse(registry.get(observer)!!.indexed)
        assertTrue(x in result.missingDecimals)
    }

    // Q-066-11: 1.5 million pools.
    @Test
    fun `Q-066-11 Technical computing 1_5 million made-up pools takes less than 5 seconds`() {
        val registry = PoolRegistry()
        val tokenCount = 200_000L
        for (i in 0 until 1_500_000L) {
            val a = key(10_000_000 + i % tokenCount)
            val b = key(10_000_000 + (i * 7 + 3) % tokenCount)
            val address = key(20_000_000 + i)
            registry.add(PoolKeys(address, "Raydium AMM v4", a, b, key(i), key(i + 1)))
            registry.setAmounts(address, BigInteger.valueOf(i * 1000 + 1), BigInteger.valueOf(i + 5), now)
            if (i % 3 == 0L) registry.setSpotPrice(address, frac(i + 1, 1000))
        }
        for (i in 0 until 50L) {
            val address = key(40_000_000 + i)
            registry.add(PoolKeys(address, "Raydium CPMM", usdc, key(10_000_000 + i), key(50_000_000 + i), key(60_000_000 + i)))
            registry.setAmounts(address, usd(50_000), usd(50_000), now)
            registry.setSpotPrice(address, frac(1))
        }
        val runner = runner(registry, "10000", MintDecimals { 6 })
        val start = System.nanoTime()
        val result = runner.runOnce()
        val seconds = (System.nanoTime() - start) / 1e9
        assertTrue(seconds < 5.0, "took $seconds s")
        assertTrue(result.indexedCount > 0)
    }

    // Q-066-12: start() runs on its own and every interval, using the registry data of the moment.
    @Test
    fun `Q-066-12 start runs the computation on its own and again after the interval`() {
        val registry = PoolRegistry()
        val pool = registry.pool(usdc, token(), usd(5_000), null)
        val told = CopyOnWriteArrayList<Pair<List<Pubkey>, List<Pubkey>>>()
        val runner = runner(registry, "10000", interval = Duration.ofMillis(50), listener = { j, l -> told += j to l })
        runner.start()
        waitFor { runner.lastRunAt != null }
        assertEquals(0, told.size)
        registry.setAmounts(pool, usd(20_000), null, now)
        waitFor { told.size == 1 }
        assertEquals(listOf(pool) to emptyList<Pubkey>(), told[0])
        registry.setAmounts(pool, usd(1), null, now)
        waitFor { told.size == 2 }
        assertEquals(emptyList<Pubkey>() to listOf(pool), told[1])
        runner.stop()
    }

    // Q-066-13: a failing listener does not stop the runner.
    @Test
    fun `Q-066-13 a listener that throws does not stop the runs`() {
        val registry = PoolRegistry()
        val pool = registry.pool(usdc, token(), usd(20_000), null)
        val runner = runner(registry, "10000", interval = Duration.ofMillis(50), listener = { _, _ -> error("boom") })
        runner.start()
        waitFor { registry.get(pool)!!.indexed }
        registry.setAmounts(pool, usd(1), null, now)
        waitFor { !registry.get(pool)!!.indexed }
        runner.stop()
    }

    private fun waitFor(condition: () -> Boolean) {
        val limit = System.nanoTime() + Duration.ofSeconds(20).toNanos()
        while (!condition()) {
            check(System.nanoTime() < limit) { "condition not met in 20 s" }
            Thread.onSpinWait()
            Thread.yield()
        }
    }
}
