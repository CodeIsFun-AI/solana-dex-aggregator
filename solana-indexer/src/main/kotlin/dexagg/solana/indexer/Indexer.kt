package dexagg.solana.indexer

import dexagg.core.market.MarketStore
import dexagg.solana.dex.keys.Network
import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.pool.DexAdapter
import dexagg.solana.indexer.balance.BalanceReader
import dexagg.solana.indexer.balance.TokenData
import dexagg.solana.indexer.discovery.DiscoveryService
import dexagg.solana.indexer.discovery.NewPoolListener
import dexagg.solana.indexer.indexed.IndexedPoolData
import dexagg.solana.indexer.indexed.IndexedPools
import dexagg.solana.indexer.indexed.LiveSessionSource
import dexagg.solana.indexer.price.IndexedSetListener
import dexagg.solana.indexer.price.PriceRunner
import dexagg.solana.indexer.publish.Publisher
import dexagg.solana.indexer.read.ReadQueue
import dexagg.solana.indexer.registry.PoolRegistry
import dexagg.solana.indexer.store.IndexStateKeys
import dexagg.solana.indexer.store.IndexStore
import dexagg.solana.indexer.store.Saver
import dexagg.solana.rpc.PoolChangeStream
import dexagg.solana.rpc.SolanaRpc
import dexagg.solana.rpc.StreamEvent
import org.slf4j.LoggerFactory
import java.math.BigDecimal
import java.time.Clock
import java.time.Duration

/**
 * The settings the indexer needs (architecture.md 3.1). `app` maps them from the Spring settings.
 *
 * [anchorMints] are the tokens that count as one US dollar (PD-17). The stream settings are not here: `app` builds the
 * stream pool itself.
 */
data class IndexerSettings(
    val anchorMints: List<Pubkey>,
    val liquidityLimitUsd: BigDecimal = BigDecimal("10000"),
    val fullReadTime: Duration = Duration.ofMinutes(20),
    val discoveryInterval: Duration = Duration.ofHours(6),
    val registrySweepTime: Duration = Duration.ofHours(24),
    val priceInterval: Duration = Duration.ofSeconds(60),
    val publishInterval: Duration = Duration.ofSeconds(1),
    val readConcurrency: Int = 6,
)

/**
 * The indexer (architecture.md 7.8): it starts and restarts the parts of the module, wires them, routes the stream,
 * and stops them. It is the one place that knows the start and restart order of 7.8.
 *
 * **Very first start** (the store says the first indexing never ended): start the stream, run the discovery scan, run
 * the balance first pass, then start the price schedule and the sweep and let discovery's new pools go to the balance
 * reader, catch up every indexed pool, then publish, note `first_indexing_ended_at`, flush the saver, and start the
 * discovery schedule.
 *
 * **Restart**: load the registry, the tokens (into the [TokenData] that fills prices and snapshots, 7.7), and the
 * indexed set; publish the saved pools at once; compute prices and the indexed set from the loaded amounts (the
 * tokens priced there count as priced before, so they get no "New price" read: ADR-025); then start the stream and the
 * catch-up; then the price schedule and the sweep; then discovery.
 *
 * **Stop**: end every schedule, close the stream, flush the saver once, and stop it.
 *
 * Stream routing (7.3): an unknown address goes to [DiscoveryService.addFromStream]; a registry pool whose indexed
 * flag is set goes to [IndexedPools.onAccountChanged] only (never to a liquidity check); any other registry pool goes
 * to [BalanceReader.onPoolChanged]. The received time of the stream message is passed on (5.4).
 *
 * The parts are created here so that their links are always wired: the [PriceRunner] gets an [IndexedSetListener] that
 * forwards to the [IndexedPools], and the [IndexedPools] gets that same [PriceRunner] (R1-2 of SOLANADEXA-105). The
 * publisher reads the same [TokenData] the other parts fill (7.7 "Token data").
 *
 * [start] reads `first_indexing_ended_at` at once, so a store that cannot be read stops the start; then it runs the
 * start order on its own thread, so that a long first pass never blocks the service start. [stop] may be called from
 * another thread at any time.
 */
class Indexer(
    private val store: IndexStore,
    private val rpc: SolanaRpc,
    private val stream: PoolChangeStream,
    private val adapters: List<DexAdapter>,
    private val marketStore: MarketStore,
    private val clock: Clock,
    private val settings: IndexerSettings,
    /** The network whose program addresses and vault authorities the parts use (architecture.md 13.2). */
    private val network: Network = Network.MAINNET,
    /** How long the very first start waits before it scans a failed DEX again (7.8 step 2); fixed in code. */
    private val discoveryRetryDelay: Duration = Duration.ofMinutes(1),
) : AutoCloseable {
    private val log = LoggerFactory.getLogger(Indexer::class.java)

    internal val registry = PoolRegistry()
    internal val saver = Saver(registry, store, clock)
    internal val tokenData = TokenData(saver, clock)
    internal val readQueue = ReadQueue(rpc, clock, settings.readConcurrency)

    /** The indexed pools, set once the price runner exists, so the runner's listener can reach them. */
    @Volatile
    private var indexedPoolsLink: IndexedPools? = null

    internal val priceRunner: PriceRunner =
        PriceRunner(
            registry = registry,
            saver = saver,
            clock = clock,
            anchorMints = settings.anchorMints.toSet(),
            liquidityLimitUsd = settings.liquidityLimitUsd,
            priceInterval = settings.priceInterval,
            decimals = tokenData,
            listener = IndexedSetListener { joined, left -> indexedPoolsLink?.onChange(joined, left) },
        )

    internal val indexedPools: IndexedPools =
        IndexedPools(
            registry = registry,
            readQueue = readQueue,
            tokenData = tokenData,
            saver = saver,
            clock = clock,
            adapters = adapters,
            fullReadTime = settings.fullReadTime,
            liveSessions = LiveSessionSource.of(stream),
            priceRunner = priceRunner,
        )

    /** True once discovery's new pools may go to the balance reader (7.3 step 4). */
    @Volatile
    private var forwardNewPools = false

    internal val balanceReader: BalanceReader =
        BalanceReader(
            rpc = rpc,
            registry = registry,
            readQueue = readQueue,
            priceRunner = priceRunner,
            tokenData = tokenData,
            saver = saver,
            clock = clock,
            adapters = adapters,
            anchorMints = settings.anchorMints,
            sweepTime = settings.registrySweepTime,
            network = network,
        )

    internal val discovery: DiscoveryService =
        DiscoveryService(
            rpc = rpc,
            adapters = adapters,
            registry = registry,
            store = store,
            saver = saver,
            clock = clock,
            discoveryInterval = settings.discoveryInterval,
            newPoolListener = NewPoolListener { pools -> if (forwardNewPools) balanceReader.onNewPools(pools) },
            retryDelay = discoveryRetryDelay,
        )

    internal val publisher: Publisher =
        Publisher(
            views = indexedPools::view,
            registry = registry,
            tokenData = tokenData::get,
            stream = stream,
            marketStore = marketStore,
            clock = clock,
            publishInterval = settings.publishInterval,
        )

    @Volatile
    private var started = false

    @Volatile
    private var stopped = false

    @Volatile
    private var startThread: Thread? = null

    init {
        indexedPoolsLink = indexedPools
    }

    /**
     * Starts the indexer: it reads `first_indexing_ended_at` now, then runs the start order of 7.8 on its own thread.
     * A store that cannot be read throws here, so the service does not start (architecture.md 11).
     */
    @Synchronized
    fun start() {
        check(!started && !stopped) { "The indexer was already started or stopped." }
        val firstIndexingEndedAt = store.getState(IndexStateKeys.FIRST_INDEXING_ENDED_AT)
        started = true
        val thread = Thread({ runStart(firstIndexingEndedAt) }, THREAD_NAME).apply { isDaemon = true }
        startThread = thread
        thread.start()
    }

    /** Ends every schedule, closes the stream, flushes the saved data once, and stops the saver (7.8). */
    @Synchronized
    fun stop() {
        if (stopped) return
        stopped = true
        startThread?.interrupt()
        stopQuietly("discovery") { discovery.stop() }
        stopQuietly("indexed pools") { indexedPools.stop() }
        stopQuietly("balance reader") { balanceReader.stop() }
        stopQuietly("price runner") { priceRunner.stop() }
        stopQuietly("publisher") { publisher.stop() }
        stopQuietly("stream") { stream.close() }
        stopQuietly("read queue") { readQueue.stop() }
        startThread?.join(STOP_JOIN_MILLIS)
        stopQuietly("saver flush") { saver.flush() }
        stopQuietly("saver") { saver.stop() }
        log.info("The indexer stopped.")
    }

    override fun close() = stop()

    /**
     * One stream event: an unknown address goes to discovery; an indexed registry pool goes to its change read only;
     * any other registry pool goes to a liquidity check (architecture.md 7.3).
     */
    fun onStreamEvent(event: StreamEvent) {
        if (stopped) return
        if (event !is StreamEvent.AccountChanged) return
        try {
            val address = Pubkey.fromBase58OrNull(event.address) ?: return
            val pool = registry.get(address)
            when {
                pool == null -> {
                    discovery.addFromStream(event.address, event.account)
                }

                pool.indexed -> {
                    indexedPools.onAccountChanged(address, event.slot, event.account, event.receivedAt)
                }

                else -> {
                    balanceReader.onPoolChanged(address, event.account)
                }
            }
        } catch (e: Exception) {
            if (!stopped) log.warn("A stream change could not be used: {}", e.toString())
        }
    }

    // ---- Start order (7.8) ----

    private fun runStart(firstIndexingEndedAt: String?) {
        try {
            saver.start()
            publisher.start()
            readQueue.start()
            if (firstIndexingEndedAt == null) firstStart() else restart()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: Exception) {
            if (!stopped) log.error("The indexer start failed: {}", e.toString())
        }
    }

    /** Very first start, 7.8 steps 1 to 5. */
    private fun firstStart() {
        log.info("The first indexing started.")
        stream.start()
        // Step 2: a DEX whose scan failed is scanned again every discoveryRetryDelay until it works (7.8 step 2, 7.3).
        var scans = discovery.runRound()
        while (!stopped && scans.failedDexes.isNotEmpty()) {
            log.info(
                "The first discovery scan waits {}; it is tried again in {}.",
                scans.failedDexes.joinToString(),
                discoveryRetryDelay,
            )
            if (!pause(discoveryRetryDelay)) return
            scans = discovery.retryFailed()
        }
        if (stopped) return
        balanceReader.runFirstPass()
        if (stopped) return
        // After the first pass: the schedules of the price runner and the sweep, then discovery's new pools.
        priceRunner.start()
        balanceReader.start()
        forwardNewPools = true
        indexedPools.start()
        indexedPools.tick()
        awaitIndexedPoolsBuilt()
        if (stopped) return
        publisher.startPublishing()
        saver.noteState(IndexStateKeys.FIRST_INDEXING_ENDED_AT, clock.instant().toString())
        if (!saver.flush()) {
            log.warn("The end of the first indexing waits for the saved data store; the saver keeps trying.")
        }
        discovery.start()
        log.info(
            "The first indexing ended: {} pools in the registry, {} indexed pools, {} tokens.",
            registry.size,
            indexedPools.view().size,
            tokenData.size,
        )
    }

    /** Restart, 7.8 steps 1 to 5. */
    private fun restart() {
        store.loadPools { registry.restore(it) }
        store.loadTokens().forEach { tokenData.restore(it) }
        indexedPools.load()
        // Discovery's new pools go to the balance reader from step 1 of a restart.
        forwardNewPools = true
        log.info(
            "The restart loaded {} pools, {} indexed pools, {} tokens.",
            registry.size,
            indexedPools.view().size,
            tokenData.size,
        )
        publisher.startPublishing()
        // Step 3: prices and the indexed set first, so the catch-up refreshes see every priced token (7.6). The tokens
        // priced here count as priced before, so their vaults get no "New price" read (7.5, ADR-025).
        priceRunner.runOnceAtRestartStep3()
        if (stopped) return
        stream.start()
        indexedPools.start()
        indexedPools.tick()
        // Step 4: the price schedule and the sweep.
        priceRunner.start()
        balanceReader.start()
        // Step 5: discovery only when its interval is due (the discovery part decides).
        discovery.start()
    }

    /** Waits [delay], or less when the indexer is stopped. Returns false when it was stopped. */
    private fun pause(delay: Duration): Boolean {
        try {
            Thread.sleep(delay.toMillis())
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            return false
        }
        return !stopped
    }

    /** Waits until every indexed pool is built or has failed (7.8 very first start step 5). */
    private fun awaitIndexedPoolsBuilt() {
        while (!stopped) {
            val noDataYet = indexedPools.view().any { it.data == IndexedPoolData.NoDataYet }
            if (!noDataYet) return
            try {
                Thread.sleep(BUILD_POLL_MILLIS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
        }
    }

    private fun stopQuietly(
        what: String,
        block: () -> Unit,
    ) {
        try {
            block()
        } catch (e: Exception) {
            log.warn("Stopping the {} failed: {}", what, e.toString())
        }
    }

    private companion object {
        const val THREAD_NAME = "indexer-start"
        const val BUILD_POLL_MILLIS = 100L
        const val STOP_JOIN_MILLIS = 5_000L
    }
}
