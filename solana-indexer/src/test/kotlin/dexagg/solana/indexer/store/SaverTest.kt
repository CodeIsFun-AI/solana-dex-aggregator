package dexagg.solana.indexer.store

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.pool.PoolKeys
import dexagg.solana.indexer.registry.PoolRegistry
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import java.math.BigInteger
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Unit tests of the saver (SOLANADEXA-86, architecture.md 7.10, ADR-019): every kind of note, the order of a write,
 * the tries after a store error, the clock, the batch limit, and the log lines.
 */
class SaverTest {
    private val now = Instant.parse("2026-11-16T10:00:00Z")

    private fun key(n: Long): Pubkey {
        val bytes = ByteArray(Pubkey.LENGTH)
        var v = (n + 1) * -0x61c8864680b583ebL
        for (i in 0 until 4) {
            v = (v xor (v ushr 29)) * -0x40a7b892e31b1a47L + i
            for (j in 0 until 8) bytes[i * 8 + j] = (v ushr (8 * j)).toByte()
        }
        return Pubkey.fromBytes(bytes)
    }

    private fun poolKeys(n: Long): PoolKeys {
        val address = key(n)
        return PoolKeys(
            address,
            "Raydium AMM v4",
            key(10_000_000 + n * 2),
            key(10_000_000 + n * 2 + 1),
            key(20_000_000 + n),
            key(30_000_000 + n),
        )
    }

    private fun savedAddresses(store: IndexStore): Set<Pubkey> {
        val out = HashSet<Pubkey>()
        store.loadPools { out.add(it.address) }
        return out
    }

    private fun savedPool(
        store: IndexStore,
        address: Pubkey,
    ): StoredPool? {
        var found: StoredPool? = null
        store.loadPools { if (it.address == address) found = it }
        return found
    }

    /** A clock the test moves by hand (technical-standards.md 8: no fixed sleeps, no wall clock). */
    private class MovedClock(
        private var time: Instant,
    ) : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId?): Clock = this

        override fun instant(): Instant = time

        fun moveBy(duration: Duration) {
            time = time.plus(duration)
        }
    }

    /** An in-memory store that records every call, its size, and can fail on one operation. */
    private class RecordingStore : IndexStore {
        val inner = InMemoryIndexStore()
        val calls = CopyOnWriteArrayList<String>()
        val sizes = CopyOnWriteArrayList<Int>()

        @Volatile
        var failOn: String? = null

        private fun record(
            operation: String,
            size: Int = 0,
        ) {
            calls.add(operation)
            if (size > 0) sizes.add(size)
            if (failOn == operation) throw IndexStoreException("store error on $operation")
        }

        override fun loadPools(consumer: (StoredPool) -> Unit) = inner.loadPools(consumer)

        override fun loadTokens(): List<StoredToken> = inner.loadTokens()

        override fun savePools(pools: Collection<StoredPool>) {
            record("savePools", pools.size)
            inner.savePools(pools)
        }

        override fun removePools(addresses: Collection<Pubkey>) {
            record("removePools", addresses.size)
            inner.removePools(addresses)
        }

        override fun saveAmounts(updates: Collection<AmountUpdate>) {
            record("saveAmounts", updates.size)
            inner.saveAmounts(updates)
        }

        override fun setIndexed(
            addresses: Collection<Pubkey>,
            indexed: Boolean,
        ) {
            record("setIndexed", addresses.size)
            inner.setIndexed(addresses, indexed)
        }

        override fun saveTokens(tokens: Collection<StoredToken>) {
            record("saveTokens", tokens.size)
            inner.saveTokens(tokens)
        }

        override fun getState(key: String): String? = inner.getState(key)

        override fun setState(
            key: String,
            value: String,
        ) {
            record("setState")
            inner.setState(key, value)
        }
    }

    /** A store whose first `savePools` waits until the test lets it go. */
    private class BlockingStore(
        private val inner: IndexStore,
    ) : IndexStore by inner {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)

        override fun savePools(pools: Collection<StoredPool>) {
            entered.countDown()
            release.await(10, TimeUnit.SECONDS)
            inner.savePools(pools)
        }
    }

    /** A store whose first `saveTokens` waits until the test lets it go. */
    private class BlockingTokensStore(
        val inner: IndexStore = InMemoryIndexStore(),
    ) : IndexStore by inner {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)

        override fun saveTokens(tokens: Collection<StoredToken>) {
            entered.countDown()
            release.await(10, TimeUnit.SECONDS)
            inner.saveTokens(tokens)
        }
    }

    @Test
    fun `QA 025 a pool found while the store fails is saved by the next write once the store works`() {
        val registry = PoolRegistry()
        val store = InMemoryIndexStore()
        val saver = Saver(registry, store, MovedClock(now))
        val address = poolKeys(1).address
        registry.add(poolKeys(1))
        saver.noteNewPools(listOf(address))
        store.failWith = IndexStoreException("database down")

        assertFalse(saver.flush(), "flush must report the store error")

        // The store works again. No new pool and no other change comes: the next write saves what waits.
        store.failWith = null
        assertTrue(saver.writeNow())
        assertEquals(setOf(address), savedAddresses(store))
    }

    @Test
    fun `a removal that failed is written by a later write`() {
        val registry = PoolRegistry()
        val store = InMemoryIndexStore()
        val saver = Saver(registry, store, MovedClock(now))
        val address = poolKeys(1).address
        registry.add(poolKeys(1))
        saver.noteNewPools(listOf(address))
        assertTrue(saver.flush())
        assertEquals(setOf(address), savedAddresses(store))

        registry.remove(address)
        saver.noteRemovedPools(listOf(address))
        store.failWith = IndexStoreException("database down")
        assertFalse(saver.flush())

        store.failWith = null
        assertTrue(saver.writeNow())
        assertTrue(savedAddresses(store).isEmpty())
    }

    @Test
    fun `150000 pools found while the store fails are all saved once it works again`() {
        val registry = PoolRegistry()
        val store = InMemoryIndexStore()
        val saver = Saver(registry, store, MovedClock(now))
        for (n in 0 until 150_000L) {
            val keys = poolKeys(n)
            registry.add(keys)
            saver.noteNewPools(listOf(keys.address))
        }
        assertEquals(150_000, registry.unsavedNewCount)
        store.failWith = IndexStoreException("database down")
        assertFalse(saver.flush())

        store.failWith = null
        assertTrue(saver.writeNow())
        assertEquals(150_000, savedAddresses(store).size)
        assertEquals(0, registry.unsavedNewCount)
    }

    @Test
    fun `a pool removed and found again ends saved, a pool found and removed again ends not saved`() {
        val registry = PoolRegistry()
        val store = InMemoryIndexStore()
        val saver = Saver(registry, store, MovedClock(now))
        val again = poolKeys(1)
        registry.add(again)
        saver.noteNewPools(listOf(again.address))
        registry.remove(again.address)
        saver.noteRemovedPools(listOf(again.address))
        registry.add(again)
        saver.noteNewPools(listOf(again.address))

        val gone = poolKeys(2)
        registry.add(gone)
        saver.noteNewPools(listOf(gone.address))
        registry.remove(gone.address)
        saver.noteRemovedPools(listOf(gone.address))

        assertTrue(saver.writeNow())
        assertEquals(setOf(again.address), savedAddresses(store))
    }

    @Test
    fun `a state key is not written while a pool, a flag, or an amount noted before it waits`() {
        val registry = PoolRegistry()
        val store = RecordingStore()
        val saver = Saver(registry, store, MovedClock(now))
        val address = poolKeys(1).address
        registry.add(poolKeys(1))
        registry.setAmounts(address, BigInteger.TEN, null, now)
        saver.noteNewPools(listOf(address))
        saver.noteIndexedFlags(listOf(address))
        saver.noteAmounts(listOf(address))
        saver.noteState(IndexStateKeys.LAST_DISCOVERY_AT, "2026-11-16T10:00:00Z")

        store.failOn = "savePools"
        assertFalse(saver.flush())
        assertNull(store.getState(IndexStateKeys.LAST_DISCOVERY_AT))
        assertFalse(store.calls.contains("setState"))

        store.failOn = null
        assertTrue(saver.flush())
        assertEquals("2026-11-16T10:00:00Z", store.getState(IndexStateKeys.LAST_DISCOVERY_AT))
        val successful = store.calls.drop(1) // the failed attempt stays in the record
        assertTrue(successful.indexOf("savePools") < successful.indexOf("setIndexed"))
        assertTrue(successful.indexOf("setIndexed") < successful.indexOf("saveAmounts"))
        assertTrue(successful.indexOf("saveAmounts") < successful.indexOf("setState"))
    }

    @Test
    fun `a state key noted after a pool noted during a pass waits for the next write`() {
        // R1-1: a change that arrives while a pass runs must keep an earlier state key out of the store.
        val registry = PoolRegistry()
        val store = BlockingTokensStore()
        val saver = Saver(registry, store, MovedClock(now))
        saver.noteToken(StoredToken(key(99), key(98), 6, "TKN", now))
        val writer = Thread { saver.writeNow() }
        writer.start()
        assertTrue(store.entered.await(10, TimeUnit.SECONDS), "the write did not reach the store")

        // The pool is noted first, the state key after it, both while the pass waits in saveTokens.
        val late = poolKeys(1)
        registry.add(late)
        saver.noteNewPools(listOf(late.address))
        saver.noteState(IndexStateKeys.LAST_DISCOVERY_AT, "2026-11-16T10:00:00Z")
        store.release.countDown()
        writer.join(10_000)

        assertNull(store.inner.getState(IndexStateKeys.LAST_DISCOVERY_AT), "the state key was written before the pool")
        assertTrue(savedAddresses(store.inner).isEmpty())

        // The later write saves the pool first and then the state key.
        assertTrue(saver.writeNow())
        assertEquals(setOf(late.address), savedAddresses(store.inner))
        assertEquals("2026-11-16T10:00:00Z", store.inner.getState(IndexStateKeys.LAST_DISCOVERY_AT))
    }

    @Test
    fun `a state key noted during a pass without amounts waits for a pass that writes the earlier amount`() {
        // R1-1: the amount interval is chosen when the pass starts; a later state key must still wait for the amount.
        val clock = MovedClock(now)
        val registry = PoolRegistry()
        val store = BlockingTokensStore()
        val saver = Saver(registry, store, clock)
        val address = poolKeys(1).address
        registry.add(poolKeys(1))
        registry.setAmounts(address, BigInteger.ONE, null, now)
        saver.noteNewPools(listOf(address))
        saver.noteAmounts(listOf(address))
        assertTrue(saver.flush()) // the first flush sets the last amount write time

        // A new amount waits for the 5 minute interval, so the next pass does not write amounts.
        registry.setAmounts(address, BigInteger.TEN, null, now.plusSeconds(1))
        saver.noteAmounts(listOf(address))
        saver.noteToken(StoredToken(key(99), key(98), 6, "TKN", now))
        val writer = Thread { saver.writeNow() }
        writer.start()
        assertTrue(store.entered.await(10, TimeUnit.SECONDS), "the write did not reach the store")
        saver.noteState(IndexStateKeys.LAST_DISCOVERY_AT, "2026-11-16T10:00:00Z")
        store.release.countDown()
        writer.join(10_000)

        assertNull(store.inner.getState(IndexStateKeys.LAST_DISCOVERY_AT), "the state key was written before the amount")
        assertEquals(BigInteger.ONE, savedPool(store.inner, address)!!.amountA)

        // A state key waits now, so the next pass writes the amounts too, and then the state key.
        assertTrue(saver.writeNow())
        assertEquals(BigInteger.TEN, savedPool(store.inner, address)!!.amountA)
        assertEquals("2026-11-16T10:00:00Z", store.inner.getState(IndexStateKeys.LAST_DISCOVERY_AT))
    }

    @Test
    fun `an indexed flag that failed is written by a later write`() {
        val registry = PoolRegistry()
        val store = InMemoryIndexStore()
        val saver = Saver(registry, store, MovedClock(now))
        val address = poolKeys(1).address
        registry.add(poolKeys(1))
        saver.noteNewPools(listOf(address))
        assertTrue(saver.flush())
        assertFalse(savedPool(store, address)!!.indexed)

        registry.setIndexed(address, true)
        saver.noteIndexedFlags(listOf(address))
        store.failWith = IndexStoreException("database down")
        assertFalse(saver.flush())

        store.failWith = null
        assertTrue(saver.writeNow())
        assertTrue(savedPool(store, address)!!.indexed)
    }

    @Test
    fun `flush writes amounts too, and returns false while the store fails`() {
        val clock = MovedClock(now)
        val registry = PoolRegistry()
        val store = InMemoryIndexStore()
        val saver = Saver(registry, store, clock)
        val address = poolKeys(1).address
        registry.add(poolKeys(1))
        registry.setAmounts(address, BigInteger.ONE, BigInteger.TWO, now)
        saver.noteNewPools(listOf(address))
        saver.noteAmounts(listOf(address))
        store.failWith = IndexStoreException("database down")

        assertFalse(saver.flush())
        store.failWith = null
        assertNull(savedPool(store, address))

        assertTrue(saver.flush())
        assertEquals(BigInteger.ONE, savedPool(store, address)!!.amountA)

        // A new amount waits for the 5 minute interval, and a moved clock makes it due.
        registry.setAmounts(address, BigInteger.TEN, BigInteger("20"), now.plusSeconds(1))
        saver.noteAmounts(listOf(address))
        clock.moveBy(Duration.ofSeconds(10))
        assertTrue(saver.writeNow())
        assertEquals(BigInteger.ONE, savedPool(store, address)!!.amountA)

        clock.moveBy(Duration.ofMinutes(5))
        assertTrue(saver.writeNow())
        assertEquals(BigInteger.TEN, savedPool(store, address)!!.amountA)
    }

    @Test
    fun `a failed write logs one ERROR line with the waiting counts, and the first working write one INFO`() {
        val registry = PoolRegistry()
        val store = InMemoryIndexStore()
        val saver = Saver(registry, store, MovedClock(now))
        val logger = LoggerFactory.getLogger(Saver::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            val first = poolKeys(1).address
            val second = poolKeys(2).address
            registry.add(poolKeys(1))
            registry.add(poolKeys(2))
            registry.setAmounts(first, BigInteger.ONE, null, now)
            saver.noteNewPools(listOf(first, second))
            saver.noteAmounts(listOf(first))
            saver.noteToken(StoredToken(key(99), key(98), 6, "TKN", now))
            saver.noteState(IndexStateKeys.LAST_DISCOVERY_AT, now.toString())
            store.failWith = IndexStoreException("database down")

            assertFalse(saver.flush())

            val errors = appender.list.filter { it.level == Level.ERROR }
            assertEquals(1, errors.size)
            val text = errors[0].formattedMessage
            assertTrue(text.contains("2 new pools"), text)
            assertTrue(text.contains("1 amounts"), text)
            assertTrue(text.contains("1 tokens"), text)
            assertTrue(text.contains("1 state keys"), text)

            store.failWith = null
            assertTrue(saver.writeNow())
            assertEquals(1, appender.list.count { it.level == Level.INFO })
            // A later working write does not log INFO again.
            assertTrue(saver.writeNow())
            assertEquals(1, appender.list.count { it.level == Level.INFO })
        } finally {
            logger.detachAppender(appender)
            appender.stop()
        }
    }

    @Test
    fun `no store call holds more than 1000 items`() {
        val registry = PoolRegistry()
        val store = RecordingStore()
        val saver = Saver(registry, store, MovedClock(now))
        for (n in 0 until 2_500L) {
            val keys = poolKeys(n)
            registry.add(keys)
            registry.setAmounts(keys.address, BigInteger.ONE, null, now)
            registry.setIndexed(keys.address, true)
            saver.noteNewPools(listOf(keys.address))
            saver.noteAmounts(listOf(keys.address))
            saver.noteIndexedFlags(listOf(keys.address))
            saver.noteToken(StoredToken(key(1_000_000 + n), key(2_000_000 + n), 6, "T$n", now))
        }
        for (n in 10_000 until 12_500L) {
            val keys = poolKeys(n)
            registry.add(keys)
            registry.remove(keys.address)
            saver.noteRemovedPools(listOf(keys.address))
        }

        assertTrue(saver.flush())

        assertTrue(store.sizes.isNotEmpty())
        assertTrue(store.sizes.all { it <= IndexStore.MAX_BATCH }, "one call held ${store.sizes.max()}")
        assertEquals(setOf("savePools", "removePools", "saveAmounts", "setIndexed", "saveTokens"), store.calls.toSet() - "setState")
    }

    @Test
    fun `a note returns at once while a write is blocked in the store`() {
        val registry = PoolRegistry()
        val blocking = BlockingStore(InMemoryIndexStore())
        val saver = Saver(registry, blocking, MovedClock(now))
        registry.add(poolKeys(1))
        saver.noteNewPools(listOf(poolKeys(1).address))
        val writer = Thread { saver.writeNow() }
        writer.start()
        assertTrue(blocking.entered.await(10, TimeUnit.SECONDS), "the write did not reach the store")

        val start = System.nanoTime()
        val second = poolKeys(2)
        registry.add(second)
        saver.noteNewPools(listOf(second.address))
        saver.noteRemovedPools(listOf(key(500)))
        saver.noteIndexedFlags(listOf(second.address))
        saver.noteAmounts(listOf(second.address))
        saver.noteState(IndexStateKeys.LAST_DISCOVERY_AT, now.toString())
        val millis = (System.nanoTime() - start) / 1_000_000

        blocking.release.countDown()
        writer.join(10_000)
        assertTrue(millis < 2_000, "the notes took $millis ms while the store was blocked")
    }

    @Test
    fun `after stop no write runs`() {
        val registry = PoolRegistry()
        val store = RecordingStore()
        val saver = Saver(registry, store, MovedClock(now), writeInterval = Duration.ofMillis(10))
        val first = poolKeys(1)
        registry.add(first)
        saver.noteNewPools(listOf(first.address))
        saver.start()
        waitFor("a scheduled write") { store.calls.contains("savePools") }
        saver.stop()

        // A change noted after stop would reach the store only if a write still ran.
        val late = poolKeys(2)
        registry.add(late)
        saver.noteNewPools(listOf(late.address))
        val after = store.calls.size
        val limit = System.nanoTime() + Duration.ofMillis(150).toNanos()
        while (System.nanoTime() < limit) {
            assertEquals(after, store.calls.size, "a write ran after stop")
            Thread.onSpinWait()
        }
    }

    private fun waitFor(
        what: String,
        condition: () -> Boolean,
    ) {
        val limit = System.nanoTime() + Duration.ofSeconds(10).toNanos()
        while (!condition()) {
            check(System.nanoTime() < limit) { "Waited too long for: $what" }
            Thread.sleep(2)
        }
    }
}
