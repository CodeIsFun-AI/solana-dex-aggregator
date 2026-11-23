package dexagg.solana.indexer.store

import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.indexer.registry.PoolRegistry
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock

/**
 * The one part that writes the saved data while the indexer runs (architecture.md 7.10, ADR-019).
 *
 * The other parts only note a change, and a note returns at once: it never waits for the store or for a write in
 * progress. On its own thread the saver writes every [writeInterval]: removals, new pools, indexed flags, tokens, and
 * state keys. It writes the amounts too when the last amount write is [amountInterval] old, or when a state key waits.
 *
 * A write takes the data from memory as it is at that time: a new pool is read from [registry], an indexed flag is the
 * current flag, and amounts and read times are the current ones. So the saved data ends equal to the memory data.
 * Removals go first and are skipped for a pool that is in the registry again. State keys go last, only when every
 * change noted before them is written.
 *
 * A store error ends the write: the saver logs one `ERROR` line with the waiting counts, keeps every waiting change,
 * and tries again at the next write, whether or not a new change comes. The first write that works after an error logs
 * one `INFO` line. A wait for a new pool is a bit in the registry entry, not a copy, so a million waiting pools add no
 * memory; one store call holds at most [IndexStore.MAX_BATCH] items.
 *
 * [flush] writes everything that waits now, amounts included, and returns true only when all of it is written. The
 * indexer calls it at the end of the very first indexing and at stop; [stop] ends the schedule, and after it no write
 * runs.
 */
class Saver(
    private val registry: PoolRegistry,
    private val store: IndexStore,
    private val clock: Clock,
    private val writeInterval: Duration = Duration.ofSeconds(10),
    private val amountInterval: Duration = Duration.ofMinutes(5),
) : AutoCloseable {
    private val log = LoggerFactory.getLogger(Saver::class.java)
    private val notesLock = Any()
    private val writeLock = ReentrantLock()
    private val sequence = AtomicLong()

    /** Removed pools, by address, with the note number. */
    private val removals = HashMap<Pubkey, Long>()

    /** Pools whose indexed flag changed, by address, with the note number. */
    private val flags = HashMap<Pubkey, Long>()

    /** Pools whose vault amounts were read, by address, with the note number. */
    private val amounts = HashMap<Pubkey, Long>()

    /** The newest noted data of each token, with the note number. */
    private val tokens = HashMap<Pubkey, TokenNote>()

    /** The newest noted value of each state key, with the note number. */
    private val state = LinkedHashMap<String, Pair<String, Long>>()

    private var lastAmountsWrittenAt: Instant? = null
    private var hadError = false

    @Volatile
    private var stopped = false

    @Volatile
    private var executor: ScheduledExecutorService? = null

    init {
        require(!writeInterval.isNegative && !writeInterval.isZero) { "The write interval must be above 0." }
        require(!amountInterval.isNegative && !amountInterval.isZero) { "The amount interval must be above 0." }
    }

    /** Notes pools that were just added to the registry (discovery, architecture.md 7.3). Returns at once. */
    fun noteNewPools(addresses: Collection<Pubkey>) {
        if (addresses.isEmpty()) return
        // One note number for the whole batch: these pools were noted at the same moment.
        val note = sequence.incrementAndGet()
        addresses.forEach { registry.markUnsavedNew(it, note) }
    }

    /** Notes pools that were removed from the registry (discovery, architecture.md 7.3). Returns at once. */
    fun noteRemovedPools(addresses: Collection<Pubkey>) {
        if (addresses.isEmpty()) return
        synchronized(notesLock) {
            for (address in addresses) removals[address] = sequence.incrementAndGet()
        }
    }

    /** Notes pools whose indexed flag changed (price runner, architecture.md 7.4). Returns at once. */
    fun noteIndexedFlags(addresses: Collection<Pubkey>) {
        if (addresses.isEmpty()) return
        synchronized(notesLock) {
            for (address in addresses) flags[address] = sequence.incrementAndGet()
        }
    }

    /** Notes pools whose vault amounts and read time were just read (balance reader, architecture.md 7.5). */
    fun noteAmounts(addresses: Collection<Pubkey>) {
        if (addresses.isEmpty()) return
        synchronized(notesLock) {
            for (address in addresses) amounts[address] = sequence.incrementAndGet()
        }
    }

    /** Notes the newest data of a token (architecture.md 7.10). Returns at once. */
    fun noteToken(token: StoredToken) {
        synchronized(notesLock) { tokens[token.mint] = TokenNote(token, sequence.incrementAndGet()) }
    }

    /** Notes the newest value of an `index_state` key (architecture.md 7.10). Returns at once. */
    fun noteState(
        key: String,
        value: String,
    ) {
        synchronized(notesLock) { state[key] = value to sequence.incrementAndGet() }
    }

    /** Writes everything that waits now, amounts included. True only when all of it is written; false on a store error. */
    fun flush(): Boolean {
        while (true) {
            if (!write(includeAmounts = true)) return false
            if (!hasWaiting()) return true
        }
    }

    /**
     * One write like the scheduled one: amounts only when they are due or a state key waits. Returns true when the
     * pass ended without a store error.
     */
    internal fun writeNow(): Boolean = write(includeAmounts = amountsDue() || stateWaiting())

    /** Starts the writes on their own thread. */
    @Synchronized
    fun start() {
        check(executor == null && !stopped) { "The saver was already started." }
        val scheduler =
            Executors.newSingleThreadScheduledExecutor { task -> Thread(task, "saved-data-saver").apply { isDaemon = true } }
        executor = scheduler
        scheduler.scheduleWithFixedDelay(::scheduledWrite, writeInterval.toMillis(), writeInterval.toMillis(), TimeUnit.MILLISECONDS)
    }

    /** Ends the scheduled writes. The indexer calls [flush] before it, when it wants the last changes saved. */
    @Synchronized
    fun stop() {
        stopped = true
        val scheduler = executor ?: return
        executor = null
        scheduler.shutdownNow()
        scheduler.awaitTermination(STOP_WAIT_SECONDS, TimeUnit.SECONDS)
    }

    override fun close() = stop()

    private fun scheduledWrite() {
        if (stopped) return
        try {
            writeNow()
        } catch (e: Exception) {
            log.error("A saved-data write failed: {}", e.toString())
        }
    }

    private fun amountsDue(): Boolean {
        if (synchronized(notesLock) { amounts.isEmpty() }) return false
        val last = lastAmountsWrittenAt ?: return true
        return Duration.between(last, clock.instant()) >= amountInterval
    }

    private fun stateWaiting(): Boolean = synchronized(notesLock) { state.isNotEmpty() }

    private fun hasWaiting(): Boolean =
        registry.unsavedNewCount > 0 ||
            synchronized(notesLock) {
                removals.isNotEmpty() || flags.isNotEmpty() || amounts.isNotEmpty() || tokens.isNotEmpty() || state.isNotEmpty()
            }

    /**
     * One write pass, in the order of 7.10 rule 4. A store error ends it, keeps every unwritten note, and logs one
     * `ERROR` line with the waiting counts.
     */
    private fun write(includeAmounts: Boolean): Boolean {
        writeLock.lock()
        try {
            try {
                writeRemovals()
                writeNewPools()
                writeFlags()
                if (includeAmounts) writeAmounts()
                writeTokens()
                writeState()
            } catch (e: IndexStoreException) {
                logWaiting(e)
                hadError = true
                return false
            }
            if (hadError) {
                log.info("The saved data is written again after a store error.")
                hadError = false
            }
            return true
        } finally {
            writeLock.unlock()
        }
    }

    /** Removals first. A pool that is in the registry again is not removed: its new-pool note saves it. */
    private fun writeRemovals() {
        val snapshot = synchronized(notesLock) { HashMap(removals) }
        if (snapshot.isEmpty()) return
        val stillHere = ArrayList<Pubkey>()
        val gone = ArrayList<Pubkey>()
        for (address in snapshot.keys) {
            if (registry.contains(address)) stillHere.add(address) else gone.add(address)
        }
        dropUnchanged(removals, stillHere, snapshot)
        gone.chunked(IndexStore.MAX_BATCH).forEach { chunk ->
            store.removePools(chunk)
            dropUnchanged(removals, chunk, snapshot)
        }
    }

    /** Saves new pools from the registry as it is now, one batch of at most 1,000 at a time. */
    private fun writeNewPools() {
        var fromId = 0
        while (true) {
            val batch = registry.nextUnsavedNew(fromId, IndexStore.MAX_BATCH)
            if (batch.pools.isEmpty()) return
            store.savePools(batch.pools.map { it.toStored() })
            batch.pools.forEach { registry.clearUnsavedNew(it.address) }
            fromId = batch.nextId
        }
    }

    /** Saves the current indexed flag of every pool that waits, grouped by the value the store gets. */
    private fun writeFlags() {
        val snapshot = synchronized(notesLock) { HashMap(flags) }
        if (snapshot.isEmpty()) return
        val live = ArrayList<Pair<Pubkey, Boolean>>()
        val gone = ArrayList<Pubkey>()
        for (address in snapshot.keys) {
            val pool = registry.get(address)
            if (pool == null) gone.add(address) else live.add(address to pool.indexed)
        }
        dropUnchanged(flags, gone, snapshot)
        for ((indexed, addresses) in live.groupBy({ it.second }, { it.first })) {
            addresses.chunked(IndexStore.MAX_BATCH).forEach { chunk ->
                store.setIndexed(chunk, indexed)
                dropUnchanged(flags, chunk, snapshot)
            }
        }
    }

    /**
     * Saves the current amounts, read time, and spot price of every pool that waits (architecture.md 7.10 rule 3,
     * ADR-024). A pool is written when its amounts were read or it has a spot price; both are taken from the registry
     * as they are now.
     */
    private fun writeAmounts() {
        val snapshot = synchronized(notesLock) { HashMap(amounts) }
        if (snapshot.isEmpty()) return
        val updates = ArrayList<AmountUpdate>()
        val gone = ArrayList<Pubkey>()
        for (address in snapshot.keys) {
            val pool = registry.get(address)
            if (pool == null || (pool.amountsReadAt == null && pool.spotPrice == null)) {
                gone.add(address)
            } else {
                updates.add(AmountUpdate(address, pool.amountA, pool.amountB, pool.amountsReadAt, pool.spotPrice))
            }
        }
        dropUnchanged(amounts, gone, snapshot)
        updates.chunked(IndexStore.MAX_BATCH).forEach { chunk ->
            store.saveAmounts(chunk)
            dropUnchanged(amounts, chunk.map { it.address }, snapshot)
        }
        lastAmountsWrittenAt = clock.instant()
    }

    /** Saves the newest noted data of every token. */
    private fun writeTokens() {
        val snapshot = synchronized(notesLock) { HashMap(tokens) }
        if (snapshot.isEmpty()) return
        snapshot.values.map { it.data }.chunked(IndexStore.MAX_BATCH).forEach { chunk ->
            store.saveTokens(chunk)
            synchronized(notesLock) { chunk.forEach { token -> if (tokens[token.mint]?.data == token) tokens.remove(token.mint) } }
        }
    }

    /**
     * State keys last, in note order. A key is written only when every change noted before it is written, also one
     * noted while this pass runs (architecture.md 7.10 rule 4). An earlier key that still waits stops the later ones.
     */
    private fun writeState() {
        val snapshot = synchronized(notesLock) { state.entries.map { it.key to it.value }.sortedBy { it.second.second } }
        for ((key, entry) in snapshot) {
            if (earlierChangeWaits(entry.second)) return
            store.setState(key, entry.first)
            synchronized(notesLock) { if (state[key] == entry) state.remove(key) }
        }
    }

    /** True when a change noted before [note] still waits: a pool, a flag, an amount, a token, or a new pool. */
    private fun earlierChangeWaits(note: Long): Boolean =
        registry.hasUnsavedNewNotedBefore(note) ||
            synchronized(notesLock) {
                removals.values.any { it < note } ||
                    flags.values.any { it < note } ||
                    amounts.values.any { it < note } ||
                    tokens.values.any { it.seq < note }
            }

    /** Drops the notes that are unchanged since [snapshot]; a newer note for the same address stays. */
    private fun dropUnchanged(
        notes: HashMap<Pubkey, Long>,
        addresses: Collection<Pubkey>,
        snapshot: Map<Pubkey, Long>,
    ) {
        if (addresses.isEmpty()) return
        synchronized(notesLock) {
            for (address in addresses) if (notes[address] == snapshot[address]) notes.remove(address)
        }
    }

    private fun logWaiting(error: IndexStoreException) {
        val counts =
            WaitingCounts(
                removals = synchronized(notesLock) { removals.size },
                newPools = registry.unsavedNewCount,
                flags = synchronized(notesLock) { flags.size },
                amounts = synchronized(notesLock) { amounts.size },
                tokens = synchronized(notesLock) { tokens.size },
                stateKeys = synchronized(notesLock) { state.size },
            )
        log.error(
            "The saved data could not be written; every waiting change is kept and the next write tries again. Waiting: " +
                "{} removals, {} new pools, {} indexed flags, {} amounts, {} tokens, {} state keys: {}",
            counts.removals,
            counts.newPools,
            counts.flags,
            counts.amounts,
            counts.tokens,
            counts.stateKeys,
            error.message,
        )
    }

    private data class TokenNote(
        val data: StoredToken,
        val seq: Long,
    )

    private data class WaitingCounts(
        val removals: Int,
        val newPools: Int,
        val flags: Int,
        val amounts: Int,
        val tokens: Int,
        val stateKeys: Int,
    )

    private companion object {
        const val STOP_WAIT_SECONDS = 5L
    }
}
