package dexagg.solana.indexer.read

import dexagg.solana.rpc.Account
import dexagg.solana.rpc.DataSlice
import dexagg.solana.rpc.NoProviderAvailableException
import dexagg.solana.rpc.RpcException
import dexagg.solana.rpc.SolanaRpc
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** The address of the Clock sysvar, read with the calls of priority 1, 2, and 4 (architecture.md 7.6). */
const val CLOCK_SYSVAR_ADDRESS = "SysvarC1ock11111111111111111111111111111111"

/** The answer for one [ReadWorkItem]. */
sealed interface ReadOutcome {
    /**
     * The read worked. [accounts] has one entry per address of the item, in the same order (`null`: the account is
     * missing). [clockAccount] is the Clock sysvar account for priority 1, 2, and 4, otherwise `null`. When the
     * item has a data slice, the clock account is sliced the same way (one call has one slice).
     */
    data class Success(
        val contextSlot: Long,
        val receivedAt: Instant,
        val accounts: List<Account?>,
        val clockAccount: Account?,
    ) : ReadOutcome

    /** The read cannot be done: the queue stopped, or the answer was not usable. */
    data class Failure(
        val error: Throwable,
    ) : ReadOutcome
}

/** Gets the outcome of a work item, on a worker thread of the queue. It must not block for long. */
fun interface ReadCallback {
    /** Called once per item. */
    fun onOutcome(outcome: ReadOutcome)
}

/**
 * Work for the read queue: [addresses] (base58, each once), an optional [dataSlice], a [priority] from 1 (first) to
 * 5, and the [callback].
 */
class ReadWorkItem(
    val priority: Int,
    addresses: List<String>,
    val dataSlice: DataSlice?,
    val callback: ReadCallback,
) {
    /** The addresses, without duplicates, in the given order. */
    val addresses: List<String> = addresses.distinct()

    init {
        require(priority in ReadQueue.HIGHEST_PRIORITY..ReadQueue.LOWEST_PRIORITY) { "Priority must be 1 to 5, not $priority." }
        require(this.addresses.isNotEmpty()) { "A work item needs at least one address." }
    }
}

/** Given to the callback of work that was still waiting when the queue stopped. */
class ReadQueueStoppedException : RuntimeException("The read queue stopped.")

/**
 * The read queue (architecture.md 7.6): all `getMultipleAccounts` work, by priority, through [rpc].
 *
 * * A call holds addresses of one priority and one data slice, each address once, at most
 *   [SolanaRpc.MAX_MULTIPLE_ACCOUNTS]. Priority 1, 2, and 4 calls also hold [CLOCK_SYSVAR_ADDRESS], which counts in
 *   the limit.
 * * A call is sent when it is full, or when its oldest item has waited [maxWait].
 * * At most [readConcurrency] calls are in flight (one worker thread each).
 * * The highest priority with work goes first; lower priorities wait. Nothing is ever dropped.
 * * A call that fails with `NoProviderAvailable` (or an [RpcException]) puts its items back at the same priority;
 *   they wait [retryDelay] before the next try.
 *
 * Any thread may call [add]. [stop] ends the workers.
 */
class ReadQueue(
    private val rpc: SolanaRpc,
    private val clock: Clock,
    private val readConcurrency: Int = DEFAULT_READ_CONCURRENCY,
    private val maxWait: Duration = DEFAULT_MAX_WAIT,
    private val retryDelay: Duration = DEFAULT_RETRY_DELAY,
) : AutoCloseable {
    private val log = LoggerFactory.getLogger(ReadQueue::class.java)
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val pending = List(LOWEST_PRIORITY) { mutableListOf<Entry>() }
    private var started = false
    private var stopped = false
    private var threads: List<Thread> = emptyList()

    init {
        require(readConcurrency >= 1) { "read-concurrency must be 1 or more, not $readConcurrency." }
    }

    private class Entry(
        val item: ReadWorkItem,
        val enqueuedAt: Long,
        var notBefore: Long,
    )

    private class Batch(
        val priority: Int,
        val dataSlice: DataSlice?,
        val entries: List<Entry>,
        val addresses: List<String>,
        val clockIncluded: Boolean,
    )

    /** Starts the workers. Calling it again does nothing. */
    fun start() {
        lock.withLock {
            check(!stopped) { "The read queue is stopped." }
            if (started) return
            started = true
            threads =
                (1..readConcurrency).map { n ->
                    Thread.ofVirtual().name("read-queue-$n").start { workerLoop() }
                }
        }
        log.info("Read queue started: concurrency {}, wait {} ms.", readConcurrency, maxWait.toMillis())
    }

    /** Adds [item]. Work is kept until a call has carried it; nothing is dropped. */
    fun add(item: ReadWorkItem) {
        require(item.addresses.size <= capacity(item.priority)) {
            "A work item of priority ${item.priority} holds at most ${capacity(item.priority)} addresses, not ${item.addresses.size}."
        }
        lock.withLock {
            check(!stopped) { "The read queue is stopped." }
            val now = System.nanoTime()
            pending[item.priority - 1].add(Entry(item, now, now))
            changed.signalAll()
        }
    }

    /** The number of items that wait, per priority (index 0 is priority 1). For tests and logs. */
    fun waitingCounts(): List<Int> = lock.withLock { pending.map { it.size } }

    /**
     * Ends the workers. Items that still wait get [ReadOutcome.Failure] with [ReadQueueStoppedException]. A call in
     * flight is interrupted.
     */
    fun stop() {
        val left: List<Entry>
        val toJoin: List<Thread>
        lock.withLock {
            if (stopped) return
            stopped = true
            left = pending.flatten()
            pending.forEach { it.clear() }
            toJoin = threads
            changed.signalAll()
        }
        toJoin.forEach { it.interrupt() }
        toJoin.forEach { it.join(STOP_JOIN_MILLIS) }
        left.forEach { deliver(it, ReadOutcome.Failure(ReadQueueStoppedException())) }
        log.info("Read queue stopped.")
    }

    override fun close() = stop()

    private fun capacity(priority: Int): Int = SolanaRpc.MAX_MULTIPLE_ACCOUNTS - if (priority.hasClock()) 1 else 0

    private fun Int.hasClock(): Boolean = this == 1 || this == 2 || this == 4

    private fun workerLoop() {
        try {
            while (true) {
                val batch = nextBatch() ?: return
                send(batch)
            }
        } catch (_: InterruptedException) {
            // stop() ends the worker
        }
    }

    /** Waits for a call that is ready and takes it from the queue; `null` when the queue stopped. */
    private fun nextBatch(): Batch? =
        lock.withLock {
            while (!stopped) {
                val now = System.nanoTime()
                var waitNanos = Long.MAX_VALUE
                for (priority in HIGHEST_PRIORITY..LOWEST_PRIORITY) {
                    val eligible = pending[priority - 1].filter { it.notBefore - now <= 0 }
                    pending[priority - 1].forEach { if (it.notBefore - now > 0) waitNanos = minOf(waitNanos, it.notBefore - now) }
                    if (eligible.isEmpty()) continue
                    val (batch, full) = assemble(priority, eligible)
                    val fillLeft = maxWait.toNanos() - (now - batch.entries.minOf { it.enqueuedAt })
                    if (full || fillLeft <= 0) {
                        pending[priority - 1].removeAll(batch.entries.toSet())
                        return@withLock batch
                    }
                    // Higher priority first: lower priorities wait while this call fills.
                    waitNanos = minOf(waitNanos, fillLeft)
                    break
                }
                if (waitNanos == Long.MAX_VALUE) changed.await() else changed.awaitNanos(waitNanos)
            }
            null
        }

    /** The next call of [priority] from the [eligible] items, and whether it is full. */
    private fun assemble(
        priority: Int,
        eligible: List<Entry>,
    ): Pair<Batch, Boolean> {
        val slice = eligible.first().item.dataSlice
        val limit = SolanaRpc.MAX_MULTIPLE_ACCOUNTS
        val addresses = LinkedHashSet<String>()
        if (priority.hasClock()) addresses.add(CLOCK_SYSVAR_ADDRESS)
        val taken = mutableListOf<Entry>()
        var leftOut = false
        for (entry in eligible) {
            if (entry.item.dataSlice != slice) continue
            val extra = entry.item.addresses.count { it !in addresses }
            if (addresses.size + extra > limit) {
                leftOut = true
                continue
            }
            addresses.addAll(entry.item.addresses)
            taken.add(entry)
        }
        val batch = Batch(priority, slice, taken, addresses.toList(), priority.hasClock())
        return batch to (leftOut || addresses.size >= limit)
    }

    private fun send(batch: Batch) {
        val result =
            try {
                rpc.getMultipleAccounts(batch.addresses, batch.dataSlice)
            } catch (e: InterruptedException) {
                throw e
            } catch (e: Exception) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                if (e is NoProviderAvailableException || e is RpcException) {
                    putBack(batch, e)
                } else {
                    log.warn("A read call failed: {}", e.toString())
                    batch.entries.forEach { deliver(it, ReadOutcome.Failure(e)) }
                }
                return
            }
        if (result.accounts.size != batch.addresses.size) {
            val error = IllegalStateException("Asked ${batch.addresses.size} accounts, got ${result.accounts.size}.")
            batch.entries.forEach { deliver(it, ReadOutcome.Failure(error)) }
            return
        }
        val receivedAt = clock.instant()
        val byAddress = batch.addresses.indices.associate { batch.addresses[it] to result.accounts[it] }
        val clockAccount = if (batch.clockIncluded) byAddress[CLOCK_SYSVAR_ADDRESS] else null
        for (entry in batch.entries) {
            val accounts = entry.item.addresses.map { byAddress[it] }
            deliver(entry, ReadOutcome.Success(result.contextSlot, receivedAt, accounts, clockAccount))
        }
    }

    private fun putBack(
        batch: Batch,
        error: Exception,
    ) {
        log.debug("A read call of priority {} failed, its work goes back: {}", batch.priority, error.message)
        val notBefore = System.nanoTime() + retryDelay.toNanos()
        lock.withLock {
            if (stopped) {
                batch.entries.forEach { deliver(it, ReadOutcome.Failure(ReadQueueStoppedException())) }
                return
            }
            batch.entries.forEach { it.notBefore = notBefore }
            pending[batch.priority - 1].addAll(0, batch.entries)
            changed.signalAll()
        }
    }

    private fun deliver(
        entry: Entry,
        outcome: ReadOutcome,
    ) {
        try {
            entry.item.callback.onOutcome(outcome)
        } catch (e: Exception) {
            log.warn("A read callback failed: {}", e.toString())
        }
    }

    companion object {
        /** Priority 1: changes of indexed pools. */
        const val HIGHEST_PRIORITY = 1

        /** Priority 5: sweep and first pass. */
        const val LOWEST_PRIORITY = 5

        /** `dexagg.indexing.read-concurrency` default. */
        const val DEFAULT_READ_CONCURRENCY = 6

        /** Longest wait of an item for its call to fill (architecture.md 7.6). */
        val DEFAULT_MAX_WAIT: Duration = Duration.ofMillis(200)

        /** How long failed work waits before its next try. */
        val DEFAULT_RETRY_DELAY: Duration = Duration.ofSeconds(1)

        private const val STOP_JOIN_MILLIS = 2000L
    }
}
