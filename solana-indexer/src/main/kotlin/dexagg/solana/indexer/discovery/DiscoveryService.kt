package dexagg.solana.indexer.discovery

import dexagg.solana.dex.keys.InvalidPubkeyException
import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.pool.DexAdapter
import dexagg.solana.dex.pool.PoolKeys
import dexagg.solana.dex.pool.SolanaAccount
import dexagg.solana.indexer.registry.PoolRegistry
import dexagg.solana.indexer.store.IndexStateKeys
import dexagg.solana.indexer.store.IndexStore
import dexagg.solana.indexer.store.IndexStoreException
import dexagg.solana.indexer.store.StoredPool
import dexagg.solana.rpc.Account
import dexagg.solana.rpc.AccountFilter
import dexagg.solana.rpc.DataSlice
import dexagg.solana.rpc.ScanConsumer
import dexagg.solana.rpc.SolanaRpc
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/** Gets the new pools of the registry, to check their liquidity (architecture.md 7.3 step 4, 7.5). The balance task fills it. */
fun interface NewPoolListener {
    /** Called with pools that were just added to the registry. */
    fun onNewPools(pools: List<PoolKeys>)

    companion object {
        /** Does nothing. */
        val NONE = NewPoolListener { }
    }
}

/** The result of one discovery round, or of one retry of the failed scans. */
data class DiscoveryResult(
    /** The number of pools added to the registry by the scans of this call. */
    val newPools: Int,
    /** The number of pools removed from the registry by this call. */
    val removedPools: Int,
    /** The DEXes whose scan failed in this call. When it is not empty, nothing was removed. */
    val failedDexes: List<String>,
)

/**
 * Discovery (architecture.md 7.3, steps 1 to 4, and the new pools of the stream).
 *
 * A round scans every DEX once with `getProgramAccounts` (the adapter's filter and slice), one after the other, and
 * adds each new pool to the registry and to the [IndexStore]. When all scans of the round are complete, the pools that
 * no scan saw are removed and `last_discovery_at` is saved. If a scan fails, nothing is removed, and only that DEX is
 * scanned again after [retryDelay]; the round ends when the last scan works. New pools go to [newPoolListener].
 *
 * [start] runs a round at the start (or when `last_discovery_at` says it is due) and then every [discoveryInterval],
 * on one own thread; [stop] ends it. A save error is logged at `ERROR`; discovery goes on with its memory data and
 * saves the lost pools again with the next save.
 */
class DiscoveryService(
    private val rpc: SolanaRpc,
    private val adapters: List<DexAdapter>,
    private val registry: PoolRegistry,
    private val store: IndexStore,
    private val clock: Clock,
    private val discoveryInterval: Duration,
    private val newPoolListener: NewPoolListener = NewPoolListener.NONE,
    private val retryDelay: Duration = Duration.ofMinutes(1),
) : AutoCloseable {
    private val log = LoggerFactory.getLogger(DiscoveryService::class.java)
    private val roundLock = Any()
    private val adaptersByProgram: Map<String, DexAdapter> = adapters.associateBy { it.programId.toBase58() }
    private val pendingScans = LinkedHashSet<DexAdapter>()
    private val unsaved = ArrayDeque<StoredPool>()
    private val unsavedLock = Any()
    private var executor: ScheduledExecutorService? = null
    private var retryFuture: ScheduledFuture<*>? = null

    @Volatile
    private var stopped = false

    init {
        require(adapters.isNotEmpty()) { "Discovery needs at least one DEX adapter." }
        require(!discoveryInterval.isNegative && !discoveryInterval.isZero) { "The discovery interval must be above 0." }
    }

    /**
     * Runs a whole round now: one scan for each DEX. Rounds and retries never run at the same time. A round that
     * starts while the scans of an earlier round are still to be repeated replaces that earlier round.
     */
    fun runRound(): DiscoveryResult =
        synchronized(roundLock) {
            registry.startRound()
            pendingScans.clear()
            pendingScans.addAll(adapters)
            scanPending()
        }

    /** Scans again the DEXes whose scan failed in the round. Does nothing when no scan is to be repeated. */
    fun retryFailed(): DiscoveryResult =
        synchronized(roundLock) {
            if (pendingScans.isEmpty()) DiscoveryResult(0, 0, emptyList()) else scanPending()
        }

    /**
     * A pool seen on the stream: adds [address] when it is not in the registry and the DEX that owns [account]
     * accepts it with `decodePool`. The new pool is saved and given to [newPoolListener]. Returns true when it was added.
     */
    fun addFromStream(
        address: String,
        account: Account,
    ): Boolean {
        val adapter = adaptersByProgram[account.owner] ?: return false
        val poolAddress = parseKey(address) ?: return false
        if (registry.contains(poolAddress)) return false
        val owner = parseKey(account.owner) ?: return false
        val static = adapter.decodePool(poolAddress, SolanaAccount(owner, account.data)) ?: return false
        val keys = PoolKeys(poolAddress, adapter.dexName, static.mintA, static.mintB, static.vaultA, static.vaultB)
        if (!registry.add(keys)) return false
        save(listOf(keys))
        notifyListener(listOf(keys))
        return true
    }

    /** Starts the rounds on their own thread. The first round runs at once, or when `last_discovery_at` plus the interval is due. */
    @Synchronized
    fun start() {
        check(executor == null && !stopped) { "Discovery was already started." }
        val scheduler =
            Executors.newSingleThreadScheduledExecutor { task -> Thread(task, "pool-discovery").apply { isDaemon = true } }
        executor = scheduler
        scheduler.schedule({ scheduledRound() }, firstDelay().toMillis(), TimeUnit.MILLISECONDS)
    }

    /** Ends the scheduled rounds and retries. A scan in progress is interrupted. */
    @Synchronized
    fun stop() {
        stopped = true
        val scheduler = executor ?: return
        scheduler.shutdownNow()
        scheduler.awaitTermination(STOP_WAIT_SECONDS, TimeUnit.SECONDS)
    }

    override fun close() = stop()

    private fun firstDelay(): Duration {
        val last =
            try {
                store.getState(IndexStateKeys.LAST_DISCOVERY_AT)?.let { Instant.parse(it) }
            } catch (e: Exception) {
                log.warn("The time of the last discovery could not be read; discovery starts now: {}", e.message)
                null
            } ?: return Duration.ZERO
        val wait = Duration.between(clock.instant(), last.plus(discoveryInterval))
        return if (wait.isNegative) Duration.ZERO else wait
    }

    private fun scheduledRound() {
        if (stopped) return
        cancelRetry()
        try {
            val result = runRound()
            if (result.failedDexes.isNotEmpty()) scheduleRetry()
        } catch (e: Exception) {
            log.error("A discovery round failed: {}", e.toString())
        }
        schedule(discoveryInterval) { scheduledRound() }
    }

    private fun scheduledRetry() {
        if (stopped) return
        try {
            val result = retryFailed()
            if (result.failedDexes.isNotEmpty()) scheduleRetry()
        } catch (e: Exception) {
            log.error("A discovery retry failed: {}", e.toString())
            scheduleRetry()
        }
    }

    @Synchronized
    private fun cancelRetry() {
        retryFuture?.cancel(false)
        retryFuture = null
    }

    @Synchronized
    private fun scheduleRetry() {
        retryFuture = schedule(retryDelay) { scheduledRetry() }
    }

    @Synchronized
    private fun schedule(
        delay: Duration,
        task: () -> Unit,
    ): ScheduledFuture<*>? =
        try {
            if (stopped) null else executor?.schedule(task, delay.toMillis(), TimeUnit.MILLISECONDS)
        } catch (_: RejectedExecutionException) {
            null
        }

    private fun scanPending(): DiscoveryResult {
        var newPools = 0
        val failed = ArrayList<String>()
        for (adapter in pendingScans.toList()) {
            try {
                newPools += scanDex(adapter)
                pendingScans.remove(adapter)
            } catch (e: Exception) {
                // The registry keeps every pool it has; the scan of this DEX is repeated later.
                log.warn("The discovery scan of {} failed and will be repeated: {}", adapter.dexName, e.message)
                failed.add(adapter.dexName)
            }
        }
        if (pendingScans.isNotEmpty() || failed.isNotEmpty()) return DiscoveryResult(newPools, 0, failed)
        val removed = registry.removeUnseen()
        removeFromStore(removed)
        saveLastDiscovery()
        log.info("Discovery round complete: {} new pools, {} removed, {} in the registry.", newPools, removed.size, registry.size)
        return DiscoveryResult(newPools, removed.size, emptyList())
    }

    /** One scan; every new pool goes to the registry, the store, and the listener. Returns the number of new pools. */
    private fun scanDex(adapter: DexAdapter): Int {
        val discovery = adapter.discovery
        val filters = ArrayList<AccountFilter>()
        filters.add(AccountFilter.DataSize(discovery.dataSize.toLong()))
        discovery.typeTag?.let { filters.add(AccountFilter.Memcmp(0, it)) }
        val batch = ArrayList<PoolKeys>(IndexStore.MAX_BATCH)
        var added = 0

        fun flush() {
            if (batch.isEmpty()) return
            val pools = batch.toList()
            batch.clear()
            save(pools)
            notifyListener(pools)
        }
        val consumer =
            object : ScanConsumer {
                override fun onAccount(
                    address: String,
                    account: Account,
                ) {
                    val poolAddress = parseKey(address) ?: return
                    val keys = adapter.decodeKeys(poolAddress, account.data) ?: return
                    if (registry.add(keys)) {
                        added++
                        batch.add(keys)
                        if (batch.size >= IndexStore.MAX_BATCH) flush()
                    }
                }

                override fun onRestart() {
                    registry.forgetSeen(adapter.dexName)
                }
            }
        try {
            rpc.getProgramAccounts(
                adapter.programId.toBase58(),
                filters,
                DataSlice(discovery.sliceOffset, discovery.sliceLength),
                consumer,
            )
        } finally {
            // Pools found before a failure are real pools: keep and save them.
            flush()
        }
        return added
    }

    private fun parseKey(text: String): Pubkey? =
        try {
            Pubkey.fromBase58(text)
        } catch (_: InvalidPubkeyException) {
            null
        }

    private fun save(keys: List<PoolKeys>) {
        val stored = keys.map { StoredPool(it.address, it.dex, it.mintA, it.mintB, it.vaultA, it.vaultB) }
        synchronized(unsavedLock) {
            val all = ArrayList<StoredPool>(unsaved.size + stored.size)
            all.addAll(unsaved)
            all.addAll(stored)
            try {
                store.savePools(all)
                unsaved.clear()
            } catch (e: IndexStoreException) {
                log.error("New pools could not be saved; the next save tries again: {}", e.message)
                stored.forEach { if (unsaved.size < MAX_UNSAVED) unsaved.addLast(it) }
            }
        }
    }

    private fun removeFromStore(removed: List<Pubkey>) {
        try {
            removed.chunked(IndexStore.MAX_BATCH).forEach { store.removePools(it) }
        } catch (e: IndexStoreException) {
            log.error("Removed pools could not be deleted from the saved data: {}", e.message)
        }
    }

    private fun saveLastDiscovery() {
        try {
            store.setState(IndexStateKeys.LAST_DISCOVERY_AT, clock.instant().toString())
        } catch (e: IndexStoreException) {
            log.error("The time of the last discovery could not be saved: {}", e.message)
        }
    }

    private fun notifyListener(pools: List<PoolKeys>) {
        try {
            newPoolListener.onNewPools(pools)
        } catch (e: Exception) {
            log.error("The check of new pools failed: {}", e.toString())
        }
    }

    private companion object {
        const val STOP_WAIT_SECONDS = 5L
        const val MAX_UNSAVED = 100_000
    }
}
