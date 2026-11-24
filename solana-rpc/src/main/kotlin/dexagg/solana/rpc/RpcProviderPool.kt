package dexagg.solana.rpc

import org.slf4j.LoggerFactory
import java.time.Duration
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * One provider of the [RpcProviderPool]: its [name] and [kind] from the settings, its [maxAccounts] (most addresses
 * of one `getMultipleAccounts` call it gets), and the [rpc] client that calls it.
 */
class PoolProvider(
    val name: String,
    val kind: RpcProviderKind,
    val rpc: SolanaRpc,
    val maxAccounts: Int = SolanaRpc.MAX_MULTIPLE_ACCOUNTS,
) {
    init {
        require(name.isNotBlank()) { "Provider name must not be empty." }
        require(maxAccounts in 1..SolanaRpc.MAX_MULTIPLE_ACCOUNTS) {
            "max-accounts of provider '$name' must be 1 to ${SolanaRpc.MAX_MULTIPLE_ACCOUNTS}, not $maxAccounts."
        }
    }

    override fun toString(): String = "PoolProvider(name=$name, kind=$kind, maxAccounts=$maxAccounts)"
}

/**
 * The provider pool (architecture.md 4.2, ADR-004, ADR-009): a [SolanaRpc] that sends each call to one of the
 * [providers], so callers never know which provider answered.
 *
 * * The first try of a call goes to the next up `FREE` provider in turn. Further tries go to the up free providers
 *   not yet tried, in list order from there; only then to the up `PAID` providers not yet tried, in list order.
 *   Each provider is tried at most once per call.
 * * A failure marks the provider down; a refusal (JSON-RPC code -32602) does not. Both go on to the next provider.
 * * When no provider is left, the call fails with [NoProviderAvailableException].
 * * When the calling thread is interrupted during a try, the call ends at once with that provider's [RpcException],
 *   not with [NoProviderAvailableException], and no provider changes state.
 * * After [start], a probe thread sends one `getSlot` to each down provider every [probeInterval]; a provider that
 *   answers is up again.
 *
 * Logs name providers, never their URL. Safe for many threads. [close] stops the probe and closes every provider
 * client that is [AutoCloseable]: the pool owns its clients.
 */
class RpcProviderPool(
    providers: List<PoolProvider>,
    private val probeInterval: Duration,
) : SolanaRpc,
    AutoCloseable {
    private val entries: List<Entry>
    private val turn = AtomicLong()
    private val lifecycleLock = Any()
    private var probeScheduler: ScheduledExecutorService? = null
    private var closed = false

    init {
        require(providers.isNotEmpty()) { "The provider pool needs at least one provider." }
        val names = providers.map { it.name }
        require(names.size == names.toSet().size) { "Provider names must be unique: $names" }
        require(!probeInterval.isNegative && !probeInterval.isZero) { "Probe interval must be above 0." }
        entries = providers.map { Entry(it) }
    }

    /** The provider names, in settings order. */
    val providerNames: List<String> get() = entries.map { it.provider.name }

    /** True when the provider with this [name] is up now. */
    fun isUp(name: String): Boolean =
        entries.firstOrNull { it.provider.name == name }?.up?.get()
            ?: throw IllegalArgumentException("No provider named '$name' in the pool.")

    /** Starts the probe of down providers. Calls work also before the start; a second start does nothing. */
    fun start() {
        synchronized(lifecycleLock) {
            check(!closed) { "The provider pool is closed." }
            if (probeScheduler != null) return
            val scheduler =
                ScheduledThreadPoolExecutor(1) { task ->
                    Thread(task, PROBE_THREAD_NAME).apply { isDaemon = true }
                }
            val intervalNanos = probeInterval.toNanos()
            scheduler.scheduleWithFixedDelay(::probeDownProviders, intervalNanos, intervalNanos, TimeUnit.NANOSECONDS)
            probeScheduler = scheduler
            log.info("RPC provider pool started with providers {}", providerNames)
        }
    }

    /** Stops the probe. Calls still work, but down providers stay down. [start] starts it again. */
    fun stop() {
        val scheduler =
            synchronized(lifecycleLock) {
                probeScheduler.also { probeScheduler = null }
            } ?: return
        scheduler.shutdownNow()
        if (!scheduler.awaitTermination(STOP_WAIT_SECONDS, TimeUnit.SECONDS)) {
            log.warn("The RPC provider probe did not stop within {} s", STOP_WAIT_SECONDS)
        }
        log.info("RPC provider pool stopped")
    }

    /** Stops the probe and closes the provider clients. The pool cannot start again. */
    override fun close() {
        synchronized(lifecycleLock) {
            if (closed) return
            closed = true
        }
        stop()
        entries.forEach { (it.provider.rpc as? AutoCloseable)?.close() }
    }

    override fun getSlot(): Long = call("getSlot") { it.getSlot() }

    override fun getEpochInfo(): EpochInfo = call("getEpochInfo") { it.getEpochInfo() }

    override fun getAccountInfo(address: String): AccountResult = call("getAccountInfo") { it.getAccountInfo(address) }

    override fun getMultipleAccounts(
        addresses: List<String>,
        dataSlice: DataSlice?,
    ): MultipleAccountsResult {
        require(addresses.size <= SolanaRpc.MAX_MULTIPLE_ACCOUNTS) {
            "getMultipleAccounts takes at most ${SolanaRpc.MAX_MULTIPLE_ACCOUNTS} addresses, not ${addresses.size}."
        }
        return call("getMultipleAccounts", addressCount = addresses.size) { it.getMultipleAccounts(addresses, dataSlice) }
    }

    override fun getProgramAccounts(
        programId: String,
        filters: List<AccountFilter>,
        dataSlice: DataSlice?,
        consumer: ScanConsumer,
    ): Long = scan("getProgramAccounts", consumer) { it.getProgramAccounts(programId, filters, dataSlice, consumer) }

    override fun getTokenAccountsByOwner(
        owner: String,
        mint: String,
        dataSlice: DataSlice?,
        consumer: ScanConsumer,
    ): Long = scan("getTokenAccountsByOwner", consumer) { it.getTokenAccountsByOwner(owner, mint, dataSlice, consumer) }

    /** A scan: before the same scan goes to another provider, the caller throws away what it got (4.1 "Scan shape"). */
    private fun scan(
        method: String,
        consumer: ScanConsumer,
        action: (SolanaRpc) -> Long,
    ): Long {
        var tries = 0
        return call(method) { rpc ->
            if (tries++ > 0) consumer.onRestart()
            action(rpc)
        }
    }

    /**
     * Runs [action] on providers by rule 3 until one succeeds.
     *
     * [addressCount] is the number of addresses of a `getMultipleAccounts` call; when it is set, a provider whose
     * `max-accounts` is below it is treated as tried, gets no request, and is kept for the failure message.
     */
    private fun <T> call(
        method: String,
        addressCount: Int? = null,
        action: (SolanaRpc) -> T,
    ): T {
        val tried = BooleanArray(entries.size)
        val skipped = mutableListOf<MaxAccountsSkip>()
        entries.forEachIndexed { index, entry ->
            val maxAccounts = entry.provider.maxAccounts
            if (addressCount != null && maxAccounts < addressCount) {
                tried[index] = true
                skipped += MaxAccountsSkip(entry.provider.name, maxAccounts)
            }
        }
        val errors = mutableListOf<RpcException>()
        var index = firstChoice(tried)
        while (index != null) {
            val entry = entries[index]
            tried[index] = true
            try {
                return action(entry.provider.rpc)
            } catch (e: RpcException) {
                // A call stopped by its own thread says nothing about the provider: no state change.
                if (Thread.currentThread().isInterrupted) throw e
                errors += e
                if (isRefusal(e)) {
                    log.debug("RPC provider '{}' refused {}", entry.provider.name, method)
                } else {
                    markDown(entry, e)
                }
            }
            index = nextChoice(index, tried)
        }
        throw NoProviderAvailableException(method, errors.toList(), skipped, addressCount ?: 0)
    }

    /** The first try: the next up free provider in turn (the turn moves on once per call). */
    private fun firstChoice(tried: BooleanArray): Int? {
        val ticket = turn.getAndIncrement()
        val upFree = entries.indices.filter { entries[it].isFree && entries[it].up.get() }
        if (upFree.isEmpty()) return paidChoice(tried)
        val chosen = upFree[Math.floorMod(ticket, upFree.size.toLong()).toInt()]
        return if (tried[chosen]) nextChoice(chosen, tried) else chosen
    }

    /** A further try: the next up free provider not yet tried, in list order after [last]; else a paid one. */
    private fun nextChoice(
        last: Int,
        tried: BooleanArray,
    ): Int? {
        for (step in 1..entries.size) {
            val index = (last + step) % entries.size
            val entry = entries[index]
            if (entry.isFree && !tried[index] && entry.up.get()) return index
        }
        return paidChoice(tried)
    }

    /** The first up paid provider not yet tried, in list order. */
    private fun paidChoice(tried: BooleanArray): Int? =
        entries.indices.firstOrNull {
            !entries[it].isFree && !tried[it] &&
                entries[it].up.get()
        }

    private fun markDown(
        entry: Entry,
        error: RpcException,
    ) {
        if (entry.up.compareAndSet(true, false)) {
            val code = if (error.kind == RpcErrorKind.RPC_ERROR) " (code ${error.rpcCode})" else ""
            log.warn("RPC provider '{}' is down: {} failed with {}{}", entry.provider.name, error.method, error.kind, code)
        }
    }

    /** One probe round: one `getSlot` to each down provider, all at once, each on its own virtual thread. */
    private fun probeDownProviders() {
        val down = entries.filter { !it.up.get() }
        if (down.isEmpty()) return
        val threads = down.map { entry -> Thread.ofVirtual().name("$PROBE_THREAD_NAME-${entry.provider.name}").start { probe(entry) } }
        try {
            threads.forEach { it.join() }
        } catch (e: InterruptedException) {
            // The pool is stopping.
            threads.forEach { it.interrupt() }
            Thread.currentThread().interrupt()
        }
    }

    private fun probe(entry: Entry) {
        val name = entry.provider.name
        try {
            entry.provider.rpc.getSlot()
            if (Thread.currentThread().isInterrupted) return
            if (entry.up.compareAndSet(false, true)) {
                log.info("RPC provider '{}' is up again", name)
            }
        } catch (e: RpcException) {
            log.debug("RPC provider '{}' is still down: probe failed with {}", name, e.kind)
        } catch (e: RuntimeException) {
            // An error that is not an RPC failure must not stop the probe thread; the provider stays down.
            log.warn("Probe of RPC provider '{}' failed with an unexpected {}", name, e.javaClass.simpleName)
        }
    }

    private class Entry(
        val provider: PoolProvider,
    ) {
        val isFree = provider.kind == RpcProviderKind.FREE
        val up = AtomicBoolean(true)
    }

    private companion object {
        val log = LoggerFactory.getLogger(RpcProviderPool::class.java)

        const val PROBE_THREAD_NAME = "rpc-provider-probe"
        const val STOP_WAIT_SECONDS = 5L

        /** JSON-RPC code of a refused call (ADR-009). */
        const val REFUSAL_CODE = -32602

        fun isRefusal(error: RpcException): Boolean = error.kind == RpcErrorKind.RPC_ERROR && error.rpcCode == REFUSAL_CODE
    }
}
