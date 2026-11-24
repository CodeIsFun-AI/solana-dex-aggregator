package dexagg.solana.indexer.indexed

import dexagg.core.market.Pool
import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.pool.BuildContext
import dexagg.solana.dex.pool.BuildResult
import dexagg.solana.dex.pool.DexAdapter
import dexagg.solana.dex.pool.PoolKeys
import dexagg.solana.dex.pool.PoolStatic
import dexagg.solana.dex.pool.SolanaAccount
import dexagg.solana.dex.pool.SolanaPool
import dexagg.solana.dex.token.MetaplexMetadata
import dexagg.solana.dex.token.MintData
import dexagg.solana.dex.token.MintDecoder
import dexagg.solana.dex.token.TokenDecodeException
import dexagg.solana.dex.token.TokenSymbol
import dexagg.solana.indexer.balance.TokenData
import dexagg.solana.indexer.price.IndexedSetListener
import dexagg.solana.indexer.price.PriceRunner
import dexagg.solana.indexer.read.ReadCallback
import dexagg.solana.indexer.read.ReadOutcome
import dexagg.solana.indexer.read.ReadQueue
import dexagg.solana.indexer.read.ReadWorkItem
import dexagg.solana.indexer.registry.PoolRegistry
import dexagg.solana.indexer.registry.RegistryPool
import dexagg.solana.indexer.store.Saver
import dexagg.solana.rpc.Account
import dexagg.solana.rpc.LiveStreamSession
import dexagg.solana.rpc.PoolChangeStream
import org.slf4j.LoggerFactory
import java.math.BigInteger
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** The live stream sessions, as 4.7 rule 6 gives them. The indexed pools use them to find pools that need a catch-up. */
fun interface LiveSessionSource {
    /** The live sessions at [now]. */
    fun liveSessions(now: Instant): List<LiveSessionSource.Session>

    /** One live session: its provider name and the time it became live. */
    class Session(
        val providerName: String,
        val liveSince: Instant,
    )

    companion object {
        /** No live session. For tests and for a run with no stream. */
        val NONE = LiveSessionSource { emptyList() }

        /** The source that gives the sessions of [stream] (architecture.md 4.7). */
        fun of(stream: PoolChangeStream): LiveSessionSource =
            LiveSessionSource { now ->
                stream.status(now).map { Session(it.providerName, it.liveSince) }
            }

        /** The source that gives [sessions] always. For tests. */
        fun fixed(sessions: List<LiveStreamSession>): LiveSessionSource =
            LiveSessionSource { sessions.map { Session(it.providerName, it.liveSince) } }
    }
}

/** The data of one indexed pool, as the publisher sees it (architecture.md 7.6). */
sealed interface IndexedPoolData {
    /** The pool was never refreshed: no pool account, no live accounts, no build. */
    data object NoDataYet : IndexedPoolData

    /** The last build worked: the pool to publish and the time its data was read (5.4). */
    data class Built(
        val pool: Pool,
        val readTime: Instant,
    ) : IndexedPoolData

    /** The last build failed (6.4). The pool is not published until a later build works. */
    data class Failed(
        val reason: String,
        val readTime: Instant,
    ) : IndexedPoolData
}

/** One indexed pool, as the publisher sees it (architecture.md 7.6). */
data class IndexedPoolView(
    val address: Pubkey,
    /** The built pool, a build failure, or "no data yet". */
    val data: IndexedPoolData,
    /** True while a stream change of this pool waits to be read. */
    val changeWaits: Boolean,
)

/**
 * The indexed pools part of the indexer (architecture.md 7.6, ADR-012, ADR-016, ADR-023).
 *
 * For each indexed pool it keeps the current pool account and its slot, the live accounts, the last built `Pool` or
 * the build failure, the read time (5.4), and whether a change waits. It refreshes a pool in three ways:
 *
 * * **Change** (priority 1): the pool account came on the stream. A change whose slot is not above the pool account
 *   slot held for the pool (from a read, or from a change, also one that waits) is ignored: no mark, no read. A newer
 *   change while one waits replaces it. The live accounts come from `liveAccounts(static, account, lastAccounts)`,
 *   with the live accounts of the last read as `lastAccounts` (ADR-016). An answer whose context slot is below the
 *   change slot is read again, at most 3 more times (4 reads in all, [MAX_CHANGE_TRIES]); then the pool waits for the
 *   full read. The read time is the earliest of the stream message and the RPC answers used (5.4).
 * * **Catch-up** (priority 2): a pool with no read time yet, or whose read time is before the `liveSince` of every
 *   live session (only while a session is live). Two steps: the pool account, then the live accounts (with
 *   `lastAccounts`) and the mints. A pool-account answer with no pool account or no Clock sysvar is a build failure,
 *   with that answer's received time as the read time (7.6 "Missing pool account"). A `liveAccounts` failure is a
 *   build failure in the same way (7.6 "Live-account list fails").
 * * **Full read** (priority 4): every indexed pool once per [fullReadTime], in full calls ("Full calls", 7.6). The
 *   pools go in groups of [GROUP_SIZE]; one call reads the pool accounts of a group, then calls of [GROUP_SIZE] read
 *   their live accounts and mints. Each call also holds the Clock sysvar, so it holds 100 addresses. A group holds
 *   [GROUP_SIZE] pools, except the last of a pass, and only the last live-account call of a group may hold fewer than
 *   [GROUP_SIZE] addresses. The groups go at an even rate over [fullReadTime]. A pool whose pool account answer is
 *   older than the one held is skipped in that pass.
 *
 * Every build context comes from the Clock sysvar of the answer that carried the pool account (change: the live
 * accounts): its epoch, its chain time, and its slot, never `null` (6.4). The symbol of a token of an indexed pool is
 * read once (6.2) and noted to the [saver] (7.10).
 *
 * **Registry data** (7.6 "Registry data"): when a refresh read the live accounts (change, catch-up, or full read; also
 * when the build fails), the part puts the amount of each vault whose mint has a price, is an anchor mint, or is
 * wrapped SOL into the registry, with the refresh's read time (5.4). A missing vault account clears its amount, and
 * the amount of a vault of any other token is left as it is. When the registry holds a spot price for the pool (it is a
 * price source), it also puts the new spot price from the pool account and both vault amounts; a `null` result keeps
 * the old spot price. The pools whose amounts changed are noted to the [saver]. The refresh makes no new call.
 *
 * Joining and leaving the indexed set ([onChange]) start a catch-up and forget the pool with its live accounts. The
 * indexed pools never write to the [dexagg.solana.indexer.store.IndexStore]: they only note token data and changed
 * amounts to the [saver].
 *
 * The [readQueue] must be started before work is added. [start] reads the indexed pools of the registry at once (a
 * restart) and starts the schedule; [stop] ends it and adds no read after it.
 */
class IndexedPools(
    private val registry: PoolRegistry,
    private val readQueue: ReadQueue,
    private val tokenData: TokenData,
    private val saver: Saver,
    private val clock: Clock,
    adapters: List<DexAdapter>,
    private val fullReadTime: Duration,
    private val tickInterval: Duration = Duration.ofSeconds(1),
    private val liveSessions: LiveSessionSource = LiveSessionSource.NONE,
    private val priceRunner: PriceRunner? = null,
) : IndexedSetListener,
    AutoCloseable {
    private val log = LoggerFactory.getLogger(IndexedPools::class.java)
    private val adaptersByName: Map<String, DexAdapter> = adapters.associateBy { it.dexName }
    private val states = ConcurrentHashMap<Pubkey, PoolState>()

    /** The reads added to the queue whose answer did not come yet. For tests and logs. */
    private val pendingReads = AtomicInteger()

    /** The mint data of every token an indexed pool needs for its build context (architecture.md 6.2). */
    private val mintData = ConcurrentHashMap<Pubkey, MintData>()

    /** The Metaplex symbols read for tokens that have none in their mint (6.2). */
    private val metaplexSymbols = ConcurrentHashMap<Pubkey, String>()

    /** The tokens whose Metaplex metadata was asked for, so a symbol is read once (6.2). */
    private val symbolAsked = ConcurrentHashMap.newKeySet<Pubkey>()

    /** Mints whose data could not be decoded; each gives one warning line. */
    private val brokenMints = ConcurrentHashMap.newKeySet<Pubkey>()

    @Volatile
    private var started = false

    @Volatile
    private var stopped = false

    @Volatile
    private var scheduler: ScheduledExecutorService? = null

    // Full read schedule, guarded by [passLock].
    private val passLock = Any()
    private var fullReadStartedAt: Instant? = null
    private var fullReadPass: FullReadPass? = null

    init {
        require(!fullReadTime.isNegative && !fullReadTime.isZero) { "The full read time must be above 0." }
        require(!tickInterval.isNegative && !tickInterval.isZero) { "The tick interval must be above 0." }
    }

    /**
     * Reads the indexed pools of the registry into the view, without starting the schedule. The indexer calls it at a
     * restart before the first snapshot (7.8 restart step 2), so that the saved pools are published at once.
     */
    @Synchronized
    fun load() {
        registry.forEach { pool -> if (pool.indexed) addState(pool) }
    }

    /** Starts the part: it reads the indexed pools of the registry (a restart) and starts the schedule. Once. */
    @Synchronized
    fun start() {
        check(!started && !stopped) { "The indexed pools part was already started or stopped." }
        started = true
        load()
        synchronized(passLock) { fullReadStartedAt = clock.instant() }
        val executor =
            Executors.newSingleThreadScheduledExecutor { task -> Thread(task, "indexed-pools").apply { isDaemon = true } }
        scheduler = executor
        executor.scheduleWithFixedDelay(::tickSafely, tickInterval.toMillis(), tickInterval.toMillis(), TimeUnit.MILLISECONDS)
        log.info("The indexed pools part started with {} indexed pools.", states.size)
    }

    /** Ends the schedule. After it, no read is added. */
    @Synchronized
    fun stop() {
        if (stopped) return
        stopped = true
        val executor = scheduler
        scheduler = null
        if (executor != null) {
            executor.shutdownNow()
            executor.awaitTermination(STOP_WAIT_SECONDS, TimeUnit.SECONDS)
        }
        log.info("The indexed pools part stopped.")
    }

    override fun close() = stop()

    /**
     * The indexed set changed (architecture.md 7.4): a pool that joins gets a catch-up read at once; a pool that
     * leaves is forgotten with its live accounts.
     */
    override fun onChange(
        joined: List<Pubkey>,
        left: List<Pubkey>,
    ) {
        if (stopped) return
        for (address in left) states.remove(address)
        for (address in joined) {
            val pool = registry.get(address) ?: continue
            val state = addState(pool) ?: continue
            startCatchUp(state)
        }
    }

    /**
     * The pool account of [address] changed on the stream at [slot], received at [receivedAt] (architecture.md 7.6). A
     * change whose slot is not above the slot of the pool account held for the pool is ignored: no mark and no read
     * (ADR-023). The change's read time is the earliest of [receivedAt] and the RPC answers used (5.4).
     */
    fun onAccountChanged(
        address: Pubkey,
        slot: Long,
        account: Account,
        receivedAt: Instant,
    ) {
        if (stopped) return
        val state = states[address] ?: return
        val changed = toSolanaAccount(account) ?: return
        val readNow =
            synchronized(state.lock) {
                val held = maxOf(state.poolSlot, state.pendingSlot)
                if (slot <= held) return
                state.pendingSlot = slot
                state.pendingAccount = changed
                state.pendingReceivedAt = receivedAt
                state.changeWaits = true
                if (state.changeReading) return
                state.changeReading = true
                true
            }
        if (readNow) readChange(state)
    }

    /**
     * One step of the schedule: the catch-up reads that 7.6 asks for, and the full-read groups that are due now.
     * Tests call it with a moved clock; [start] calls it every [tickInterval].
     */
    fun tick() {
        if (stopped) return
        val now = clock.instant()
        scheduleCatchUps(now)
        scheduleFullRead(now)
    }

    /** The view for the publisher: one entry per indexed pool (architecture.md 7.6). */
    fun view(): List<IndexedPoolView> =
        states.values
            .map { state ->
                synchronized(state.lock) {
                    val data =
                        when {
                            state.readTime == null -> IndexedPoolData.NoDataYet
                            state.built != null -> IndexedPoolData.Built(state.built!!, state.readTime!!)
                            else -> IndexedPoolData.Failed(state.failure ?: "the build did not work", state.readTime!!)
                        }
                    IndexedPoolView(state.keys.address, data, state.changeWaits)
                }
            }.sortedBy { it.address.toBase58() }

    /** True when [address] is in the indexed set. */
    fun isIndexed(address: Pubkey): Boolean = states.containsKey(address)

    /** True while a read of the indexed pools waits for its answer. Tests use it to wait for a quiet moment. */
    internal fun hasPendingReads(): Boolean = pendingReads.get() > 0

    // ---- Change ----

    /** Uses the pending change of [state], if any, for one read. The pending change is taken now. */
    private fun readChange(state: PoolState) {
        var slot = 0L
        var account: SolanaAccount? = null
        var receivedAt = Instant.EPOCH
        synchronized(state.lock) {
            val pending = state.pendingAccount
            if (pending == null) {
                state.changeReading = false
                return
            }
            state.pendingAccount = null
            slot = state.pendingSlot
            account = pending
            receivedAt = state.pendingReceivedAt
        }
        readChangeAttempt(state, slot, checkNotNull(account), receivedAt, 1)
    }

    private fun readChangeAttempt(
        state: PoolState,
        slot: Long,
        account: SolanaAccount,
        receivedAt: Instant,
        attempt: Int,
    ) {
        val static = state.adapter.decodePool(state.keys.address, account)
        if (static == null) {
            failWithoutRead(state, slot, receivedAt, "the pool account does not decode")
            finishChangeRead(state)
            return
        }
        val last = synchronized(state.lock) { state.liveAccounts }
        val live =
            try {
                state.adapter.liveAccounts(static, account, last).distinct()
            } catch (e: Exception) {
                failWithoutRead(state, slot, receivedAt, liveAccountsFailure(e), dropLiveAccounts = true)
                finishChangeRead(state)
                return
            }
        val mints = mintsToRead(static, always = false)
        readAccounts(PRIORITY_CHANGE, live + mints) { answers ->
            val first = answers.values.firstOrNull()
            val contextSlot = first?.contextSlot ?: 0L
            if (first == null || contextSlot < slot) {
                if (first != null && attempt < MAX_CHANGE_TRIES) {
                    readChangeAttempt(state, slot, account, receivedAt, attempt + 1)
                    return@readAccounts
                }
                // The answer stays behind the change: the pool waits for the full read (7.6).
                log.debug("The change of {} at slot {} waits for the full read.", state.keys.address, slot)
                finishChangeRead(state, keepMark = true)
                return@readAccounts
            }
            mints.forEach { readMint(it, answers[it]?.account) }
            val liveMap = live.associateWith { answers[it]?.account }
            val buildClock = answers.values.firstOrNull { it.clock != null }?.clock
            if (buildClock == null) {
                // Without the Clock sysvar there is no build context; the change still waits (6.4).
                finishChangeRead(state, keepMark = true)
                return@readAccounts
            }
            // The pool account came from the stream message: its received time counts too (5.4).
            val readTime = minOf(receivedAt, answers.values.minOf { it.receivedAt })
            val result = buildPool(state, static, account, liveMap, buildClock, readTime)
            applyBuild(state, product(static, account, slot, liveMap, readTime, result, liveAccountsRead = true))
            finishChangeRead(state)
        }
    }

    /**
     * Ends one change read and starts the next pending change, if one came in the meantime. [keepMark] keeps "change
     * waits" on when the change was not built and waits for the full read (7.6).
     */
    private fun finishChangeRead(
        state: PoolState,
        keepMark: Boolean = false,
    ) {
        val again =
            synchronized(state.lock) {
                if (state.pendingAccount != null) {
                    true
                } else {
                    state.changeReading = false
                    if (!keepMark) state.changeWaits = false
                    false
                }
            }
        if (again) readChange(state)
    }

    /** A change that cannot be read: the pool is a build failure until a later read works. */
    private fun failWithoutRead(
        state: PoolState,
        slot: Long,
        receivedAt: Instant,
        reason: String,
        dropLiveAccounts: Boolean = false,
    ) {
        synchronized(state.lock) {
            if (slot < state.poolSlot) return
            state.poolSlot = slot
            state.readTime = receivedAt
            state.built = null
            state.failure = reason
            if (dropLiveAccounts) state.liveAccounts = emptyMap()
            warnFailure(state, reason)
        }
    }

    // ---- Catch-up ----

    private fun scheduleCatchUps(now: Instant) {
        val sessions = liveSessions.liveSessions(now)
        for (state in states.values) {
            val due =
                synchronized(state.lock) {
                    !state.catchUpRunning && needsCatchUp(state, sessions)
                }
            if (due) startCatchUp(state)
        }
    }

    /** True when 7.6 asks for a catch-up of [state]: no data yet, or the data is older than every live session. */
    private fun needsCatchUp(
        state: PoolState,
        sessions: List<LiveSessionSource.Session>,
    ): Boolean {
        val readTime = state.readTime ?: return true
        if (sessions.isEmpty()) return false
        return sessions.all { readTime.isBefore(it.liveSince) }
    }

    private fun startCatchUp(state: PoolState) {
        synchronized(state.lock) {
            if (state.catchUpRunning || stopped) return
            state.catchUpRunning = true
        }
        readAccounts(PRIORITY_CATCH_UP, listOf(state.keys.address)) { firstAnswers ->
            val answer = firstAnswers[state.keys.address]
            if (answer == null) {
                endCatchUp(state)
                return@readAccounts
            }
            val account = answer.account
            if (account == null || answer.clock == null) {
                // The pool left the chain, or the Clock sysvar is missing: a build failure with that answer's read
                // time (7.6 "Missing pool account", 11). The read time ends the catch-up, so it does not repeat on
                // every tick while the same sessions are live.
                applyBuild(
                    state,
                    product(
                        null,
                        null,
                        answer.contextSlot,
                        emptyMap(),
                        answer.receivedAt,
                        BuildResult.Failed("the pool account or the Clock sysvar is missing"),
                    ),
                )
                endCatchUp(state)
                return@readAccounts
            }
            val static = state.adapter.decodePool(state.keys.address, account)
            if (static == null) {
                applyBuild(
                    state,
                    product(
                        null,
                        account,
                        answer.contextSlot,
                        emptyMap(),
                        answer.receivedAt,
                        BuildResult.Failed("the pool account does not decode"),
                    ),
                )
                endCatchUp(state)
                return@readAccounts
            }
            val last = synchronized(state.lock) { state.liveAccounts }
            val live =
                try {
                    state.adapter.liveAccounts(static, account, last).distinct()
                } catch (e: Exception) {
                    // The adapter cannot list the live accounts: a build failure with the pool-account answer's read
                    // time, as for a missing pool account (7.6 "Live-account list fails"). The read time ends the
                    // catch-up, so it does not repeat on every tick while the same sessions are live.
                    applyBuild(
                        state,
                        product(
                            static,
                            account,
                            answer.contextSlot,
                            emptyMap(),
                            answer.receivedAt,
                            BuildResult.Failed(liveAccountsFailure(e)),
                        ),
                    )
                    endCatchUp(state)
                    return@readAccounts
                }
            val mints = mintsToRead(static, always = true)
            readAccounts(PRIORITY_CATCH_UP, live + mints) { answers ->
                mints.forEach { readMint(it, answers[it]?.account) }
                val liveMap = live.associateWith { answers[it]?.account }
                val buildClock = answers.values.firstOrNull { it.clock != null }?.clock ?: answer.clock
                val readTime = minOf(answer.receivedAt, answers.values.minOfOrNull { it.receivedAt } ?: answer.receivedAt)
                val result = buildPool(state, static, account, liveMap, buildClock, readTime)
                applyBuild(state, product(static, account, answer.contextSlot, liveMap, readTime, result, liveAccountsRead = true))
                endCatchUp(state)
            }
        }
    }

    private fun endCatchUp(state: PoolState) {
        synchronized(state.lock) { state.catchUpRunning = false }
    }

    // ---- Full read ----

    private fun scheduleFullRead(now: Instant) {
        var pass: FullReadPass
        synchronized(passLock) {
            val running = fullReadPass
            if (running == null) {
                val startedAt = fullReadStartedAt
                if (startedAt != null && now.isBefore(startedAt.plus(fullReadTime))) return
                val pools = states.values.toList()
                val newPass = FullReadPass(now)
                pools.chunked(GROUP_SIZE).forEach { newPass.groups.add(FullReadGroup(it)) }
                fullReadStartedAt = now
                fullReadPass = newPass
                pass = newPass
                log.debug("A full read of {} indexed pools in {} group(s) started.", pools.size, newPass.groups.size)
            } else {
                pass = running
            }
            val count = pass.groups.size
            while (pass.nextGroup < count) {
                val index = pass.nextGroup
                val due =
                    pass.startedAt.plus(
                        fullReadTime.multipliedBy(index.toLong()).dividedBy(count.toLong()),
                    )
                if (now.isBefore(due)) break
                pass.nextGroup++
                sendGroup(pass, pass.groups[index])
            }
            if (pass.nextGroup >= count && pass.pending.get() == 0) fullReadPass = null
        }
    }

    private fun sendGroup(
        pass: FullReadPass,
        group: FullReadGroup,
    ) {
        if (group.pools.isEmpty()) return
        pass.pending.incrementAndGet()
        readAccounts(PRIORITY_FULL_READ, group.pools.map { it.keys.address }) { answers ->
            try {
                readGroupLiveAccounts(pass, group, answers)
            } finally {
                if (pass.pending.decrementAndGet() == 0) finishPassIfSent(pass)
            }
        }
    }

    private fun finishPassIfSent(pass: FullReadPass) {
        synchronized(passLock) {
            if (pass.nextGroup >= pass.groups.size && pass.pending.get() == 0 && fullReadPass === pass) {
                fullReadPass = null
            }
        }
    }

    private fun readGroupLiveAccounts(
        pass: FullReadPass,
        group: FullReadGroup,
        answers: Map<Pubkey, ReadAnswer>,
    ) {
        val plans = ArrayList<GroupPlan>(group.pools.size)
        val addresses = LinkedHashSet<Pubkey>()
        for (state in group.pools) {
            val answer = answers[state.keys.address] ?: continue
            // An answer older than the slot the indexer holds is skipped in this pass (7.6).
            val held = synchronized(state.lock) { maxOf(state.poolSlot, state.pendingSlot) }
            if (answer.contextSlot < held) continue
            val account = answer.account
            if (account == null || answer.clock == null) {
                applyBuild(
                    state,
                    product(
                        null,
                        null,
                        answer.contextSlot,
                        emptyMap(),
                        answer.receivedAt,
                        BuildResult.Failed("the pool account or the Clock sysvar is missing"),
                    ),
                )
                continue
            }
            val static = state.adapter.decodePool(state.keys.address, account)
            if (static == null) {
                // An account that cannot be decoded is a build failure, as in the change and catch-up paths (11).
                applyBuild(
                    state,
                    product(
                        null,
                        account,
                        answer.contextSlot,
                        emptyMap(),
                        answer.receivedAt,
                        BuildResult.Failed("the pool account does not decode"),
                    ),
                )
                continue
            }
            val last = synchronized(state.lock) { state.liveAccounts }
            val live =
                try {
                    state.adapter.liveAccounts(static, account, last).distinct()
                } catch (e: Exception) {
                    // The adapter cannot list the live accounts: a build failure with the pool-account answer's read
                    // time, as for a missing pool account (7.6 "Live-account list fails"). The pool keeps no live
                    // accounts.
                    applyBuild(
                        state,
                        product(
                            static,
                            account,
                            answer.contextSlot,
                            emptyMap(),
                            answer.receivedAt,
                            BuildResult.Failed(liveAccountsFailure(e)),
                        ),
                    )
                    continue
                }
            val mints = mintsToRead(static, always = true)
            plans.add(GroupPlan(state, static, account, answer.contextSlot, answer.receivedAt, answer.clock, live, mints))
            addresses.addAll(live)
            addresses.addAll(mints)
        }
        if (plans.isEmpty()) return
        pass.pending.incrementAndGet()
        readAccounts(PRIORITY_FULL_READ, addresses.toList()) { liveAnswers ->
            try {
                for (plan in plans) buildGroupPool(plan, liveAnswers)
            } finally {
                if (pass.pending.decrementAndGet() == 0) finishPassIfSent(pass)
            }
        }
    }

    private fun buildGroupPool(
        plan: GroupPlan,
        answers: Map<Pubkey, ReadAnswer>,
    ) {
        plan.mints.forEach { readMint(it, answers[it]?.account) }
        val liveMap = plan.live.associateWith { answers[it]?.account }
        val used = (plan.live + plan.mints).mapNotNull { answers[it]?.receivedAt }
        val readTime = minOf(plan.poolReceivedAt, used.minOrNull() ?: plan.poolReceivedAt)
        val result = buildPool(plan.state, plan.static, plan.account, liveMap, plan.clock, readTime)
        applyBuild(
            plan.state,
            product(plan.static, plan.account, plan.poolSlot, liveMap, readTime, result, liveAccountsRead = true),
        )
    }

    // ---- Build ----

    private fun buildPool(
        state: PoolState,
        static: PoolStatic,
        poolAccount: SolanaAccount,
        live: Map<Pubkey, SolanaAccount?>,
        clockValue: ClockSysvar.Value,
        readTime: Instant,
    ): BuildResult {
        val mintA = mintData[static.mintA]
        val mintB = mintData[static.mintB]
        if (mintA == null || mintB == null) {
            val missing = listOf(static.mintA, static.mintB).filter { !mintData.containsKey(it) }.distinct()
            return BuildResult.Failed("the mint data of ${missing.joinToString { it.toBase58() }} is not read")
        }
        val context = BuildContext(clockValue.epoch, clockValue.chainTime, readTime, mintA, mintB, clockValue.slot)
        return try {
            state.adapter.buildPool(static, poolAccount, live, context)
        } catch (e: Exception) {
            BuildResult.Failed("the adapter failed: ${e.message}")
        }
    }

    private fun product(
        static: PoolStatic?,
        poolAccount: SolanaAccount?,
        poolSlot: Long,
        live: Map<Pubkey, SolanaAccount?>,
        readTime: Instant,
        result: BuildResult,
        liveAccountsRead: Boolean = false,
    ): BuildProduct =
        when (result) {
            is BuildResult.Built -> {
                BuildProduct(static, poolAccount, poolSlot, live, readTime, result.pool, null, liveAccountsRead)
            }

            is BuildResult.Failed -> {
                BuildProduct(static, poolAccount, poolSlot, live, readTime, null, result.reason, liveAccountsRead)
            }
        }

    /** Applies one refresh, unless a newer pool account is held already. */
    private fun applyBuild(
        state: PoolState,
        build: BuildProduct,
    ) {
        var warn: String? = null
        synchronized(state.lock) {
            if (build.poolSlot < state.poolSlot) return
            if (build.static != null) state.static = build.static
            if (build.poolAccount != null) state.poolAccount = build.poolAccount
            state.poolSlot = build.poolSlot
            state.liveAccounts = build.liveAccounts
            state.readTime = build.readTime
            if (build.pool != null) {
                state.built = build.pool
                state.failure = null
                state.lastWarnedFailure = null
            } else {
                state.built = null
                state.failure = build.failure ?: "the build did not work"
                if (state.lastWarnedFailure != state.failure) {
                    state.lastWarnedFailure = state.failure
                    warn = state.failure
                }
            }
            if (state.pendingAccount == null && state.pendingSlot <= build.poolSlot) {
                state.pendingSlot = 0
                state.changeWaits = false
            }
        }
        if (build.liveAccountsRead) recordRegistryData(state, build)
        if (warn != null) log.warn("The indexed pool {} cannot be built: {}", state.keys.address, warn)
    }

    /**
     * Puts the vault amounts of one refresh and, for a price source, its new spot price into the registry (7.6
     * "Registry data"). Only the vaults of tokens the balance reader reads are put; the others keep their amount. The
     * spot price always uses both vault amounts read in this refresh, also for a token with no price.
     */
    private fun recordRegistryData(
        state: PoolState,
        build: BuildProduct,
    ) {
        val static = build.static ?: return
        val poolAccount = build.poolAccount ?: return
        val address = state.keys.address
        val held = registry.get(address) ?: return
        val readable = readableTokens()
        val amountA = amountOf(build.liveAccounts[static.vaultA])
        val amountB = amountOf(build.liveAccounts[static.vaultB])
        var changed = false
        if (static.mintA in readable && registry.updateVaultAmount(address, true, amountA, build.readTime)) {
            changed = true
        }
        if (static.mintB in readable && registry.updateVaultAmount(address, false, amountB, build.readTime)) {
            changed = true
        }
        if (held.spotPrice != null) {
            // Both amounts come from this refresh's live accounts, also for a vault whose token has no price (7.6).
            val amounts = (amountA ?: BigInteger.ZERO) to (amountB ?: BigInteger.ZERO)
            val spot = state.adapter.spotPrice(static, poolAccount, amounts)
            // A null result keeps the old spot price; a changed one is noted to the saver also when no amount changed
            // (7.10, ADR-024).
            if (spot != null && spot != held.spotPrice) {
                registry.setSpotPrice(address, spot)
                changed = true
            }
        }
        if (changed) saver.noteAmounts(listOf(address))
    }

    /** The amount of a token account: the `u64` at bytes 64 to 71, for both token programs (7.5). */
    private fun amountOf(account: SolanaAccount?): BigInteger? {
        if (account == null) return null
        val data = account.data
        if (data.size < AMOUNT_END) return null
        return BigInteger(1, data.copyOfRange(AMOUNT_START, AMOUNT_END).reversedArray())
    }

    /** The tokens whose vaults the balance reader reads (7.5): every priced token, the anchors, and wrapped SOL. */
    private fun readableTokens(): Set<Pubkey> {
        val priced = priceRunner?.pricedTokens() ?: emptySet()
        return priced + WRAPPED_SOL
    }

    private fun warnFailure(
        state: PoolState,
        reason: String,
    ) {
        if (state.lastWarnedFailure == reason) return
        state.lastWarnedFailure = reason
        log.warn("The indexed pool {} cannot be built: {}", state.keys.address, reason)
    }

    /** The reason of a build failure caused by a `liveAccounts` error (7.6 "Live-account list fails"). */
    private fun liveAccountsFailure(error: Exception): String = "the live accounts cannot be listed: ${error.message}"

    // ---- Tokens ----

    private fun mintsToRead(
        static: PoolStatic,
        always: Boolean,
    ): List<Pubkey> {
        val mints = listOf(static.mintA, static.mintB).distinct()
        return if (always) mints else mints.filter { !mintData.containsKey(it) }
    }

    /** Decodes the mint account of [mint], keeps its data, and notes the token to the saver (6.2, 7.10). */
    private fun readMint(
        mint: Pubkey,
        account: SolanaAccount?,
    ) {
        if (account == null) return
        val data = account.data
        try {
            val decoded = MintDecoder.decode(account.owner, data)
            mintData[mint] = decoded
            noteToken(mint, account.owner, decoded)
        } catch (e: TokenDecodeException) {
            if (brokenMints.add(mint)) log.warn("The mint data of {} cannot be read: {}", mint, e.message)
        }
    }

    /**
     * Notes the token data of [mint] to the saver. When the mint itself holds no symbol, the Metaplex metadata account
     * is read once for it (6.2).
     */
    private fun noteToken(
        mint: Pubkey,
        tokenProgram: Pubkey,
        decoded: MintData,
    ) {
        val symbol = TokenSymbol.resolve(decoded.tokenMetadataSymbol, metaplexSymbols[mint])
        tokenData.put(mint, tokenProgram, decoded.decimals, symbol)
        if (decoded.tokenMetadataSymbol == null && symbolAsked.add(mint)) readMetaplexSymbol(mint, tokenProgram)
    }

    private fun readMetaplexSymbol(
        mint: Pubkey,
        tokenProgram: Pubkey,
    ) {
        val metadata = MetaplexMetadata.metadataAddress(mint)
        readAccounts(PRIORITY_CATCH_UP, listOf(metadata)) { answers ->
            val account = answers[metadata]?.account
            val symbol =
                if (account == null) {
                    ""
                } else {
                    try {
                        MetaplexMetadata.decodeSymbol(account.owner, account.data, mint)
                    } catch (e: TokenDecodeException) {
                        ""
                    }
                }
            metaplexSymbols[mint] = symbol
            val decoded = mintData[mint] ?: return@readAccounts
            tokenData.put(mint, tokenProgram, decoded.decimals, TokenSymbol.resolve(null, symbol))
        }
    }

    // ---- Reads ----

    private fun readAccounts(
        priority: Int,
        addresses: Collection<Pubkey>,
        onDone: (Map<Pubkey, ReadAnswer>) -> Unit,
    ) {
        val unique = addresses.distinct()
        if (unique.isEmpty()) {
            onDone(emptyMap())
            return
        }
        val chunks = unique.chunked(MAX_WORK_ADDRESSES)
        val answers = ConcurrentHashMap<Pubkey, ReadAnswer>(unique.size)
        val left = AtomicInteger(chunks.size)
        for (chunk in chunks) {
            submit(priority, chunk.map { it.toBase58() }) { outcome ->
                if (outcome is ReadOutcome.Success) {
                    val clockValue = outcome.clockAccount?.let { ClockSysvar.decode(it.data) }
                    chunk.forEachIndexed { index, address ->
                        answers[address] =
                            ReadAnswer(
                                account = outcome.accounts[index]?.let(::toSolanaAccount),
                                receivedAt = outcome.receivedAt,
                                clock = clockValue,
                                contextSlot = outcome.contextSlot,
                            )
                    }
                }
                if (left.decrementAndGet() == 0) {
                    try {
                        onDone(answers)
                    } catch (e: Exception) {
                        log.warn("A read of the indexed pools could not be used: {}", e.toString())
                    }
                }
            }
        }
    }

    private fun submit(
        priority: Int,
        addresses: List<String>,
        handler: (ReadOutcome) -> Unit,
    ) {
        if (addresses.isEmpty()) return
        pendingReads.incrementAndGet()
        val item =
            ReadWorkItem(
                priority,
                addresses,
                null,
                ReadCallback { outcome ->
                    try {
                        handler(outcome)
                    } finally {
                        pendingReads.decrementAndGet()
                    }
                },
            )
        try {
            readQueue.add(item)
        } catch (e: Exception) {
            pendingReads.decrementAndGet()
            if (!stopped) log.warn("A read of the indexed pools could not be added: {}", e.toString())
            handler(ReadOutcome.Failure(e))
        }
    }

    private fun toSolanaAccount(account: Account): SolanaAccount? {
        val owner = Pubkey.fromBase58OrNull(account.owner) ?: return null
        return SolanaAccount(owner, account.data)
    }

    private fun addState(pool: RegistryPool): PoolState? {
        val existing = states[pool.address]
        if (existing != null) return existing
        val adapter = adaptersByName[pool.dex] ?: return null
        val state = PoolState(pool.keys(), adapter)
        return states.putIfAbsent(pool.address, state) ?: state
    }

    private fun tickSafely() {
        try {
            tick()
        } catch (e: Exception) {
            log.error("A step of the indexed pools schedule failed: {}", e.toString())
        }
    }

    private class PoolState(
        val keys: PoolKeys,
        val adapter: DexAdapter,
    ) {
        val lock = Any()

        /** The fixed data of the pool, from the last pool account that decoded. */
        var static: PoolStatic? = null

        /** The pool account held now, and the slot of its data. */
        var poolAccount: SolanaAccount? = null
        var poolSlot: Long = 0

        /** The live accounts of the last read, with the pool's live account addresses as the keys. */
        var liveAccounts: Map<Pubkey, SolanaAccount?> = emptyMap()

        /** The last built pool, or the reason of the last build failure. */
        var built: SolanaPool? = null
        var failure: String? = null

        /** The last warning line given for a build failure: one per pool until the failure changes (11). */
        var lastWarnedFailure: String? = null

        /** The time the data used by the last build was received (5.4), or `null` with no data yet. */
        var readTime: Instant? = null

        /** True while a change of this pool waits to be read. */
        var changeWaits: Boolean = false

        /** A change that waits to be read: its pool account, slot, and the time the stream message was received. */
        var pendingAccount: SolanaAccount? = null
        var pendingSlot: Long = 0
        var pendingReceivedAt: Instant = Instant.EPOCH

        /** True while a change read of this pool runs. */
        var changeReading: Boolean = false

        var catchUpRunning: Boolean = false
    }

    private class ReadAnswer(
        val account: SolanaAccount?,
        val receivedAt: Instant,
        val clock: ClockSysvar.Value?,
        val contextSlot: Long,
    )

    private class BuildProduct(
        val static: PoolStatic?,
        val poolAccount: SolanaAccount?,
        val poolSlot: Long,
        val liveAccounts: Map<Pubkey, SolanaAccount?>,
        val readTime: Instant,
        val pool: SolanaPool?,
        val failure: String?,
        /** True when this refresh read the live accounts (7.6 "Registry data"). */
        val liveAccountsRead: Boolean,
    )

    private class GroupPlan(
        val state: PoolState,
        val static: PoolStatic,
        val account: SolanaAccount,
        val poolSlot: Long,
        val poolReceivedAt: Instant,
        val clock: ClockSysvar.Value,
        val live: List<Pubkey>,
        val mints: List<Pubkey>,
    )

    private class FullReadGroup(
        val pools: List<PoolState>,
    )

    private class FullReadPass(
        val startedAt: Instant,
    ) {
        val groups = ArrayList<FullReadGroup>()
        var nextGroup = 0
        val pending = AtomicInteger()
    }

    private companion object {
        /** Priority 1: the live accounts of an indexed pool whose pool account came on the stream (7.6). */
        const val PRIORITY_CHANGE = 1

        /** Priority 2: a catch-up read (7.6). */
        const val PRIORITY_CATCH_UP = 2

        /** Priority 4: the full read (7.6). */
        const val PRIORITY_FULL_READ = 4

        /** The pools of one full-read group; every call of the group also holds the Clock sysvar. */
        const val GROUP_SIZE = 99

        /** The most addresses of one work item of priority 1, 2, or 4: one address is the Clock sysvar. */
        const val MAX_WORK_ADDRESSES = 99

        /** How many reads a change makes in all while its answer stays behind the change slot (7.6). */
        const val MAX_CHANGE_TRIES = 4

        /** The amount of a token account is the `u64` at these bytes (7.5). */
        const val AMOUNT_START = 64
        const val AMOUNT_END = 72

        /** Wrapped SOL: its vaults are always read (7.5). */
        val WRAPPED_SOL: Pubkey = Pubkey.fromBase58("So11111111111111111111111111111111111111112")

        const val STOP_WAIT_SECONDS = 5L
    }
}
