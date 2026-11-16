package dexagg.solana.rpc

import org.slf4j.LoggerFactory
import java.net.URI
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * One provider that may take part in the stream pool (architecture.md 4.7 rule 1): its [name] and [kind] from the
 * settings, and its [wsUrl]. A provider with no [wsUrl] cannot stream and is left out of the pool.
 *
 * The [wsUrl] may hold an API key, so [toString] does not show it.
 */
class StreamProvider(
    val name: String,
    val kind: RpcProviderKind,
    val wsUrl: URI?,
) {
    init {
        require(name.isNotBlank()) { "Provider name must not be empty." }
        require(wsUrl == null || (wsUrl.scheme in setOf("ws", "wss") && !wsUrl.host.isNullOrEmpty())) {
            "The ws-url of provider '$name' cannot be used: it needs ws or wss and a host."
        }
    }

    override fun toString(): String = "StreamProvider(name=$name, kind=$kind)"
}

/** One live session of the stream pool, as `status(now)` gives it (architecture.md 4.7 rule 6). */
data class LiveStreamSession(
    val providerName: String,
    val kind: RpcProviderKind,
    val liveSince: Instant,
    val lastSlotAt: Instant,
)

/**
 * The pool change stream (architecture.md 4.7, ADR-010): up to two live free stream sessions, and the paid session
 * only while no free session is live. It merges the sessions so that each account change reaches the listener once.
 */
interface PoolChangeStream : AutoCloseable {
    /**
     * Opens the first sessions (architecture.md 4.7 rule 9). The pool opens no session before it is called. A second
     * call does nothing.
     */
    fun start()

    /**
     * The live sessions at [now], each with its provider name, kind, the time it became live, and the received time
     * of its last `Slot` event (architecture.md 4.7 rule 6).
     */
    fun status(now: Instant): List<LiveStreamSession>

    /**
     * Closes every session and returns at once (architecture.md 4.7 rule 9). Afterwards the pool opens no session,
     * starts no wait, and passes no new event on; a listener call that is running may still end.
     */
    override fun close()
}

/**
 * [PoolChangeStream] over one [StreamSession] per provider (architecture.md 4.7, PD-21).
 *
 * * Only [providers] with a `ws-url` take part. The pool keeps up to [MAX_FREE_SESSIONS] free sessions live, taking
 *   the free providers in list order; a provider that lost a session waits [probeInterval] before it is tried again.
 * * While no free session is live, the first paid provider with a `ws-url` gets a session. When a free session is
 *   live again, the paid session is closed. That close is not a loss: the paid provider does not wait.
 * * A lost session is closed, and its provider waits [probeInterval]. A session is lost at most once: the `Closed`
 *   of a session that the pool already closed starts no wait and is not logged.
 * * An account change reaches the [listener] only when its slot is higher than the last slot passed on for that
 *   address, and the pool remembers that address for the merge window: [MERGE_WINDOW] after it passed on a change of
 *   the address, it forgets the address, and the next change of it is passed on whatever its slot (ADR-023). It
 *   forgets old addresses on its check thread, so its memory follows the change rate, not the run time.
 *
 * Safe for many threads. Logs name providers, never their `ws-url`. [close] never waits for a session.
 */
class StreamPool(
    providers: List<StreamProvider>,
    private val subscriptions: List<ProgramSubscription>,
    private val listener: StreamListener,
    private val clock: Clock,
    private val probeInterval: Duration,
    private val silenceLimit: Duration,
) : PoolChangeStream {
    init {
        require(!probeInterval.isNegative && !probeInterval.isZero) { "Probe interval must be above 0." }
        require(!silenceLimit.isNegative && !silenceLimit.isZero) { "Stream silence limit must be above 0." }
        val names = providers.map { it.name }
        require(names.size == names.toSet().size) { "Provider names must be unique: $names" }
        val programIds = subscriptions.map { it.programId }
        require(programIds.size == programIds.toSet().size) { "The subscriptions hold the same program twice: $programIds" }
    }

    private val freeProviders: List<StreamProvider> = providers.filter { it.kind == RpcProviderKind.FREE && it.wsUrl != null }
    private val paidProviders: List<StreamProvider> = providers.filter { it.kind == RpcProviderKind.PAID && it.wsUrl != null }

    private val lock = Any()

    // The listener is never called while [lock] is held. This lock makes "check the last slot and the merge window"
    // and "call the listener" one step, so that two sessions cannot pass on the same change or an older slot after a
    // newer one, and the remembered time is the moment the change was passed on.
    private val deliveryLock = Any()

    // State below is guarded by [lock].
    private var started = false
    private var closed = false
    private var ticker: ScheduledExecutorService? = null
    private val sessions = LinkedHashMap<String, SessionRecord>() // provider name -> its open session
    private val waitingUntil = HashMap<String, Instant>() // provider name -> the end of its wait

    // The merge window (ADR-023). Insertion order is the order in which the addresses were passed on, so the oldest
    // address is first: that lets the check thread forget old addresses by walking from the first one.
    private val mergedByAddress = LinkedHashMap<String, MergedAddress>()
    private var lastForgetAt: Instant? = null

    /** The number of addresses the pool remembers for merging. Tests read it to check the merge window. */
    internal val rememberedAddressCount: Int
        get() = synchronized(lock) { mergedByAddress.size }

    /** Creates the session of one provider. Tests may replace it to watch the session's events; set it before [start]. */
    @Volatile
    internal var sessionFactory: (StreamProvider) -> StreamSession = { provider ->
        WebSocketStreamSession(provider.name, provider.wsUrl!!, clock, silenceLimit)
    }

    override fun start() {
        synchronized(lock) {
            check(!closed) { "The stream pool is closed." }
            if (started) return
            started = true
            evaluate(clock.instant())
        }
        startTicker()
    }

    override fun status(now: Instant): List<LiveStreamSession> =
        synchronized(lock) {
            if (closed) return emptyList()
            sessions.values.mapNotNull { record ->
                val session = record.session
                val since = session.liveSince ?: return@mapNotNull null
                val lastSlot = record.lastSlotAt ?: return@mapNotNull null
                if (!session.isLive(now)) return@mapNotNull null
                LiveStreamSession(record.provider.name, record.provider.kind, since, lastSlot)
            }
        }

    override fun close() {
        val runningTicker: ScheduledExecutorService?
        synchronized(lock) {
            if (closed) return
            closed = true
            runningTicker = ticker
            ticker = null
            // close() of a session never waits, so this stays quick (architecture.md 4.5).
            sessions.values.forEach { record -> runCatching { record.session.close() } }
            sessions.clear()
        }
        runningTicker?.shutdownNow()
    }

    // ---- checks over time

    private fun startTicker() {
        val scheduler =
            Executors.newSingleThreadScheduledExecutor { task ->
                Thread(task, TICKER_THREAD_NAME).apply { isDaemon = true }
            }
        scheduler.scheduleWithFixedDelay(::check, TICK_INTERVAL_MILLIS, TICK_INTERVAL_MILLIS, TimeUnit.MILLISECONDS)
        synchronized(lock) {
            if (closed) {
                scheduler.shutdownNow()
            } else {
                ticker = scheduler
            }
        }
    }

    /** Looks for lost sessions and for provider waits that ended. It forgets old addresses too (the merge window). */
    private fun check() {
        try {
            synchronized(lock) {
                if (closed || !started) return
                val now = clock.instant()
                forgetOldMerges(now)
                loseSilentSessions(now)
                evaluate(now)
            }
        } catch (e: RuntimeException) {
            log.warn("The stream pool check failed with {}", e.javaClass.simpleName)
        }
    }

    /**
     * Forgets the addresses whose merge window ended (architecture.md 4.7 rule 5, ADR-023). It walks from the oldest
     * address and stops at the first one still inside the window, so the cost follows the number of forgotten
     * addresses, not the map size. It runs on the existing check thread at most once per [MERGE_FORGET_INTERVAL], and
     * the check runs more often, so forgotten addresses leave memory at least once per minute of [clock].
     */
    private fun forgetOldMerges(now: Instant) {
        val last = lastForgetAt
        if (last != null && now.isBefore(last.plus(MERGE_FORGET_INTERVAL))) return
        lastForgetAt = now
        val oldestKept = now.minus(MERGE_WINDOW)
        val iterator = mergedByAddress.entries.iterator()
        while (iterator.hasNext()) {
            val passedOnAt = iterator.next().value.passedOnAt
            if (passedOnAt.isAfter(oldestKept)) return
            iterator.remove()
        }
    }

    /** A session is lost when it is still not live [silenceLimit] after it was opened, or when it stops being live (4.7 rule 4). */
    private fun loseSilentSessions(now: Instant) {
        for (record in sessions.values.toList()) {
            val session = record.session
            if (session.liveSince != null) {
                if (!session.isLive(now)) lose(record, "it stopped being live", now)
            } else if (!now.isBefore(record.openedAt.plus(silenceLimit))) {
                lose(record, "it did not become live within $silenceLimit", now)
            }
        }
    }

    // ---- sessions

    private fun evaluate(now: Instant) {
        if (closed || !started) return
        openMissingFreeSessions(now)
        if (freeSessionIsLive(now)) {
            closePaidSession()
        } else {
            openPaidSession(now)
        }
    }

    /** Fills the free slots with the first free providers in list order that have no session and are not waiting (rule 2). */
    private fun openMissingFreeSessions(now: Instant) {
        var freeSlots = MAX_FREE_SESSIONS - sessions.values.count { it.provider.kind == RpcProviderKind.FREE }
        if (freeSlots <= 0) return
        for (provider in freeProviders) {
            if (freeSlots == 0) return
            if (!isAvailable(provider, now)) continue
            openSession(provider, now)
            freeSlots--
        }
    }

    private fun freeSessionIsLive(now: Instant): Boolean =
        sessions.values.any { it.provider.kind == RpcProviderKind.FREE && it.session.isLive(now) }

    private fun openPaidSession(now: Instant) {
        if (sessions.values.any { it.provider.kind == RpcProviderKind.PAID }) return
        val provider = paidProviders.firstOrNull { isAvailable(it, now) } ?: return
        log.info("Provider '{}': the paid stream session is opened because no free stream session is live.", provider.name)
        openSession(provider, now)
    }

    private fun closePaidSession() {
        val record = sessions.values.firstOrNull { it.provider.kind == RpcProviderKind.PAID } ?: return
        sessions.remove(record.provider.name)
        log.info("Provider '{}': the paid stream session is closed because a free stream session is live again.", record.provider.name)
        record.session.close()
    }

    /** True when this provider may get a new session now: it has no session yet and it is not waiting (rule 4). */
    private fun isAvailable(
        provider: StreamProvider,
        now: Instant,
    ): Boolean = sessions[provider.name] == null && !isWaiting(provider.name, now)

    private fun isWaiting(
        providerName: String,
        now: Instant,
    ): Boolean = waitingUntil[providerName]?.let { now.isBefore(it) } == true

    private fun openSession(
        provider: StreamProvider,
        now: Instant,
    ) {
        waitingUntil.remove(provider.name)
        val session = sessionFactory(provider)
        val record = SessionRecord(provider, session, now)
        sessions[provider.name] = record
        session.open(subscriptions, SessionEvents(record))
    }

    /** [reason] says why in a few words; it never holds the `ws-url`. */
    private fun lose(
        record: SessionRecord,
        reason: String,
        now: Instant,
    ) {
        if (closed || sessions[record.provider.name] !== record) return
        sessions.remove(record.provider.name)
        waitingUntil[record.provider.name] = now.plus(probeInterval)
        log.info("Provider '{}': the stream session is lost ({}).", record.provider.name, reason)
        record.session.close()
        evaluate(now)
    }

    // ---- events

    private inner class SessionEvents(
        private val record: SessionRecord,
    ) : StreamListener {
        override fun onEvent(event: StreamEvent) {
            when (event) {
                is StreamEvent.Subscribed -> onSubscribed(record, event)
                is StreamEvent.Slot -> onSlot(record, event)
                is StreamEvent.AccountChanged -> onAccountChanged(record, event)
                is StreamEvent.Closed -> onClosed(record, event)
            }
        }
    }

    private fun onSubscribed(
        record: SessionRecord,
        event: StreamEvent.Subscribed,
    ) {
        synchronized(lock) {
            if (!isCurrent(record)) return
            logLiveIfReady(record, clock.instant())
        }
    }

    private fun onSlot(
        record: SessionRecord,
        event: StreamEvent.Slot,
    ) {
        synchronized(lock) {
            if (!isCurrent(record)) return
            record.lastSlotAt = event.receivedAt
            logLiveIfReady(record, event.receivedAt)
        }
    }

    /** Logs the one INFO line of rule 7 when a session becomes live, and closes the paid session when that session is free. */
    private fun logLiveIfReady(
        record: SessionRecord,
        now: Instant,
    ) {
        if (record.liveLogged || record.session.liveSince == null) return
        record.liveLogged = true
        log.info("Provider '{}': the stream session is live.", record.provider.name)
        if (record.provider.kind == RpcProviderKind.FREE) closePaidSession()
    }

    private fun onAccountChanged(
        record: SessionRecord,
        event: StreamEvent.AccountChanged,
    ) {
        synchronized(deliveryLock) {
            synchronized(lock) {
                if (!isCurrent(record)) return
                val now = clock.instant()
                if (!canPassOn(event, now)) return
                // Remove and add again, so that insertion order stays the order in which addresses were passed on.
                mergedByAddress.remove(event.address)
                mergedByAddress[event.address] = MergedAddress(event.slot, now)
            }
            listener.onEvent(event)
        }
    }

    /**
     * True when this change may reach the listener (architecture.md 4.7 rule 5): the address is not remembered, its
     * merge window ended, or its slot is higher than the last one passed on for the address.
     */
    private fun canPassOn(
        event: StreamEvent.AccountChanged,
        now: Instant,
    ): Boolean {
        val remembered = mergedByAddress[event.address] ?: return true
        return !now.isBefore(remembered.passedOnAt.plus(MERGE_WINDOW)) || event.slot > remembered.slot
    }

    private fun onClosed(
        record: SessionRecord,
        event: StreamEvent.Closed,
    ) {
        synchronized(lock) {
            if (!isCurrent(record)) return
            lose(record, "it ended with ${event.reason.name}", clock.instant())
        }
    }

    /** True while this record is still the session of its provider and the pool is open. */
    private fun isCurrent(record: SessionRecord): Boolean = !closed && sessions[record.provider.name] === record

    private class SessionRecord(
        val provider: StreamProvider,
        val session: StreamSession,
        val openedAt: Instant,
    ) {
        var liveLogged = false
        var lastSlotAt: Instant? = null
    }

    /** The last change of an address that the pool passed on: its slot, and the time the pool passed it on. */
    private class MergedAddress(
        val slot: Long,
        val passedOnAt: Instant,
    )

    private companion object {
        val log = LoggerFactory.getLogger(StreamPool::class.java)

        /** Most free sessions live at the same time (PD-21, architecture.md 4.7 rule 2). */
        const val MAX_FREE_SESSIONS = 2

        const val TICKER_THREAD_NAME = "stream-pool-check"

        /** How often the pool checks the clock for lost sessions and ended waits, in milliseconds. */
        const val TICK_INTERVAL_MILLIS = 50L

        /**
         * The merge window (architecture.md 4.7 rule 5, ADR-023): the pool remembers the last slot of an address while
         * less than this has passed since it passed on a change of that address. Fixed in code, not a setting.
         */
        val MERGE_WINDOW: Duration = Duration.ofMinutes(10)

        /**
         * How often the pool forgets the addresses whose merge window ended, by [clock] (ADR-023). Fixed in code, not
         * a setting: the pool holds only the addresses of about the last 11 minutes.
         */
        val MERGE_FORGET_INTERVAL: Duration = Duration.ofMinutes(1)
    }
}
