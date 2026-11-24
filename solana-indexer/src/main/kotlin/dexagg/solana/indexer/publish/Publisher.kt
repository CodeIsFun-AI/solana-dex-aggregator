package dexagg.solana.indexer.publish

import dexagg.core.market.MarketSnapshot
import dexagg.core.market.MarketStore
import dexagg.core.market.Pool
import dexagg.core.market.PoolId
import dexagg.core.market.QuoteResult
import dexagg.core.market.Token
import dexagg.core.market.TokenId
import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.keys.SolanaChainRules
import dexagg.solana.indexer.indexed.IndexedPoolData
import dexagg.solana.indexer.indexed.IndexedPoolView
import dexagg.solana.indexer.registry.PoolRegistry
import dexagg.solana.indexer.store.StoredToken
import dexagg.solana.rpc.LiveStreamSession
import dexagg.solana.rpc.PoolChangeStream
import org.slf4j.LoggerFactory
import java.math.BigInteger
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * A pool as one market snapshot shows it (architecture.md 5.2, 7.7).
 *
 * [built] is the pool the DEX adapter built. [quote] passes to it, after checking the data time the publisher computed:
 * it returns [QuoteResult.NotEnoughLiquidity] when the data time is `null`, as 5.2 says. A saved pool has no [built]
 * and a `null` data time, so its quote always returns [QuoteResult.NotEnoughLiquidity].
 *
 * The object is immutable, so it is safe for many threads.
 */
class PublishedPool(
    private val built: Pool?,
    override val id: PoolId,
    override val dex: String,
    override val tokenA: TokenId,
    override val tokenB: TokenId,
    override val dataTime: Instant?,
) : Pool {
    override fun quote(
        input: TokenId,
        amountIn: BigInteger,
    ): QuoteResult {
        if (dataTime == null || built == null) return QuoteResult.NotEnoughLiquidity
        return built.quote(input, amountIn)
    }
}

/**
 * Publishes a new market snapshot every `publish-interval` (architecture.md 7.7, ADR-012).
 *
 * Each publish:
 *
 * 1. takes the live sessions at the time of the [clock] from [stream] (`status(now)`, 4.7 rule 6);
 * 2. gives every indexed pool a data time (5.4): the later of its read time and the newest `Slot` received time of a
 *    live session whose `liveSince` is at or before that read time; while a change of the pool waits to be read, the
 *    slot part does not count, but the data time is still never older than the read time of the build;
 * 3. wraps each built `Pool` with that data time, or makes a saved pool from the registry data with a `null` data time
 *    ([IndexedPoolData.NoDataYet]);
 * 4. builds a [MarketSnapshot] from the indexed pools and their tokens and publishes it into [marketStore].
 *
 * A pool whose entry is [IndexedPoolData.Failed] is not published. A pool whose token data is not known yet is not
 * published either, because a [Token] needs its symbol and decimals (7.7 "Token data"). A built pool always has that
 * data, so a missing one is a defect: it logs one `WARN` line per token, once. A pool with no build yet may wait for
 * it, for example until its catch-up reads the mints: this is expected, so it logs one `DEBUG` line per token, once,
 * and never a `WARN` line. The two lines are counted apart, so a token first seen at `DEBUG` still gets its `WARN`
 * line when a built pool later misses it.
 *
 * A data time never moves back (5.4 example): when a live session that confirmed a quiet pool is lost, the pool keeps
 * its last data time until it is read again. [lastDataTimes] holds the data time of each pool in the last snapshot for
 * this.
 *
 * The publisher only reads [views], the registry, the token data, and the stream: it changes no other part. It can be
 * started early (for example at the very first start, 7.8): [start] starts the schedule, but no snapshot is published
 * until [startPublishing] is called. Every publish runs on one thread, and [publishNow] may be called by tests with a
 * moved clock.
 */
class Publisher(
    private val views: () -> List<IndexedPoolView>,
    private val registry: PoolRegistry,
    private val tokenData: (Pubkey) -> StoredToken?,
    private val stream: PoolChangeStream,
    private val marketStore: MarketStore,
    private val clock: Clock,
    private val publishInterval: Duration = Duration.ofSeconds(1),
) : AutoCloseable {
    private val log = LoggerFactory.getLogger(Publisher::class.java)

    @Volatile
    private var started = false

    @Volatile
    private var stopped = false

    @Volatile
    private var publishing = false

    @Volatile
    private var scheduler: ScheduledExecutorService? = null

    /** The data time of each pool in the last snapshot: a data time never moves back (5.4 example). */
    private var lastDataTimes: Map<PoolId, Instant> = emptyMap()

    /** Tokens of a built pool whose missing data logged its `WARN` line, so that it logs once and not per publish. */
    private val warnedMissingTokens = HashSet<String>()

    /** Tokens of a pool with no build yet whose missing data logged its `DEBUG` line, so that it logs once. */
    private val debuggedMissingTokens = HashSet<String>()

    init {
        require(!publishInterval.isNegative && !publishInterval.isZero) { "The publish interval must be above 0." }
    }

    /** Starts the schedule. No snapshot is published until [startPublishing]. Once. */
    @Synchronized
    fun start() {
        check(!started && !stopped) { "The publisher was already started or stopped." }
        started = true
        val executor =
            Executors.newSingleThreadScheduledExecutor { task -> Thread(task, "publisher").apply { isDaemon = true } }
        scheduler = executor
        executor.scheduleWithFixedDelay(::tickSafely, publishInterval.toMillis(), publishInterval.toMillis(), TimeUnit.MILLISECONDS)
        log.info("The publisher started; it publishes when the indexer starts it.")
    }

    /**
     * Starts publishing: builds and publishes one snapshot now, and every `publish-interval` after it (7.7). The
     * indexer calls it at the step of 7.8 where the snapshot must appear.
     */
    @Synchronized
    fun startPublishing() {
        check(!stopped) { "The publisher was stopped." }
        publishing = true
        publishNow()
    }

    /** One step of the schedule: publishes when publishing was started. Tests call it with a moved clock. */
    internal fun tick() {
        if (stopped || !publishing) return
        publishNow()
    }

    /**
     * Builds a snapshot now and publishes it (architecture.md 7.7). Tests call it with a moved clock. It does nothing
     * after [stop], and one call runs at a time.
     */
    @Synchronized
    fun publishNow() {
        if (stopped) return
        val now = clock.instant()
        val sessions = stream.status(now)
        val currentViews = views()
        val pools = ArrayList<Pool>(currentViews.size)
        val tokens = HashMap<TokenId, Token>(currentViews.size * 2)
        val nextDataTimes = HashMap<PoolId, Instant>(currentViews.size)
        for (view in currentViews) {
            when (val data = view.data) {
                is IndexedPoolData.Built -> {
                    if (!addToken(tokens, data.pool.tokenA, poolHasBuild = true) ||
                        !addToken(tokens, data.pool.tokenB, poolHasBuild = true)
                    ) {
                        continue
                    }
                    val dataTime = dataTimeOf(data.pool.id, view.changeWaits, data.readTime, sessions)
                    pools.add(PublishedPool(data.pool, data.pool.id, data.pool.dex, data.pool.tokenA, data.pool.tokenB, dataTime))
                    nextDataTimes[data.pool.id] = dataTime
                }

                IndexedPoolData.NoDataYet -> {
                    // A saved pool (7.7): tokens and DEX from the saved data, and no data time.
                    val saved = registry.get(view.address) ?: continue
                    val id = PoolId(SolanaChainRules.CHAIN, view.address.toBase58())
                    val tokenA = TokenId(SolanaChainRules.CHAIN, saved.mintA.toBase58())
                    val tokenB = TokenId(SolanaChainRules.CHAIN, saved.mintB.toBase58())
                    if (!addToken(tokens, tokenA, poolHasBuild = false) ||
                        !addToken(tokens, tokenB, poolHasBuild = false)
                    ) {
                        continue
                    }
                    pools.add(PublishedPool(null, id, saved.dex, tokenA, tokenB, null))
                }

                is IndexedPoolData.Failed -> {
                    Unit
                }
            }
        }
        lastDataTimes = nextDataTimes
        marketStore.publish(MarketSnapshot(pools, tokens))
    }

    /** Ends the schedule. After it, no snapshot is published. */
    @Synchronized
    fun stop() {
        if (stopped) return
        stopped = true
        publishing = false
        val executor = scheduler
        scheduler = null
        executor?.shutdownNow()
        log.info("The publisher stopped.")
    }

    override fun close() = stop()

    /**
     * The data time of one built pool by 5.4. While a change waits, the slot part does not count, but the data time is
     * never older than the read time of the build in the view: the later of that read time and the data time from the
     * last snapshot. Otherwise the data time is the later of the read time and the newest slot received time of a
     * session live since at or before the read time. It never moves back (5.4 example).
     */
    private fun dataTimeOf(
        poolId: PoolId,
        changeWaits: Boolean,
        readTime: Instant,
        sessions: List<LiveStreamSession>,
    ): Instant {
        val previous = lastDataTimes[poolId]
        if (changeWaits) return if (previous != null && previous.isAfter(readTime)) previous else readTime
        val newestSlot =
            sessions
                .asSequence()
                .filter { !it.liveSince.isAfter(readTime) }
                .map { it.lastSlotAt }
                .maxOrNull()
        val advanced = if (newestSlot != null && newestSlot.isAfter(readTime)) newestSlot else readTime
        return if (previous != null && previous.isAfter(advanced)) previous else advanced
    }

    /**
     * Puts the token of [id] into [tokens]; false when its chain data is not known yet (6.2, 7.10). [poolHasBuild]
     * says whether the pool that needs it has a built `Pool`, which decides the log level of 7.7 "Token data".
     */
    private fun addToken(
        tokens: MutableMap<TokenId, Token>,
        id: TokenId,
        poolHasBuild: Boolean,
    ): Boolean {
        if (tokens.containsKey(id)) return true
        val mint = Pubkey.fromBase58OrNull(id.address) ?: return false
        val stored = tokenData(mint) ?: return logMissingToken(id, poolHasBuild)
        tokens[id] = Token(id, stored.symbol, stored.decimals)
        return true
    }

    /**
     * Logs the missing token data of [id] once, at the level 7.7 "Token data" asks for: a built pool always has the
     * mint data, so a missing one is a defect and logs `WARN`; a pool with no build yet may wait for it, so it logs
     * `DEBUG`. The two lines are counted apart: a `DEBUG` line does not hide a later `WARN` line.
     */
    private fun logMissingToken(
        id: TokenId,
        poolHasBuild: Boolean,
    ): Boolean {
        if (poolHasBuild) {
            if (warnedMissingTokens.add(id.address)) {
                log.warn("The token {} is not published: its chain data is not read yet.", id.address)
            }
        } else if (debuggedMissingTokens.add(id.address)) {
            log.debug("The token {} is not published yet: its chain data is not read yet.", id.address)
        }
        return false
    }

    private fun tickSafely() {
        try {
            tick()
        } catch (e: Exception) {
            log.error("A publish failed: {}", e.toString())
        }
    }
}
