package dexagg.solana.indexer.qa086

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.meteora.dlmm.MeteoraDlmmAdapter
import dexagg.solana.dex.orca.whirlpools.OrcaWhirlpoolsAdapter
import dexagg.solana.dex.pool.DexAdapter
import dexagg.solana.dex.pool.PoolKeys
import dexagg.solana.dex.raydium.amm.RaydiumAmmAdapter
import dexagg.solana.dex.raydium.clmm.RaydiumClmmAdapter
import dexagg.solana.dex.raydium.cpmm.RaydiumCpmmAdapter
import dexagg.solana.indexer.discovery.DiscoveryService
import dexagg.solana.indexer.registry.PoolRegistry
import dexagg.solana.indexer.store.AmountUpdate
import dexagg.solana.indexer.store.InMemoryIndexStore
import dexagg.solana.indexer.store.IndexStateKeys
import dexagg.solana.indexer.store.IndexStore
import dexagg.solana.indexer.store.IndexStoreException
import dexagg.solana.indexer.store.Saver
import dexagg.solana.indexer.store.StoredPool
import dexagg.solana.indexer.store.StoredToken
import dexagg.solana.rpc.SolanaRpcClient
import dexagg.testsupport.fakerpc.FakeAccount
import dexagg.testsupport.fakerpc.FakeRpcServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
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
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import dexagg.solana.dex.keys.Network

/**
 * QA acceptance tests of SOLANADEXA-86: the saver of the saved data (architecture.md 7.10, ADR-019).
 * Scenario IDs Q-086-n are the first word of each test name.
 *
 * Everything goes through the saver's outside behaviour: notes, `flush()`, `start()`/`stop()`, and the `IndexStore`.
 * A store that can fail and work again, a moved clock, and a store that blocks show the tries, the order, the batch
 * limit, and the log lines. The integration case starts the real `DiscoveryService` against the fake RPC server.
 */
class Qa086SaverTest {
    private val now = Instant.parse("2026-11-17T10:00:00Z")
    private val clock = MovedClock(now)
    private val savers = mutableListOf<Saver>()
    private lateinit var registry: PoolRegistry
    private lateinit var store: InMemoryIndexStore
    private lateinit var saver: Saver

    @BeforeEach
    fun setUp() {
        registry = PoolRegistry()
        store = InMemoryIndexStore()
        // A short write interval so a scheduled write shows quickly; the value is a constructor choice (7.10 rule 1).
        saver = saver(store, writeInterval = Duration.ofMillis(50))
    }

    @AfterEach
    fun tearDown() {
        savers.forEach { it.stop() }
    }

    private fun saver(
        target: IndexStore,
        writeInterval: Duration = Duration.ofSeconds(10),
        amountInterval: Duration = Duration.ofMinutes(5),
    ): Saver = Saver(registry, target, clock, writeInterval, amountInterval).also { savers += it }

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

    private fun savedAddresses(target: IndexStore): Set<Pubkey> {
        val out = HashSet<Pubkey>()
        target.loadPools { out.add(it.address) }
        return out
    }

    private fun savedPool(
        target: IndexStore,
        address: Pubkey,
    ): StoredPool? {
        var found: StoredPool? = null
        target.loadPools { if (it.address == address) found = it }
        return found
    }

    private fun waitFor(
        what: String,
        condition: () -> Boolean,
    ) {
        val limit = System.nanoTime() + Duration.ofSeconds(30).toNanos()
        while (!condition()) {
            check(System.nanoTime() < limit) { "Waited too long for: $what" }
            Thread.sleep(5)
        }
    }

    /** A clock the test moves by hand (technical-standards.md 8: no wall clock, no fixed sleep). */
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

    /** An in-memory store that records every call, every call size, and can fail on one operation. */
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

    /** A store whose `savePools` waits until the test lets it go. */
    private class BlockingStore(
        private val inner: IndexStore,
    ) : IndexStore by inner {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)

        override fun savePools(pools: Collection<StoredPool>) {
            entered.countDown()
            release.await(20, TimeUnit.SECONDS)
            inner.savePools(pools)
        }
    }

    /** A store whose `saveTokens` waits, and that records the calls to show the order of a pass. */
    private class BlockingRecordingStore(
        private val inner: IndexStore,
    ) : IndexStore by inner {
        val calls = CopyOnWriteArrayList<String>()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)

        override fun savePools(pools: Collection<StoredPool>) {
            calls.add("savePools")
            inner.savePools(pools)
        }

        override fun saveTokens(tokens: Collection<StoredToken>) {
            entered.countDown()
            release.await(20, TimeUnit.SECONDS)
            calls.add("saveTokens")
            inner.saveTokens(tokens)
        }

        override fun setState(
            key: String,
            value: String,
        ) {
            calls.add("setState")
            inner.setState(key, value)
        }
    }

    // Q-086-1: the product criterion, SOLANADEXA-11 AC 11 (restart part), and the QA 025 case.
    @Test
    fun `Q-086-1 F-11 AC 11 a pool found while the store fails is in the saved data after the store works with no new pool`() {
        val address = poolKeys(1).address
        registry.add(poolKeys(1))
        saver.noteNewPools(listOf(address))
        store.failWith = IndexStoreException("database down")

        assertFalse(saver.flush(), "flush must report the store error")

        // The store works again and nothing else changes: the next write of the schedule saves the waiting pool.
        store.failWith = null
        saver.start()
        waitFor("the waiting pool is saved by the next write") { savedAddresses(store).contains(address) }

        assertEquals(setOf(address), savedAddresses(store))
        assertEquals(0, registry.unsavedNewCount)
    }

    // Q-086-2: the same case through the real DiscoveryService and the fake RPC server.
    @Test
    fun `Q-086-2 QA 025 a pool found while the store fails is saved by the next write of discovery`() {
        val server = FakeRpcServer.start()
        val client = SolanaRpcClient("fake", server.url, Duration.ofSeconds(30))
        val adapters: List<DexAdapter> =
            listOf(RaydiumAmmAdapter(Network.MAINNET), RaydiumCpmmAdapter(Network.MAINNET), RaydiumClmmAdapter(Network.MAINNET), OrcaWhirlpoolsAdapter(Network.MAINNET), MeteoraDlmmAdapter(Network.MAINNET))
        val discovery = DiscoveryService(client, adapters, registry, store, saver, clock, Duration.ofHours(6))
        try {
            for ((i, adapter) in adapters.withIndex()) {
                val d = adapter.discovery
                val data = ByteArray(d.dataSize)
                java.util.Random(1_000L + i).nextBytes(data)
                d.typeTag?.copyInto(data)
                server.putAccount(FakeAccount(key(500_000L + i).toBase58(), adapter.programId.toBase58(), 1, false, data))
            }
            store.failWith = IndexStoreException("database down")
            val result = discovery.runRound()
            assertEquals(5, result.newPools)
            assertEquals(5, registry.size)
            assertFalse(saver.flush(), "the store still fails")

            // The store works again. No new pool comes: the next write saves every registry pool and the state key.
            store.failWith = null
            saver.start()
            waitFor("every registry pool is saved") { savedAddresses(store).size == registry.size }
            waitFor("last_discovery_at is saved") { store.getState(IndexStateKeys.LAST_DISCOVERY_AT) != null }
            assertEquals(registry.size, savedAddresses(store).size)
        } finally {
            discovery.stop()
            client.close()
            server.stop()
        }
    }

    @Test
    fun `Q-086-3 a removal that failed is written by a later write`() {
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
        assertTrue(saver.flush())
        assertTrue(savedAddresses(store).isEmpty())
    }

    @Test
    fun `Q-086-4 150000 pools found while the store fails are all saved once it works again`() {
        for (n in 0 until 150_000L) {
            registry.add(poolKeys(n))
        }
        saver.noteNewPools((0 until 150_000L).map { poolKeys(it).address })
        assertEquals(150_000, registry.unsavedNewCount)
        store.failWith = IndexStoreException("database down")
        assertFalse(saver.flush())

        store.failWith = null
        assertTrue(saver.flush())
        assertEquals(150_000, savedAddresses(store).size, "no limit may drop a pool")
        assertEquals(0, registry.unsavedNewCount)
    }

    @Test
    fun `Q-086-5 a pool removed and found again ends saved, a pool found and removed again ends not saved`() {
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

        assertTrue(saver.flush())
        assertEquals(setOf(again.address), savedAddresses(store))
    }

    @Test
    fun `Q-086-6 last_discovery_at is not written while a pool a flag or an amount noted before it waits`() {
        val address = poolKeys(1).address
        val recording = RecordingStore()
        val recordingSaver = saver(recording)
        registry.add(poolKeys(1))
        registry.setAmounts(address, BigInteger.TEN, null, now)
        recordingSaver.noteNewPools(listOf(address))
        recordingSaver.noteIndexedFlags(listOf(address))
        recordingSaver.noteAmounts(listOf(address))
        recordingSaver.noteState(IndexStateKeys.LAST_DISCOVERY_AT, "2026-11-17T10:00:00Z")

        recording.failOn = "savePools"
        assertFalse(recordingSaver.flush())
        assertNull(recording.getState(IndexStateKeys.LAST_DISCOVERY_AT), "the state key was written before the pool")
        assertFalse(recording.calls.contains("setState"))

        recording.failOn = null
        assertTrue(recordingSaver.flush())
        assertEquals("2026-11-17T10:00:00Z", recording.getState(IndexStateKeys.LAST_DISCOVERY_AT))
        val successful = recording.calls.drop(1) // the failed attempt stays in the record
        assertTrue(successful.indexOf("savePools") < successful.indexOf("setIndexed"), successful.toString())
        assertTrue(successful.indexOf("setIndexed") < successful.indexOf("saveAmounts"), successful.toString())
        assertTrue(successful.indexOf("saveAmounts") < successful.indexOf("setState"), successful.toString())
    }

    @Test
    fun `Q-086-7 a state key noted after a change during a pass waits for the next write`() {
        val recording = BlockingRecordingStore(InMemoryIndexStore())
        val passSaver = saver(recording)
        passSaver.noteToken(StoredToken(key(99), key(98), 6, "TKN", now))
        val writer = Thread { passSaver.flush() }
        writer.start()
        assertTrue(recording.entered.await(20, TimeUnit.SECONDS), "the write did not reach the store")

        // A pool is noted first, a state key after it, both while the pass waits in saveTokens.
        val late = poolKeys(1)
        registry.add(late)
        passSaver.noteNewPools(listOf(late.address))
        passSaver.noteState(IndexStateKeys.LAST_DISCOVERY_AT, "2026-11-17T10:00:00Z")
        recording.release.countDown()
        writer.join(20_000)

        val calls = recording.calls.toList()
        assertTrue(calls.contains("setState"), calls.toString())
        assertTrue(
            calls.indexOf("setState") > calls.indexOf("savePools"),
            "the state key was written before the pool noted before it: $calls",
        )
        assertEquals(setOf(late.address), savedAddresses(recording))
        assertEquals("2026-11-17T10:00:00Z", recording.getState(IndexStateKeys.LAST_DISCOVERY_AT))
    }

    @Test
    fun `Q-086-8 an indexed flag that failed is written by a later write`() {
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
        assertTrue(saver.flush())
        assertTrue(savedPool(store, address)!!.indexed)
    }

    @Test
    fun `Q-086-9 flush writes amounts too and returns false while the store fails and true after`() {
        val address = poolKeys(1).address
        registry.add(poolKeys(1))
        registry.setAmounts(address, BigInteger.ONE, BigInteger.TWO, now)
        saver.noteNewPools(listOf(address))
        saver.noteAmounts(listOf(address))
        store.failWith = IndexStoreException("database down")

        assertFalse(saver.flush(), "flush must report the store error")
        store.failWith = null
        assertNull(savedPool(store, address))

        assertTrue(saver.flush())
        assertEquals(BigInteger.ONE, savedPool(store, address)!!.amountA)
        assertEquals(BigInteger.TWO, savedPool(store, address)!!.amountB)
        assertEquals(now, savedPool(store, address)!!.amountsReadAt)
    }

    @Test
    fun `Q-086-10 a failed write logs one ERROR with the waiting counts and the first working write one INFO`() {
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
            assertTrue(saver.flush())
            assertEquals(1, appender.list.count { it.level == Level.INFO })
            assertTrue(saver.flush())
            assertEquals(1, appender.list.count { it.level == Level.INFO }, "a later working write logs no INFO again")
        } finally {
            logger.detachAppender(appender)
            appender.stop()
        }
    }

    @Test
    fun `Q-086-11 no store call holds more than 1000 items`() {
        val recording = RecordingStore()
        val recordingSaver = saver(recording)
        for (n in 0 until 2_500L) {
            val keys = poolKeys(n)
            registry.add(keys)
            registry.setAmounts(keys.address, BigInteger.ONE, null, now)
            registry.setIndexed(keys.address, true)
            recordingSaver.noteNewPools(listOf(keys.address))
            recordingSaver.noteAmounts(listOf(keys.address))
            recordingSaver.noteIndexedFlags(listOf(keys.address))
            recordingSaver.noteToken(StoredToken(key(1_000_000 + n), key(2_000_000 + n), 6, "T$n", now))
        }
        for (n in 10_000 until 12_500L) {
            val keys = poolKeys(n)
            registry.add(keys)
            registry.remove(keys.address)
            recordingSaver.noteRemovedPools(listOf(keys.address))
        }

        assertTrue(recordingSaver.flush())
        assertTrue(recording.sizes.isNotEmpty())
        assertTrue(recording.sizes.all { it <= IndexStore.MAX_BATCH }, "one call held ${recording.sizes.max()}")
    }

    @Test
    fun `Q-086-12 a note returns at once while a write is blocked in the store`() {
        val blocking = BlockingStore(InMemoryIndexStore())
        val blockingSaver = saver(blocking)
        registry.add(poolKeys(1))
        blockingSaver.noteNewPools(listOf(poolKeys(1).address))
        val writer = Thread { blockingSaver.flush() }
        writer.start()
        assertTrue(blocking.entered.await(20, TimeUnit.SECONDS), "the write did not reach the store")

        val start = System.nanoTime()
        val second = poolKeys(2)
        registry.add(second)
        blockingSaver.noteNewPools(listOf(second.address))
        blockingSaver.noteRemovedPools(listOf(key(500)))
        blockingSaver.noteIndexedFlags(listOf(second.address))
        blockingSaver.noteAmounts(listOf(second.address))
        blockingSaver.noteToken(StoredToken(key(99), key(98), 6, "TKN", now))
        blockingSaver.noteState(IndexStateKeys.LAST_DISCOVERY_AT, now.toString())
        val millis = (System.nanoTime() - start) / 1_000_000

        blocking.release.countDown()
        writer.join(20_000)
        assertTrue(millis < 2_000, "the notes took $millis ms while the store was blocked")
    }

    @Test
    fun `Q-086-13 after stop no write runs`() {
        val recording = RecordingStore()
        val recordingSaver = saver(recording, writeInterval = Duration.ofMillis(10))
        val first = poolKeys(1)
        registry.add(first)
        recordingSaver.noteNewPools(listOf(first.address))
        recordingSaver.start()
        waitFor("a scheduled write") { recording.calls.contains("savePools") }
        recordingSaver.stop()

        // A change noted after stop would reach the store only if a write still ran.
        val late = poolKeys(2)
        registry.add(late)
        recordingSaver.noteNewPools(listOf(late.address))
        val after = recording.calls.size
        val limit = System.nanoTime() + Duration.ofMillis(150).toNanos()
        while (System.nanoTime() < limit) {
            assertEquals(after, recording.calls.size, "a write ran after stop")
            Thread.onSpinWait()
        }
    }

    // Q-086-14: memory, 7.10 rule 6. Every entry waits to be saved, and the registry stays under the 7.2 limit.
    @Test
    fun `Q-086-14 1500000 entries waiting to be saved stay under 500 MB`() {
        val count = 1_500_000
        val mints = Array(300_000) { key(5_000_000L + it) }
        val rnd = java.util.Random(42)
        val unsavedSaver = Saver(registry, InMemoryIndexStore(), clock)
        savers += unsavedSaver
        System.gc()
        val before = Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() }
        var batch = ArrayList<Pubkey>(IndexStore.MAX_BATCH)
        for (i in 0 until count) {
            val keys =
                PoolKeys(
                    key(100_000_000L + i),
                    "Raydium AMM v4",
                    mints[rnd.nextInt(mints.size)],
                    mints[rnd.nextInt(mints.size)],
                    key(300_000_000L + i),
                    key(600_000_000L + i),
                )
            assertTrue(registry.add(keys))
            batch.add(keys.address)
            if (batch.size == IndexStore.MAX_BATCH) {
                unsavedSaver.noteNewPools(batch)
                batch = ArrayList(IndexStore.MAX_BATCH)
            }
        }
        if (batch.isNotEmpty()) unsavedSaver.noteNewPools(batch)
        System.gc()
        System.gc()
        val after = Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() }
        val used = after - before
        assertEquals(count, registry.unsavedNewCount, "every entry must wait to be saved")
        println("QA086 registry heap bytes: $used, estimate: ${registry.estimatedBytes()}")
        assertTrue(used < 500L * 1024 * 1024, "the registry with every entry waiting used $used bytes")
        assertTrue(registry.estimatedBytes() < 500L * 1024 * 1024)
    }

    @Test
    fun `Q-086-15 the amount and token notes save the newest data`() {
        val address = poolKeys(1).address
        registry.add(poolKeys(1))
        saver.noteNewPools(listOf(address))
        registry.setAmounts(address, BigInteger.ONE, null, now)
        saver.noteAmounts(listOf(address))
        val firstToken = StoredToken(key(99), key(98), 6, "OLD", now)
        saver.noteToken(firstToken)
        assertTrue(saver.flush())
        assertEquals(BigInteger.ONE, savedPool(store, address)!!.amountA)
        assertEquals(listOf(firstToken), store.loadTokens())

        // The newest noted data wins, and flush writes it even when the amount interval is not due.
        registry.setAmounts(address, BigInteger.TEN, BigInteger("20"), now.plusSeconds(1))
        saver.noteAmounts(listOf(address))
        val newestToken = firstToken.copy(symbol = "NEW")
        saver.noteToken(newestToken)
        assertTrue(saver.flush())
        assertEquals(BigInteger.TEN, savedPool(store, address)!!.amountA)
        assertEquals(BigInteger("20"), savedPool(store, address)!!.amountB)
        assertEquals(listOf(newestToken), store.loadTokens())
        assertNotNull(savedPool(store, address)!!.amountsReadAt)
    }
}
