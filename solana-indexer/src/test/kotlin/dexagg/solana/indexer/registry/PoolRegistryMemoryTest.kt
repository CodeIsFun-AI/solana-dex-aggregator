package dexagg.solana.indexer.registry

import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.pool.PoolKeys
import dexagg.solana.indexer.store.InMemoryIndexStore
import dexagg.solana.indexer.store.Saver
import org.junit.jupiter.api.Test
import java.nio.ByteBuffer
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * SOLANADEXA-65, technical criterion: 1.5 million made-up entries stay under 500 MB (architecture.md 7.2).
 * The entries go into the registry directly, not through a scan of the fake RPC server (architecture.md 4.4, "Limit").
 * SOLANADEXA-86: every entry waits to be saved, and the memory stays under the same limit (architecture.md 7.10 rule 6).
 */
class PoolRegistryMemoryTest {
    private fun key(
        n: Long,
        part: Int,
    ): Pubkey {
        val b = ByteBuffer.allocate(Pubkey.LENGTH)
        var v = (n + 1) * -0x61c8864680b583ebL + part * 0x9e3779b9L
        for (i in 0 until 4) {
            v = (v xor (v ushr 31)) * -0x40a7b892e31b1a47L + i
            b.putLong(v)
        }
        return Pubkey.fromBytes(b.array())
    }

    private fun usedHeap(): Long {
        repeat(3) { System.gc() }
        val runtime = Runtime.getRuntime()
        return runtime.totalMemory() - runtime.freeMemory()
    }

    @Test
    fun `1-5 million entries stay under 500 MB`() {
        val count = 1_500_000L
        val tokens = 400_000L
        val before = usedHeap()
        val registry = PoolRegistry()
        val saver = Saver(registry, InMemoryIndexStore(), Clock.fixed(Instant.EPOCH, ZoneOffset.UTC))
        for (n in 0 until count) {
            val keys =
                PoolKeys(
                    key(n, 0),
                    "dex-${n % 5}",
                    key(n % tokens, 1),
                    key((n * 7 + 3) % tokens, 1),
                    key(n, 2),
                    key(n, 3),
                )
            registry.add(keys)
            // SOLANADEXA-86: every entry waits to be saved. The mark is one bit in the pool record.
            saver.noteNewPools(listOf(keys.address))
        }
        val after = usedHeap()
        val limit = 500L * 1024 * 1024

        assertEquals(count.toInt(), registry.size)
        assertEquals(count.toInt(), registry.unsavedNewCount)
        val measured = after - before
        println("Registry with every entry waiting: measured $measured bytes, estimated ${registry.estimatedBytes()} bytes")
        assertTrue(registry.estimatedBytes() < limit, "estimated ${registry.estimatedBytes()}")
        assertTrue(measured < limit, "measured $measured")
        // The registry still answers right after it grew.
        assertNotNull(registry.get(key(count - 1, 0)))
        assertTrue(registry.countOfMint(key(0, 1)) >= count / tokens)
    }
}
