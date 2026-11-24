package dexagg.solana.indexer.price

import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.indexer.registry.PoolRegistry
import dexagg.solana.indexer.store.Saver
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
 * What a finished price round tells the other parts of the indexer (architecture.md 7.5). It holds no price value: it
 * names the tokens that have a price, the tokens that got one for the first time, the pools a source could come from,
 * and the tokens whose decimals are still missing. Internal: prices stay inside the indexer (FX-5).
 */
internal class PriceRoundSummary(
    /** Every token with a price now, the anchor mints included. */
    val pricedTokens: Set<Pubkey>,
    /** Tokens that have a price now and had none after the round before; the balance reader reads their vaults. */
    val newlyPriced: List<Pubkey>,
    /** Pools whose pool account is read for the spot price (architecture.md 7.5). */
    val sourceCandidates: List<Pubkey>,
    /** Tokens whose mint data a price needed and did not have. */
    val missingDecimals: Set<Pubkey>,
)

/** Told when a price round ended (architecture.md 7.5). Internal: prices stay inside the indexer. */
internal fun interface PriceRoundListener {
    fun onRound(summary: PriceRoundSummary)
}

/**
 * Computes prices, liquidity, and the indexed set every [priceInterval] (architecture.md 7.4), from the registry
 * only, with no RPC call. A run sets the indexed flag of the pools that join or leave, in the registry, and notes the
 * change to the [saver] (architecture.md 7.10, ADR-019); it writes nothing to the saved data itself. It tells
 * [listener] the same change. Prices stay inside this class: nothing public gives a price (FX-5).
 *
 * [start] runs once at once and then every [priceInterval], on one own thread; [stop] ends it.
 */
class PriceRunner(
    private val registry: PoolRegistry,
    private val saver: Saver,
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
    private var stopped = false
    private var lastCount = -1

    /** The tokens with a price after the last run, the anchor mints at start. */
    @Volatile
    private var pricedTokens: Set<Pubkey> = anchorMints.toSet()

    /** The tokens with a price after the run before the last one, to find the newly priced ones. */
    private var pricedBefore: Set<Pubkey> = pricedTokens

    private var roundListener: PriceRoundListener? = null

    /** The time the last run ended, by the clock, or `null` before the first run. */
    @Volatile
    var lastRunAt: Instant? = null
        private set

    /** The number of runs that ended. For tests and logs. */
    @Volatile
    internal var runCount: Long = 0L
        private set

    init {
        require(!priceInterval.isNegative && !priceInterval.isZero) { "The price interval must be above 0." }
        require(liquidityLimitUsd.signum() >= 0) { "The liquidity limit must not be negative." }
    }

    /** Computes now. Runs never overlap. */
    fun runOnce(): PriceRunResult = run(announceNewPrices = true)

    /**
     * The price run of restart step 3 (architecture.md 7.8, ADR-025). It computes the prices and the indexed set from
     * the loaded amounts and spot prices, in the same way as [runOnce], with one difference: the tokens it prices count
     * as priced before. So the balance reader starts no "New price" read for them (7.5), and the vaults of the
     * liquidity checks and of the full read are not held up behind those reads (7.9). Its source candidates and its
     * missing decimals are named as usual. The next run names as newly priced only the tokens that had no price after
     * this run.
     */
    fun runOnceAtRestartStep3(): PriceRunResult = run(announceNewPrices = false)

    private fun run(announceNewPrices: Boolean): PriceRunResult =
        synchronized(runLock) {
            val result = book.compute()
            result.joined.forEach { registry.setIndexed(it, true) }
            result.left.forEach { registry.setIndexed(it, false) }
            saver.noteIndexedFlags(result.joined)
            saver.noteIndexedFlags(result.left)
            logCount(result.indexedCount)
            if (result.joined.isNotEmpty() || result.left.isNotEmpty()) notifyListener(result.joined, result.left)
            // Restart step 3: the tokens it prices count as priced before (ADR-025), so it names none as newly priced.
            val newly = if (announceNewPrices) result.pricedTokens - pricedBefore else emptySet()
            pricedBefore = result.pricedTokens
            pricedTokens = result.pricedTokens
            lastRunAt = clock.instant()
            runCount++
            notifyRoundListener(PriceRoundSummary(result.pricedTokens, newly.toList(), result.sourceCandidates, result.missingDecimals))
            PriceRunResult(result.joined, result.left, result.indexedCount, result.missingDecimals)
        }

    /** Told about every finished price round; the balance reader reads the vaults and mints a price needs (7.5). */
    internal fun setRoundListener(listener: PriceRoundListener) {
        roundListener = listener
    }

    /** The tokens with a price after the last run, the anchor mints at start. */
    internal fun pricedTokens(): Set<Pubkey> = pricedTokens

    /**
     * Starts the runs on their own thread. Once. A runner that was stopped before, or that starts while another
     * thread stops it, starts nothing: `stop()` ends every schedule (architecture.md 7.1).
     */
    @Synchronized
    fun start() {
        check(executor == null && !stopped) { "The price runner was already started or stopped." }
        val scheduler = Executors.newSingleThreadScheduledExecutor { task -> Thread(task, "price-book").apply { isDaemon = true } }
        executor = scheduler
        scheduler.scheduleWithFixedDelay(::scheduledRun, 0, priceInterval.toMillis(), TimeUnit.MILLISECONDS)
    }

    /**
     * Ends the runs. A `start()` after it starts nothing. When a run is in progress, it returns only after that run
     * ends, so no run happens after it returns.
     */
    @Synchronized
    fun stop() {
        stopped = true
        val scheduler = executor ?: return
        executor = null
        scheduler.shutdownNow()
        scheduler.awaitTermination(STOP_WAIT_SECONDS, TimeUnit.SECONDS)
        // Wait for a run that already started; no new run can start now.
        synchronized(runLock) {}
    }

    override fun close() = stop()

    private fun scheduledRun() {
        if (stopped) return
        try {
            runOnce()
        } catch (e: Exception) {
            log.error("A price run failed: {}", e.toString())
        }
    }

    private fun logCount(count: Int) {
        val before = lastCount
        lastCount = count
        if (before < 0 || count == before) return
        if (abs(count - before) * PERCENT > before) log.info("The number of indexed pools changed from {} to {}.", before, count)
    }

    private fun notifyRoundListener(summary: PriceRoundSummary) {
        val listener = roundListener ?: return
        try {
            listener.onRound(summary)
        } catch (e: Exception) {
            log.error("The check of a price round failed: {}", e.toString())
        }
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
