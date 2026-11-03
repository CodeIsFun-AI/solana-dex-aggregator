package dexagg.solana.indexer.price

import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.indexer.registry.PoolRegistry
import dexagg.solana.indexer.store.IndexStore
import dexagg.solana.indexer.store.IndexStoreException
import org.slf4j.LoggerFactory
import java.math.BigDecimal
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/** Told when the indexed set changes (architecture.md 7.4). It gets no price. */
fun interface IndexedSetListener {
    /** [joined] pools are now above the liquidity limit; [left] pools are not. */
    fun onChange(
        joined: List<Pubkey>,
        left: List<Pubkey>,
    )

    companion object {
        /** Ignores every change. */
        val NONE = IndexedSetListener { _, _ -> }
    }
}

/** What one run of [PriceRunner] changed. It holds no price. */
data class PriceRunResult(
    val joined: List<Pubkey>,
    val left: List<Pubkey>,
    val indexedCount: Int,
    /** Tokens whose decimals were needed for a price and are not known yet. */
    val missingDecimals: Set<Pubkey>,
)

/**
 * Computes prices, liquidity, and the indexed set every [priceInterval] (architecture.md 7.4), from the registry
 * only, with no RPC call. A run sets the indexed flag of the pools that join or leave, in the registry and in the
 * saved data, and tells [listener]. Prices stay inside this class: nothing public gives a price (FX-5).
 *
 * [start] runs once at once and then every [priceInterval], on one own thread; [stop] ends it.
 */
class PriceRunner(
    private val registry: PoolRegistry,
    private val store: IndexStore,
    private val clock: Clock,
    private val anchorMints: Set<Pubkey>,
    private val liquidityLimitUsd: BigDecimal,
    private val priceInterval: Duration,
    private val decimals: MintDecimals,
    private val listener: IndexedSetListener = IndexedSetListener.NONE,
) : AutoCloseable {
    private val log = LoggerFactory.getLogger(PriceRunner::class.java)
    private val book = PriceBook(registry, anchorMints, liquidityLimitUsd, decimals)
    private val runLock = Any()
    private var executor: ScheduledExecutorService? = null
    private var lastCount = -1

    /** The time the last run ended, by the clock, or `null` before the first run. */
    @Volatile
    var lastRunAt: Instant? = null
        private set

    init {
        require(!priceInterval.isNegative && !priceInterval.isZero) { "The price interval must be above 0." }
        require(liquidityLimitUsd.signum() >= 0) { "The liquidity limit must not be negative." }
    }

    /** Computes now. Runs never overlap. */
    fun runOnce(): PriceRunResult =
        synchronized(runLock) {
            val result = book.compute()
            result.joined.forEach { registry.setIndexed(it, true) }
            result.left.forEach { registry.setIndexed(it, false) }
            saveFlags(result.joined, true)
            saveFlags(result.left, false)
            logCount(result.indexedCount)
            if (result.joined.isNotEmpty() || result.left.isNotEmpty()) notifyListener(result.joined, result.left)
            lastRunAt = clock.instant()
            PriceRunResult(result.joined, result.left, result.indexedCount, result.missingDecimals)
        }

    /** Starts the runs on their own thread. */
    @Synchronized
    fun start() {
        check(executor == null) { "The price runner was already started." }
        val scheduler = Executors.newSingleThreadScheduledExecutor { task -> Thread(task, "price-book").apply { isDaemon = true } }
        executor = scheduler
        scheduler.scheduleWithFixedDelay(::scheduledRun, 0, priceInterval.toMillis(), TimeUnit.MILLISECONDS)
    }

    /** Ends the runs. */
    @Synchronized
    fun stop() {
        val scheduler = executor ?: return
        scheduler.shutdownNow()
        scheduler.awaitTermination(STOP_WAIT_SECONDS, TimeUnit.SECONDS)
    }

    override fun close() = stop()

    private fun scheduledRun() {
        try {
            runOnce()
        } catch (e: Exception) {
            log.error("A price run failed: {}", e.toString())
        }
    }

    private fun saveFlags(
        pools: List<Pubkey>,
        indexed: Boolean,
    ) {
        try {
            pools.chunked(IndexStore.MAX_BATCH).forEach { store.setIndexed(it, indexed) }
        } catch (e: IndexStoreException) {
            log.error("The indexed flag of {} pools could not be saved: {}", pools.size, e.message)
        }
    }

    private fun logCount(count: Int) {
        val before = lastCount
        lastCount = count
        if (before < 0 || count == before) return
        if (abs(count - before) * PERCENT > before) log.info("The number of indexed pools changed from {} to {}.", before, count)
    }

    private fun notifyListener(
        joined: List<Pubkey>,
        left: List<Pubkey>,
    ) {
        try {
            listener.onChange(joined, left)
        } catch (e: Exception) {
            log.error("The check of the indexed set change failed: {}", e.toString())
        }
    }

    private companion object {
        const val STOP_WAIT_SECONDS = 5L
        const val PERCENT = 100
    }
}
