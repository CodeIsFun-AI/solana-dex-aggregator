package dexagg.solana.indexer.registry

import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.pool.PoolKeys
import dexagg.solana.dex.pool.PriceFraction
import dexagg.solana.indexer.store.StoredPool
import org.junit.jupiter.api.Test
import java.math.BigInteger
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Unit tests of the pool registry (SOLANADEXA-65, architecture.md 7.2). */
class PoolRegistryTest {
    private fun key(n: Long): Pubkey {
        val bytes = ByteArray(Pubkey.LENGTH)
        for (i in 0 until 4) {
            var v = (n + 1) * -0x61c8864680b583ebL + i * 0x1234567L
            v = v xor (v ushr 29)
            v *= -0x40a7b892e31b1a47L
            for (j in 0 until 8) bytes[i * 8 + j] = (v ushr (8 * j)).toByte()
        }
        return Pubkey.fromBytes(bytes)
    }

    private fun pool(
        n: Long,
        dex: String = "Raydium AMM v4",
        mintA: Long = 1_000_000 + n % 50,
        mintB: Long = 2_000_000 + n % 7,
    ) = PoolKeys(key(n), dex, key(mintA), key(mintB), key(3_000_000 + n), key(4_000_000 + n))

    @Test
    fun `a pool seen in every round is never removed over many rounds`() {
        val registry = PoolRegistry()
        val keys = pool(1)
        repeat(600) { round ->
            registry.startRound()
            registry.add(keys)
            assertTrue(registry.removeUnseen().isEmpty(), "removed in round ${round + 1}")
        }
        assertTrue(registry.contains(keys.address))
    }

    @Test
    fun `add gives the pool back by address with all its keys`() {
        val registry = PoolRegistry()
        val keys = pool(1)
        assertTrue(registry.add(keys))
        val found = assertNotNull(registry.get(keys.address))
        assertEquals(keys, found.keys())
        assertTrue(registry.contains(keys.address))
        assertEquals(1, registry.size)
        assertNull(registry.get(key(99)))
        assertFalse(registry.contains(key(99)))
    }

    @Test
    fun `adding a known address changes nothing and says false`() {
        val registry = PoolRegistry()
        assertTrue(registry.add(pool(1)))
        assertFalse(registry.add(pool(1, dex = "Other", mintA = 77)))
        assertEquals(1, registry.size)
        assertEquals("Raydium AMM v4", registry.get(key(1))!!.dex)
    }

    @Test
    fun `lookup by mint finds the pools where the mint is A or B`() {
        val registry = PoolRegistry()
        registry.add(pool(1, mintA = 10, mintB = 11))
        registry.add(pool(2, mintA = 11, mintB = 12))
        registry.add(pool(3, mintA = 12, mintB = 10))
        assertEquals(setOf(key(1), key(3)), registry.poolsOfMint(key(10)).map { it.address }.toSet())
        assertEquals(setOf(key(1), key(2)), registry.poolsOfMint(key(11)).map { it.address }.toSet())
        assertEquals(2, registry.countOfMint(key(12)))
        assertTrue(registry.poolsOfMint(key(500)).isEmpty())
        assertEquals(3, registry.tokenCount)
    }

    @Test
    fun `countOfMintInDexes counts only the pools of the given DEXes`() {
        val registry = PoolRegistry()
        registry.add(pool(1, dex = "Raydium AMM v4", mintA = 10, mintB = 11))
        registry.add(pool(2, dex = "Raydium CPMM", mintA = 10, mintB = 12))
        registry.add(pool(3, dex = "Raydium CLMM", mintA = 10, mintB = 13))
        assertEquals(2, registry.countOfMintInDexes(key(10), setOf("Raydium AMM v4", "Raydium CPMM")))
        assertEquals(1, registry.countOfMintInDexes(key(11), setOf("Raydium AMM v4", "Raydium CPMM")))
        assertEquals(0, registry.countOfMintInDexes(key(13), setOf("Raydium AMM v4")))
        assertEquals(0, registry.countOfMintInDexes(key(13), emptySet()))
        assertEquals(0, registry.countOfMintInDexes(key(99), setOf("Raydium CPMM")))
    }

    @Test
    fun `a pool with the same mint on both sides is found once`() {
        val registry = PoolRegistry()
        registry.add(pool(1, mintA = 10, mintB = 10))
        assertEquals(1, registry.poolsOfMint(key(10)).size)
        assertTrue(registry.remove(key(1)))
        assertTrue(registry.poolsOfMint(key(10)).isEmpty())
    }

    @Test
    fun `remove takes the pool out of both lookups and the record is reused`() {
        val registry = PoolRegistry()
        for (n in 1L..5) registry.add(pool(n, mintA = 10, mintB = 11))
        assertTrue(registry.remove(key(3)))
        assertFalse(registry.remove(key(3)))
        assertNull(registry.get(key(3)))
        assertEquals(setOf(key(1), key(2), key(4), key(5)), registry.poolsOfMint(key(10)).map { it.address }.toSet())
        assertEquals(setOf(key(1), key(2), key(4), key(5)), registry.poolsOfMint(key(11)).map { it.address }.toSet())
        val before = registry.estimatedBytes()
        registry.add(pool(6, mintA = 10, mintB = 11))
        assertEquals(before, registry.estimatedBytes())
        assertEquals(5, registry.size)
        assertEquals(5, registry.countOfMint(key(10)))
    }

    @Test
    fun `many adds and removes keep every lookup right`() {
        val registry = PoolRegistry()
        val count = 30_000L
        for (n in 0 until count) assertTrue(registry.add(pool(n)))
        for (n in 0 until count step 2) assertTrue(registry.remove(key(n)))
        for (n in 0 until count) assertEquals(n % 2 == 1L, registry.contains(key(n)), "pool $n")
        assertEquals((count / 2).toInt(), registry.size)
        var seen = 0
        registry.forEach { seen++ }
        assertEquals((count / 2).toInt(), seen)
        val byMint = (0 until 50L).sumOf { registry.countOfMint(key(1_000_000 + it)) }
        assertEquals((count / 2).toInt(), byMint)
    }

    @Test
    fun `amounts, indexed flag, and spot price are kept`() {
        val registry = PoolRegistry()
        registry.add(pool(1))
        val readAt = Instant.parse("2026-11-03T10:00:00.123456Z")
        val big = BigInteger("18446744073709551615")
        assertTrue(registry.setAmounts(key(1), big, BigInteger.ZERO, readAt))
        assertTrue(registry.setIndexed(key(1), true))
        val price = PriceFraction(BigInteger.valueOf(3), BigInteger.valueOf(7))
        assertTrue(registry.setSpotPrice(key(1), price))
        val found = registry.get(key(1))!!
        assertEquals(big, found.amountA)
        assertEquals(BigInteger.ZERO, found.amountB)
        assertEquals(readAt, found.amountsReadAt)
        assertEquals(price, found.spotPrice)
        assertTrue(found.indexed)
        registry.setAmounts(key(1), null, null, null)
        registry.setSpotPrice(key(1), null)
        registry.setIndexed(key(1), false)
        val cleared = registry.get(key(1))!!
        assertNull(cleared.amountA)
        assertNull(cleared.amountsReadAt)
        assertNull(cleared.spotPrice)
        assertFalse(cleared.indexed)
        assertFalse(registry.setAmounts(key(9), null, null, null))
        assertFalse(registry.setIndexed(key(9), true))
        assertFalse(registry.setSpotPrice(key(9), null))
    }

    @Test
    fun `restore puts a saved pool back with its amounts and flag`() {
        val registry = PoolRegistry()
        val keys = pool(1)
        val readAt = Instant.parse("2026-11-03T10:00:00Z")
        val stored =
            StoredPool(keys.address, keys.dex, keys.mintA, keys.mintB, keys.vaultA, keys.vaultB, BigInteger.TEN, null, readAt, true)
        assertTrue(registry.restore(stored))
        assertFalse(registry.restore(stored))
        assertEquals(stored, registry.get(keys.address)!!.toStored())
    }

    @Test
    fun `a round removes the pools that no scan saw`() {
        val registry = PoolRegistry()
        for (n in 1L..4) registry.add(pool(n))
        registry.startRound()
        registry.add(pool(1))
        registry.add(pool(2))
        registry.add(pool(5))
        val removed = registry.removeUnseen()
        assertEquals(setOf(key(3), key(4)), removed.toSet())
        assertEquals(3, registry.size)
        assertTrue(registry.contains(key(5)))
        assertTrue(registry.poolsOfMint(key(1_000_003)).isEmpty() || registry.poolsOfMint(key(1_000_003)).none { it.address == key(3) })
    }

    @Test
    fun `forgetSeen makes the pools of one DEX unseen again`() {
        val registry = PoolRegistry()
        registry.add(pool(1, dex = "A"))
        registry.add(pool(2, dex = "B"))
        registry.startRound()
        registry.add(pool(1, dex = "A"))
        registry.add(pool(2, dex = "B"))
        registry.forgetSeen("A")
        assertEquals(listOf(key(1)), registry.removeUnseen())
    }

    @Test
    fun `many rounds in a row keep the marks right`() {
        val registry = PoolRegistry()
        registry.add(pool(1))
        registry.add(pool(2))
        repeat(600) {
            registry.startRound()
            registry.add(pool(1))
        }
        assertEquals(listOf(key(2)), registry.removeUnseen())
        assertEquals(1, registry.size)
    }

    @Test
    fun `many threads can add and read at the same time`() {
        val registry = PoolRegistry()
        val threads = 8
        val perThread = 5_000L
        val pool = Executors.newFixedThreadPool(threads)
        val start = CountDownLatch(1)
        val newCounts =
            java.util.concurrent.atomic
                .AtomicInteger()
        val futures =
            (0 until threads).map { t ->
                pool.submit {
                    start.await()
                    // Every thread adds the same shared pools and its own pools.
                    for (n in 0 until perThread) {
                        if (registry.add(pool(n))) newCounts.incrementAndGet()
                        if (registry.add(pool(100_000 + t * perThread + n))) newCounts.incrementAndGet()
                        registry.poolsOfMint(key(1_000_000 + n % 50))
                        registry.get(key(n))
                    }
                }
            }
        start.countDown()
        futures.forEach { it.get(60, TimeUnit.SECONDS) }
        pool.shutdown()
        val expected = (perThread + threads * perThread).toInt()
        assertEquals(expected, registry.size)
        assertEquals(expected, newCounts.get())
    }
}
