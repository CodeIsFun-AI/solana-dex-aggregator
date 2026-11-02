package dexagg.core.market

import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class MarketStoreTest {
    @Test
    fun `store starts with an empty snapshot`() {
        val store = MarketStore()
        assertTrue(store.current().pools.isEmpty())
        assertTrue(store.current().tokens.isEmpty())
    }

    @Test
    fun `publish replaces the snapshot as a whole`() {
        val store = MarketStore()
        val first = MarketSnapshot(listOf(pool("ab", "a", "b")), tokenMap("a", "b"))
        val second = MarketSnapshot(listOf(pool("cd", "c", "d")), tokenMap("c", "d"))
        store.publish(first)
        assertSame(first, store.current())
        store.publish(second)
        assertSame(second, store.current())
        assertNull(store.current().token(tokenId("a")))
    }

    /**
     * Snapshot number n has n % 50 + 1 pools, all with dataTime n, over tokens named for n.
     * A reader checks that everything it sees in one snapshot belongs to the same number.
     */
    private fun numberedSnapshot(number: Long): MarketSnapshot {
        val dataTime = Instant.ofEpochMilli(number)
        val poolCount = (number % 50 + 1).toInt()
        val pools = (0 until poolCount).map { pool("v$number-p$it", "v$number-t$it", "v$number-t${it + 1}", dataTime) }
        return MarketSnapshot(pools, tokenMap(*(0..poolCount).map { "v$number-t$it" }.toTypedArray()))
    }

    private fun mixedSnapshotProblem(snapshot: MarketSnapshot): String? {
        if (snapshot.pools.isEmpty()) return if (snapshot.tokens.isEmpty()) null else "empty snapshot with tokens"
        val number =
            snapshot.pools
                .first()
                .dataTime!!
                .toEpochMilli()
        val expectedPools = (number % 50 + 1).toInt()
        if (snapshot.pools.size != expectedPools) return "snapshot $number has ${snapshot.pools.size} pools"
        if (snapshot.tokens.size != expectedPools + 1) return "snapshot $number has ${snapshot.tokens.size} tokens"
        for (pool in snapshot.pools) {
            if (pool.dataTime!!.toEpochMilli() != number || !pool.id.address.startsWith("v$number-")) {
                return "snapshot $number holds pool ${pool.id}"
            }
            if (snapshot.poolsBetween(pool.tokenA, pool.tokenB) != listOf(pool)) {
                return "snapshot $number gives wrong pools between ${pool.tokenA} and ${pool.tokenB}"
            }
        }
        for (token in snapshot.tokens) {
            if (!token.id.address.startsWith("v$number-")) return "snapshot $number holds token ${token.id}"
        }
        return null
    }

    @Test
    fun `readers on many threads never see a mixed snapshot while another thread publishes`() {
        val store = MarketStore()
        val snapshots = (1L..400L).map { numberedSnapshot(it) }
        val readerCount = 8
        val done = AtomicBoolean(false)
        val problem = AtomicReference<String?>(null)
        val reads = AtomicLong(0)
        val readersStarted = CountDownLatch(readerCount)
        val executor = Executors.newFixedThreadPool(readerCount + 1)
        try {
            val readers =
                (1..readerCount).map {
                    executor.submit {
                        readersStarted.countDown()
                        while (!done.get() && problem.get() == null) {
                            mixedSnapshotProblem(store.current())?.let { problem.compareAndSet(null, it) }
                            reads.incrementAndGet()
                        }
                    }
                }
            assertTrue(readersStarted.await(10, TimeUnit.SECONDS), "Readers did not start.")
            val publisher =
                executor.submit {
                    repeat(20) { snapshots.forEach { store.publish(it) } }
                }
            publisher.get(30, TimeUnit.SECONDS)
            done.set(true)
            readers.forEach { it.get(10, TimeUnit.SECONDS) }
        } finally {
            done.set(true)
            executor.shutdownNow()
        }
        assertNull(problem.get())
        assertTrue(reads.get() > 0)
        assertEquals(
            400L,
            store
                .current()
                .pools
                .first()
                .dataTime!!
                .toEpochMilli(),
        )
    }
}
