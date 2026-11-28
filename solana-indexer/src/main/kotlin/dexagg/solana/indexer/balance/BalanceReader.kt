package dexagg.solana.indexer.balance

import dexagg.solana.dex.keys.Network
import dexagg.solana.dex.keys.NetworkAddresses
import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.pool.DexAdapter
import dexagg.solana.dex.pool.PoolKeys
import dexagg.solana.dex.pool.SolanaAccount
import dexagg.solana.dex.token.MintDecoder
import dexagg.solana.dex.token.TokenDecodeException
import dexagg.solana.indexer.discovery.NewPoolListener
import dexagg.solana.indexer.price.PriceRoundListener
import dexagg.solana.indexer.price.PriceRoundSummary
import dexagg.solana.indexer.price.PriceRunner
import dexagg.solana.indexer.read.ReadCallback
import dexagg.solana.indexer.read.ReadOutcome
import dexagg.solana.indexer.read.ReadQueue
import dexagg.solana.indexer.read.ReadWorkItem
import dexagg.solana.indexer.registry.PoolRegistry
import dexagg.solana.indexer.registry.RegistryPool
import dexagg.solana.indexer.store.IndexStore
import dexagg.solana.indexer.store.Saver
import dexagg.solana.rpc.Account
import dexagg.solana.rpc.DataSlice
import dexagg.solana.rpc.ScanConsumer
import dexagg.solana.rpc.SolanaRpc
import org.slf4j.LoggerFactory
import java.math.BigInteger
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.floor

/** Told when the balance first pass ended (architecture.md 7.5). */
fun interface FirstPassListener {
    fun onFirstPassEnded()

    companion object {
        /** Does nothing. */
        val NONE = FirstPassListener { }
    }
}

/**
 * The balance reader (architecture.md 7.5): it fills and keeps the registry amounts of priced vaults and the spot
 * prices of price sources.
 *
 * * **First pass** ([runFirstPass]): `getTokenAccountsByOwner` for the AMM v4 and CPMM vault authorities and the mints
 *   of wrapped SOL and [anchorMints], `getMultipleAccounts` for the other DEXes' vaults of these mints, then up to
 *   three price rounds (7.4) with the reads of every newly priced token, the missing mint data, and the pool accounts
 *   of the source candidates. [FirstPassListener] is told when it ended.
 * * **Liquidity check** ([onPoolChanged], [onNewPools]): a due check is kept and the due checks are sent every
 *   [CHECK_SEND_INTERVAL], together, in calls of up to 100 addresses (priority 3). A pool is checked at most once
 *   per [checkInterval]; a check that becomes due sooner is kept and made when the interval ends. A pool account
 *   from the stream also updates the spot price of a price source.
 * * **New price**: a token gets a price for the first time → its vaults in all registry pools (priority 3).
 * * **Sweep** ([start]): every priced vault of every pool, spread evenly over [sweepTime] (priority 5), and the
 *   token-account calls of the first pass once per sweep. The AMM v4 and CPMM vaults of wrapped SOL and the anchors
 *   are read only by those token-account calls (7.5, ADR-011). Every sweep call holds 100 addresses, except the last
 *   call of each kind in the sweep.
 *
 * Only vaults whose mint has a price, or is wrapped SOL, are read (7.5, ADR-011). Mint data (decimals and token
 * program) is read once per token when a price first needs it and is put into [tokenData]. Changed amounts and the
 * token data are only noted to the [saver] (7.10); the balance reader never writes the [dexagg.solana.indexer.store.IndexStore].
 *
 * The [readQueue] must be started before work is added. [stop] ends the sweep and lets a waiting first pass return.
 */
class BalanceReader(
    private val rpc: SolanaRpc,
    private val registry: PoolRegistry,
    private val readQueue: ReadQueue,
    private val priceRunner: PriceRunner,
    private val tokenData: TokenData,
    private val saver: Saver,
    private val clock: Clock,
    adapters: List<DexAdapter>,
    private val anchorMints: List<Pubkey>,
    private val sweepTime: Duration,
    private val checkInterval: Duration = Duration.ofSeconds(60),
    private val sweepTick: Duration = Duration.ofSeconds(1),
    private val firstPassListener: FirstPassListener = FirstPassListener.NONE,
    /** The network whose vault authorities this reader uses (architecture.md 13.2). */
    network: Network = Network.MAINNET,
) : NewPoolListener,
    AutoCloseable {
    private val log = LoggerFactory.getLogger(BalanceReader::class.java)
    private val adaptersByName: Map<String, DexAdapter> = adapters.associateBy { it.dexName }

    /** The vault authorities of [network]: the AMM v4 and CPMM authorities (architecture.md 7.5, 13.2). */
    private val vaultAuthorities: Map<String, Pubkey> =
        NetworkAddresses.of(network).let { addresses ->
            mapOf(
                RAYDIUM_AMM_DEX to addresses.raydiumAmmVaultAuthority,
                RAYDIUM_CPMM_DEX to addresses.raydiumCpmmVaultAuthority,
            )
        }
    private val scannedDexes: List<String> =
        vaultAuthorities.keys.filter { adaptersByName.containsKey(it) }
    private val scannedDexSet: Set<String> = scannedDexes.toSet()
    private val anchorSet: Set<Pubkey> = anchorMints.toSet()

    /** Wrapped SOL and the anchors: their AMM v4 and CPMM vaults come from the token-account calls (7.5). */
    private val readMintSet: Set<Pubkey> = (listOf(WRAPPED_SOL) + anchorMints).toSet()

    private val lock = ReentrantLock()
    private val workFinished = lock.newCondition()
    private val firstPassLock = Any()
    private val sweepLock = Any()
    private var pending = 0

    @Volatile
    private var firstPassRunning = false

    @Volatile
    private var firstPassEnded = false

    @Volatile
    private var stopped = false

    @Volatile
    private var scheduler: ScheduledExecutorService? = null

    @Volatile
    private var checkScheduler: ScheduledExecutorService? = null

    /** The pools whose last liquidity check was noted, to keep it to one per [checkInterval] (7.5). */
    private val lastChecks = ConcurrentHashMap<Pubkey, Instant>()

    /**
     * The pools whose liquidity check is due (7.5). A check that becomes due less than [checkInterval] after the
     * pool's last check waits here, so nothing is lost; there is at most one entry per pool.
     */
    private val dueChecks = ConcurrentHashMap.newKeySet<Pubkey>()

    /** The pools whose pool account was read for a spot price, to keep that to one per [checkInterval]. */
    private val lastSourceReads = ConcurrentHashMap<Pubkey, Instant>()

    /** Mints whose data was asked for, so a broken or missing mint is not read again at every price round. */
    private val mintReads = ConcurrentHashMap<Pubkey, Instant>()

    /** Mints whose mint data could not be decoded; each gives one warning line. */
    private val brokenMints = ConcurrentHashMap.newKeySet<Pubkey>()

    // Sweep state, guarded by [sweepLock].
    private var sweepStartedAt: Instant? = null
    private var sweepCursor = 0
    private var sweepPlannedCalls = 0
    private var sweepCallsSent = 0
    private var sweepAtEnd = false
    private var sweepDone = false
    private var sweepScansDone = false
    private var sweepMints: Set<Pubkey> = emptySet()
    private val sweepBuffer = ArrayDeque<PoolRead>()

    /** The addresses of the next vault call of the sweep, filled to [MAX_READ_ADDRESSES] before it is sent. */
    private val sweepVaultCall = ArrayList<VaultRef>()

    /** The addresses of the next pool-account call of the sweep, filled to [MAX_READ_ADDRESSES] before it is sent. */
    private val sweepAccountCall = ArrayList<Pubkey>()

    init {
        require(!sweepTime.isNegative && !sweepTime.isZero) { "The sweep time must be above 0." }
        require(!checkInterval.isNegative && !checkInterval.isZero) { "The check interval must be above 0." }
        require(!sweepTick.isNegative && !sweepTick.isZero) { "The sweep tick must be above 0." }
        priceRunner.setRoundListener(PriceRoundListener { onPriceRound(it) })
    }

    /** True when [runFirstPass] ended. */
    val isFirstPassEnded: Boolean get() = firstPassEnded

    /**
     * Runs the first pass (architecture.md 7.5) and returns when every read it needs is done and the last price round
     * has run. It runs once; a second call does nothing.
     */
    fun runFirstPass() {
        synchronized(firstPassLock) {
            if (firstPassEnded || stopped) return
            firstPassRunning = true
            try {
                log.info("The balance first pass started.")
                runAnchorScans()
                readOtherDexAnchorVaults()
                awaitWork()
                var rounds = 0
                while (rounds < MAX_PRICE_ROUNDS && !stopped) {
                    rounds++
                    runPriceRound()
                    if (pendingCount() == 0) break
                    awaitWork()
                }
                // One more round applies the indexed set to the last amounts that were read.
                runPriceRound()
                awaitWork()
                if (!stopped) {
                    firstPassEnded = true
                    log.info("The balance first pass ended after {} price round(s).", rounds)
                }
            } finally {
                firstPassRunning = false
            }
        }
        if (firstPassEnded) {
            try {
                firstPassListener.onFirstPassEnded()
            } catch (e: Exception) {
                log.error("The check of the end of the first pass failed: {}", e.toString())
            }
        }
    }

    /** A new pool: it gets a liquidity check (architecture.md 7.3 step 4, 7.5). */
    override fun onNewPools(pools: List<PoolKeys>) {
        if (stopped) return
        for (pool in pools) checkPool(pool.address)
    }

    /**
     * The pool account of a registry pool changed on the stream (architecture.md 7.3). If the pool is a price source,
     * the new account gives its spot price. The pool's liquidity check is kept and sent with the other due checks;
     * the pool is checked at most once per [checkInterval].
     */
    fun onPoolChanged(
        address: Pubkey,
        account: Account,
    ) {
        if (stopped) return
        val pool = registry.get(address) ?: return
        if (pool.spotPrice != null) updateSpotPrice(pool, account)
        checkPool(address)
    }

    /** Starts the sweep and the sending of due checks, each on its own thread. */
    @Synchronized
    fun start() {
        check(scheduler == null && !stopped) { "The balance reader was already started." }
        val executor =
            Executors.newSingleThreadScheduledExecutor { task -> Thread(task, "balance-sweep").apply { isDaemon = true } }
        scheduler = executor
        executor.scheduleWithFixedDelay(::sweepSafely, sweepTick.toMillis(), sweepTick.toMillis(), TimeUnit.MILLISECONDS)
        val checks =
            Executors.newSingleThreadScheduledExecutor { task -> Thread(task, "balance-checks").apply { isDaemon = true } }
        checkScheduler = checks
        val sendMillis = CHECK_SEND_INTERVAL.toMillis()
        checks.scheduleWithFixedDelay(::sendChecksSafely, sendMillis, sendMillis, TimeUnit.MILLISECONDS)
        log.info("The balance reader started; a sweep takes {}, due checks go out every {}.", sweepTime, CHECK_SEND_INTERVAL)
    }

    /** Ends the sweep and the checks, and lets a waiting first pass return. After it, no read is added. */
    @Synchronized
    fun stop() {
        stopped = true
        val executor = scheduler
        scheduler = null
        val checks = checkScheduler
        checkScheduler = null
        for (service in listOfNotNull(executor, checks)) {
            service.shutdownNow()
            service.awaitTermination(STOP_WAIT_SECONDS, TimeUnit.SECONDS)
        }
        lock.withLock { workFinished.signalAll() }
        log.info("The balance reader stopped.")
    }

    override fun close() = stop()

    // ---- First pass ----

    private fun runPriceRound() {
        try {
            priceRunner.runOnce()
        } catch (e: Exception) {
            log.error("A price round of the first pass failed: {}", e.toString())
        }
    }

    /** One `getTokenAccountsByOwner` call for each vault authority and each mint of wrapped SOL and the anchors. */
    private fun runAnchorScans() {
        for (mint in readMints()) {
            val vaults = vaultsOfScannedDexes(mint)
            for (dex in scannedDexes) {
                if (stopped) return
                scanVaults(dex, vaultAuthorities.getValue(dex), mint, vaults)
            }
        }
    }

    /**
     * One vault scan. A call that fails is tried again [SCAN_RETRY_GAP] later, by the [clock], until it works or the
     * reader stops (7.5 "Token-account calls").
     */
    private fun scanVaults(
        dex: String,
        authority: Pubkey,
        mint: Pubkey,
        vaults: Map<String, VaultRef>,
    ) {
        val read = LinkedHashMap<String, Pair<VaultRef, BigInteger>>()
        val consumer =
            object : ScanConsumer {
                override fun onAccount(
                    address: String,
                    account: Account,
                ) {
                    val ref = vaults[address] ?: return
                    if (ref.dex != dex) return
                    val amount = amountOf(account) ?: return
                    read[address] = ref to amount
                }

                override fun onRestart() {
                    read.clear()
                }
            }
        while (!stopped) {
            // A failed call gives no usable accounts: throw away what this try got (architecture.md 4.1).
            read.clear()
            try {
                rpc.getTokenAccountsByOwner(authority.toBase58(), mint.toBase58(), AMOUNT_SLICE, consumer)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            } catch (e: Exception) {
                log.warn("The vault scan of {} for mint {} failed: {}", dex, mint, e.toString())
                awaitScanRetry()
                continue
            }
            if (stopped) return
            applyAmounts(read.values.toList(), clock.instant())
            return
        }
    }

    /** Waits until the [clock] has moved [SCAN_RETRY_GAP] past now, or the reader stops. */
    private fun awaitScanRetry() {
        val until = clock.instant().plus(SCAN_RETRY_GAP)
        while (!stopped && clock.instant() < until) {
            try {
                lock.withLock { workFinished.await(AWAIT_POLL_MILLIS, TimeUnit.MILLISECONDS) }
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
        }
    }

    /** The known vaults of the AMM v4 and CPMM pools of [mint], by their base58 address. */
    private fun vaultsOfScannedDexes(mint: Pubkey): Map<String, VaultRef> {
        val vaults = LinkedHashMap<String, VaultRef>()
        forEachPage(setOf(mint)) { pools ->
            for (pool in pools) {
                if (pool.dex !in scannedDexes) continue
                if (pool.mintA == mint) vaults[pool.vaultA.toBase58()] = VaultRef(pool.address, pool.dex, pool.vaultA, true)
                if (pool.mintB == mint) vaults[pool.vaultB.toBase58()] = VaultRef(pool.address, pool.dex, pool.vaultB, false)
            }
        }
        return vaults
    }

    /** The other DEXes' vaults of wrapped SOL and the anchors, read with `getMultipleAccounts` (7.5). */
    private fun readOtherDexAnchorVaults() {
        val mints = readMints().toSet()
        forEachPage(mints) { pools ->
            val refs = ArrayList<VaultRef>()
            for (pool in pools) {
                if (pool.dex in scannedDexes) continue
                addVaultsOf(pool, mints, refs)
            }
            readVaults(refs, FIRST_PASS_PRIORITY)
        }
    }

    // ---- Liquidity checks and new prices ----

    /**
     * A liquidity check of [address] is due (7.5). It is kept here, also when the pool's last check is less than
     * [checkInterval] ago; [sendChecks] makes it when the interval ends. There is at most one entry per pool.
     */
    private fun checkPool(address: Pubkey) {
        if (stopped) return
        dueChecks.add(address)
    }

    /** True while the liquidity check of [address] waits to be sent. For tests. */
    internal fun isCheckDue(address: Pubkey): Boolean = address in dueChecks

    private fun sendChecksSafely() {
        try {
            sendChecks()
        } catch (e: Exception) {
            log.error("Sending the due liquidity checks failed: {}", e.toString())
        }
    }

    /**
     * Sends the due liquidity checks together (7.5): the priced vaults of every pool whose check is due and whose
     * last check is at least [checkInterval] old, in calls of up to 100 addresses (priority 3). The priced tokens
     * are taken now, when the checks are sent. Returns how many pools were checked.
     */
    internal fun sendChecks(): Int {
        if (stopped || dueChecks.isEmpty()) return 0
        prune(lastChecks)
        val now = clock.instant()
        val mints = readableTokens()
        val refs = ArrayList<VaultRef>()
        val checked = ArrayList<Pubkey>()
        for (address in dueChecks) {
            val pool = registry.get(address)
            if (pool == null) {
                dueChecks.remove(address)
                continue
            }
            val last = lastChecks[address]
            if (last != null && Duration.between(last, now) < checkInterval) continue
            addVaultsOf(pool, mints, refs)
            checked.add(address)
        }
        if (checked.isEmpty()) return 0
        for (address in checked) {
            lastChecks[address] = now
            dueChecks.remove(address)
        }
        if (refs.isNotEmpty()) readVaults(refs, LIQUIDITY_PRIORITY)
        return checked.size
    }

    /** Drops the entries of a rate-limit map that are older than [checkInterval]: they block nothing more. */
    private fun prune(map: ConcurrentHashMap<Pubkey, Instant>) {
        if (map.size <= PRUNE_THRESHOLD) return
        val now = clock.instant()
        map.entries.removeIf { Duration.between(it.value, now) >= checkInterval }
    }

    /** A finished price round: read the mint data, the new tokens' vaults, and the pool accounts of source candidates. */
    private fun onPriceRound(summary: PriceRoundSummary) {
        if (stopped) return
        val priority = if (firstPassRunning) FIRST_PASS_PRIORITY else NEW_PRICE_PRIORITY
        val newlyPriced = summary.newlyPriced.filter { it !in readMints() }.toSet()
        if (newlyPriced.isNotEmpty()) readVaultsOfMints(newlyPriced, priority)
        readMissingMints(summary.missingDecimals, priority)
        readSourceCandidates(summary.sourceCandidates, priority)
    }

    private fun readVaultsOfMints(
        mints: Set<Pubkey>,
        priority: Int,
    ) {
        forEachPage(mints) { pools ->
            val refs = ArrayList<VaultRef>()
            for (pool in pools) addVaultsOf(pool, mints, refs)
            readVaults(refs, priority)
        }
    }

    private fun readMissingMints(
        mints: Set<Pubkey>,
        priority: Int,
    ) {
        val now = clock.instant()
        val toRead =
            mints.filter { mint ->
                if (tokenData.isKnown(mint) || brokenMints.contains(mint)) return@filter false
                val last = mintReads[mint] ?: return@filter true
                Duration.between(last, now) >= MINT_RETRY_GAP
            }
        if (toRead.isEmpty()) return
        toRead.forEach { mintReads[it] = now }
        for (chunk in toRead.chunked(MAX_READ_ADDRESSES)) {
            submit(priority, chunk.map { it.toBase58() }, null) { addresses, outcome ->
                if (outcome !is ReadOutcome.Success) return@submit
                addresses.forEachIndexed { index, text ->
                    val mint = Pubkey.fromBase58OrNull(text) ?: return@forEachIndexed
                    val account = outcome.accounts[index] ?: return@forEachIndexed
                    val owner = Pubkey.fromBase58OrNull(account.owner) ?: return@forEachIndexed
                    try {
                        tokenData.put(mint, owner, MintDecoder.decode(owner, account.data).decimals)
                    } catch (e: TokenDecodeException) {
                        if (brokenMints.add(mint)) log.warn("The mint data of {} cannot be read: {}", mint, e.message)
                    }
                }
            }
        }
    }

    /** Reads the pool accounts of the source candidates that have no spot price yet (7.5). */
    private fun readSourceCandidates(
        candidates: List<Pubkey>,
        priority: Int,
    ) {
        if (candidates.isEmpty()) return
        prune(lastSourceReads)
        val now = clock.instant()
        val toRead = ArrayList<Pubkey>()
        for (address in candidates) {
            val pool = registry.get(address) ?: continue
            if (pool.spotPrice != null) continue
            // A constant-product pool needs both vault amounts for its spot price (architecture.md 6.4). While the
            // target's vault is not read, its pool account cannot give a price; reading it every round would only
            // waste calls. A concentrated pool gives its price from the pool account alone.
            if (pool.dex in scannedDexes && (pool.amountA == null || pool.amountB == null)) continue
            val last = lastSourceReads.putIfAbsent(address, now)
            if (last != null && Duration.between(last, now) < checkInterval) continue
            if (last != null && !lastSourceReads.replace(address, last, now)) continue
            toRead.add(address)
        }
        readPoolAccounts(toRead, priority)
    }

    // ---- Reads ----

    private fun readVaults(
        refs: Collection<VaultRef>,
        priority: Int,
    ) {
        if (refs.isEmpty()) return
        for (chunk in refs.distinct().chunked(MAX_READ_ADDRESSES)) {
            val byAddress = chunk.associateBy { it.vault.toBase58() }
            submit(priority, byAddress.keys.toList(), AMOUNT_SLICE) { addresses, outcome ->
                if (outcome !is ReadOutcome.Success) return@submit
                val entries = ArrayList<Pair<VaultRef, BigInteger?>>(addresses.size)
                addresses.forEachIndexed { index, text ->
                    val ref = byAddress[text] ?: return@forEachIndexed
                    entries.add(ref to amountOf(outcome.accounts[index]))
                }
                applyAmounts(entries, outcome.receivedAt)
            }
        }
    }

    private fun readPoolAccounts(
        pools: List<Pubkey>,
        priority: Int,
    ) {
        if (pools.isEmpty()) return
        for (chunk in pools.distinct().chunked(MAX_READ_ADDRESSES)) {
            submit(priority, chunk.map { it.toBase58() }, null) { addresses, outcome ->
                if (outcome !is ReadOutcome.Success) return@submit
                addresses.forEachIndexed { index, text ->
                    val account = outcome.accounts[index] ?: return@forEachIndexed
                    val address = Pubkey.fromBase58OrNull(text) ?: return@forEachIndexed
                    val pool = registry.get(address) ?: return@forEachIndexed
                    updateSpotPrice(pool, account)
                }
            }
        }
    }

    /** Updates the spot price of a price source from its pool account and the last read amounts (7.4, 7.5). */
    private fun updateSpotPrice(
        pool: RegistryPool,
        account: Account,
    ) {
        val adapter = adaptersByName[pool.dex] ?: return
        val owner = Pubkey.fromBase58OrNull(account.owner) ?: return
        val solanaAccount = SolanaAccount(owner, account.data)
        val static = adapter.decodePool(pool.address, solanaAccount) ?: return
        // A concentrated pool gives its spot price from the pool account alone; a constant-product pool needs both
        // amounts, and returns "none" for a vault it does not know (architecture.md 6.4).
        val amounts = (pool.amountA ?: BigInteger.ZERO) to (pool.amountB ?: BigInteger.ZERO)
        val spot = adapter.spotPrice(static, solanaAccount, amounts) ?: return
        registry.setSpotPrice(pool.address, spot)
        // A changed spot price is saved with the amounts (architecture.md 7.10, ADR-024).
        saver.noteAmounts(listOf(pool.address))
    }

    private fun applyAmounts(
        entries: List<Pair<VaultRef, BigInteger?>>,
        readAt: Instant,
    ) {
        if (entries.isEmpty()) return
        val changed = ArrayList<Pubkey>()
        for ((ref, amount) in entries) {
            if (registry.updateVaultAmount(ref.pool, ref.sideA, amount, readAt)) {
                changed.add(ref.pool)
                if (changed.size >= IndexStore.MAX_BATCH) {
                    saver.noteAmounts(changed)
                    changed.clear()
                }
            }
        }
        if (changed.isNotEmpty()) saver.noteAmounts(changed)
    }

    private fun amountOf(account: Account?): BigInteger? {
        if (account == null) return null
        val data = account.data
        if (data.size < U64_SIZE) return null
        // The amount is a little-endian u64 at bytes 64 to 71 (architecture.md 7.5).
        return BigInteger(1, data.copyOf(U64_SIZE).reversedArray())
    }

    // ---- Work tracking ----

    private fun submit(
        priority: Int,
        addresses: List<String>,
        slice: DataSlice?,
        handler: (List<String>, ReadOutcome) -> Unit,
    ) {
        if (addresses.isEmpty()) return
        lock.withLock { pending++ }
        val item =
            ReadWorkItem(
                priority,
                addresses,
                slice,
                ReadCallback { outcome ->
                    try {
                        handler(addresses, outcome)
                    } catch (e: Exception) {
                        log.warn("A balance read could not be used: {}", e.toString())
                    } finally {
                        oneWorkDone()
                    }
                },
            )
        try {
            readQueue.add(item)
        } catch (e: Exception) {
            if (!stopped) log.warn("A balance read could not be added: {}", e.toString())
            oneWorkDone()
        }
    }

    private fun oneWorkDone() {
        lock.withLock {
            pending--
            if (pending <= 0) workFinished.signalAll()
        }
    }

    private fun pendingCount(): Int = lock.withLock { pending }

    private fun awaitWork() {
        lock.withLock {
            while (pending > 0 && !stopped) workFinished.await(AWAIT_POLL_MILLIS, TimeUnit.MILLISECONDS)
        }
    }

    // ---- Sweep ----

    private fun sweepSafely() {
        try {
            sweepTick()
        } catch (e: Exception) {
            log.error("A balance sweep step failed: {}", e.toString())
        }
    }

    /**
     * One step of the sweep: it sends the calls the even rate allows by now, at most one above it. Returns how many
     * calls it sent.
     */
    internal fun sweepTick(): Int {
        synchronized(sweepLock) {
            if (stopped) return 0
            val now = clock.instant()
            val started = sweepStartedAt
            val elapsed = if (started == null) null else Duration.between(started, now)
            if (started == null || (elapsed!! > sweepTime && sweepDone)) startSweep(now)
            if (!sweepScansDone) {
                sweepScansDone = true
                runAnchorScans()
                // stop() may come while the scans wait for a failed call: then no read is added (7.5, class rule).
                if (stopped) return 0
            }
            if (sweepDone) return 0
            val elapsedNow = Duration.between(checkNotNull(sweepStartedAt), now)
            var budget = allowedCalls(elapsedNow) - sweepCallsSent
            var sent = 0
            while (budget > 0 && !sweepDone && !stopped) {
                while (sweepBuffer.isEmpty() && !sweepAtEnd) fillSweepBuffer()
                val item = sweepBuffer.removeFirstOrNull()
                if (item == null) {
                    // No item is left: the calls of the buffers are the last ones of their kind in this sweep.
                    if (sweepVaultCall.isNotEmpty()) {
                        sendVaultCall()
                        budget--
                        sent++
                        continue
                    }
                    if (sweepAccountCall.isNotEmpty()) {
                        sendAccountCall()
                        budget--
                        sent++
                        continue
                    }
                    sweepDone = true
                    break
                }
                when (item) {
                    is PoolRead.Vault -> {
                        sweepVaultCall.add(item.ref)
                        if (sweepVaultCall.size >= MAX_READ_ADDRESSES) {
                            sendVaultCall()
                            budget--
                            sent++
                        }
                    }

                    is PoolRead.Account -> {
                        sweepAccountCall.add(item.pool)
                        if (sweepAccountCall.size >= MAX_READ_ADDRESSES) {
                            sendAccountCall()
                            budget--
                            sent++
                        }
                    }
                }
            }
            sweepCallsSent += sent
            return sent
        }
    }

    /** How many calls the even rate allows by [elapsed] into the sweep, plus the one call the rule permits. */
    private fun allowedCalls(elapsed: Duration): Int {
        if (sweepPlannedCalls <= 0) return 1
        val even = sweepPlannedCalls.toDouble() * elapsed.toNanos().toDouble() / sweepTime.toNanos().toDouble()
        return floor(even).toInt() + 1
    }

    private fun startSweep(now: Instant) {
        sweepStartedAt = now
        sweepCursor = 0
        sweepAtEnd = false
        sweepDone = false
        sweepScansDone = false
        sweepCallsSent = 0
        sweepBuffer.clear()
        sweepVaultCall.clear()
        sweepAccountCall.clear()
        sweepMints = readableTokens()
        sweepPlannedCalls = plannedSweepCalls()
    }

    /** The number of calls the sweep will send, on the reads it really makes (7.5 "Full calls"). */
    private fun plannedSweepCalls(): Int {
        var vaultReads = 0
        for (mint in sweepMints) vaultReads += registry.countOfMint(mint)
        // The AMM v4 and CPMM vaults of wrapped SOL and the anchors come from the token-account calls (7.5).
        for (mint in readMintSet) vaultReads -= registry.countOfMintInDexes(mint, scannedDexSet)
        return callsFor(vaultReads) + callsFor(registry.priceSourceCount)
    }

    private fun callsFor(addresses: Int): Int = if (addresses <= 0) 0 else (addresses + MAX_READ_ADDRESSES - 1) / MAX_READ_ADDRESSES

    private fun fillSweepBuffer() {
        val before = sweepCursor
        val page = registry.nextPoolsWithAnyToken(sweepCursor, PAGE_SIZE, sweepMints)
        sweepCursor = page.nextId
        if (page.nextId <= before) {
            sweepAtEnd = true
            return
        }
        for (pool in page.pools) {
            addSweepVaultsOf(pool)
            if (pool.spotPrice != null) sweepBuffer.addLast(PoolRead.Account(pool.address))
        }
    }

    /**
     * Adds the vaults of [pool] that the sweep reads with `getMultipleAccounts` (7.5). The AMM v4 and CPMM vaults of
     * wrapped SOL and the anchors are left out: the sweep's token-account calls read them once per sweep.
     */
    private fun addSweepVaultsOf(pool: RegistryPool) {
        val scanned = pool.dex in scannedDexSet
        if (pool.mintA in sweepMints && !(scanned && pool.mintA in readMintSet)) {
            sweepBuffer.addLast(PoolRead.Vault(VaultRef(pool.address, pool.dex, pool.vaultA, true)))
        }
        if (pool.mintB in sweepMints && !(scanned && pool.mintB in readMintSet)) {
            sweepBuffer.addLast(PoolRead.Vault(VaultRef(pool.address, pool.dex, pool.vaultB, false)))
        }
    }

    private fun sendVaultCall() {
        if (sweepVaultCall.isEmpty()) return
        val refs = ArrayList(sweepVaultCall)
        sweepVaultCall.clear()
        readVaults(refs, FIRST_PASS_PRIORITY)
    }

    private fun sendAccountCall() {
        if (sweepAccountCall.isEmpty()) return
        val pools = ArrayList(sweepAccountCall)
        sweepAccountCall.clear()
        readPoolAccounts(pools, FIRST_PASS_PRIORITY)
    }

    // ---- Helpers ----

    private fun addVaultsOf(
        pool: RegistryPool,
        mints: Set<Pubkey>,
        out: MutableCollection<VaultRef>,
    ) {
        if (pool.mintA in mints) out.add(VaultRef(pool.address, pool.dex, pool.vaultA, true))
        if (pool.mintB in mints) out.add(VaultRef(pool.address, pool.dex, pool.vaultB, false))
    }

    private fun forEachPage(
        mints: Set<Pubkey>,
        consumer: (List<RegistryPool>) -> Unit,
    ) {
        var fromId = 0
        while (!stopped) {
            val page = registry.nextPoolsWithAnyToken(fromId, PAGE_SIZE, mints)
            if (page.pools.isNotEmpty()) consumer(page.pools)
            if (page.nextId <= fromId) break
            fromId = page.nextId
        }
    }

    /** The mints whose vaults the first pass and the sweep read: wrapped SOL and the anchors the reader was given. */
    private fun readMints(): List<Pubkey> = (listOf(WRAPPED_SOL) + anchorMints).distinct()

    /** The tokens whose vaults are read: every priced token, the anchors, and wrapped SOL (architecture.md 7.5). */
    private fun readableTokens(): Set<Pubkey> {
        val priced = priceRunner.pricedTokens()
        val tokens = HashSet<Pubkey>(priced.size + anchorSet.size + 1)
        tokens.addAll(priced)
        tokens.addAll(anchorSet)
        tokens.add(WRAPPED_SOL)
        return tokens
    }

    private class VaultRef(
        val pool: Pubkey,
        val dex: String,
        val vault: Pubkey,
        val sideA: Boolean,
    )

    private sealed interface PoolRead {
        class Vault(
            val ref: VaultRef,
        ) : PoolRead

        class Account(
            val pool: Pubkey,
        ) : PoolRead
    }

    companion object {
        /** Wrapped SOL; its vaults are always read (architecture.md 7.5). */
        val WRAPPED_SOL: Pubkey = Pubkey.fromBase58("So11111111111111111111111111111111111111112")

        /** The AMM v4 vault authority (architecture.md 7.5). */
        const val RAYDIUM_AMM_DEX = "Raydium AMM v4"

        /** The CPMM vault authority (architecture.md 7.5). */
        const val RAYDIUM_CPMM_DEX = "Raydium CPMM"

        /** The amount of a token account: the `u64` at bytes 64 to 71, for both token programs (7.5). */
        private val AMOUNT_SLICE = DataSlice(64, 8)

        /** Priority 3: liquidity checks and new prices (architecture.md 7.6). */
        private const val LIQUIDITY_PRIORITY = 3

        /** Priority 3: the vaults of a token that gets a price while running (7.5). */
        private const val NEW_PRICE_PRIORITY = 3

        /** Priority 5: the sweep and the first pass (architecture.md 7.6). */
        private const val FIRST_PASS_PRIORITY = 5

        /** The due liquidity checks are sent this often; fixed in code (architecture.md 7.5). */
        private val CHECK_SEND_INTERVAL: Duration = Duration.ofSeconds(5)

        private const val MAX_PRICE_ROUNDS = 3
        private const val MAX_READ_ADDRESSES = SolanaRpc.MAX_MULTIPLE_ACCOUNTS
        private const val PAGE_SIZE = 1_000
        private const val U64_SIZE = 8
        private const val AWAIT_POLL_MILLIS = 100L
        private const val STOP_WAIT_SECONDS = 5L
        private const val PRUNE_THRESHOLD = 100_000
        private val MINT_RETRY_GAP: Duration = Duration.ofMinutes(10)

        /** A failed `getTokenAccountsByOwner` call is tried again this long after the failure (7.5). */
        private val SCAN_RETRY_GAP: Duration = Duration.ofMinutes(1)
    }
}
