package dexagg.solana.rpc

import org.slf4j.LoggerFactory
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import java.net.URI
import java.net.http.HttpClient
import java.net.http.WebSocket
import java.net.http.WebSocketHandshakeException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock

/**
 * [StreamSession] over the JDK `java.net.http.WebSocket` and Jackson (architecture.md 4.5, 4.6).
 *
 * The [wsUrl] may hold an API key: it is never logged and never put in an event. Logs name the provider by [providerName].
 * Received times come from [clock]. A session is live while the last slot came at most [silenceLimit] ago.
 * Safe for many threads: events reach the listener one at a time, in the order received, and `close()` never waits
 * for the listener (SOLANADEXA-84).
 */
class WebSocketStreamSession(
    override val providerName: String,
    private val wsUrl: URI,
    private val clock: Clock,
    private val silenceLimit: Duration,
    private val connectTimeout: Duration = Duration.ofSeconds(10),
    httpClient: HttpClient? = null,
) : StreamSession {
    init {
        require(providerName.isNotBlank()) { "Provider name must not be empty." }
        require(!silenceLimit.isNegative && !silenceLimit.isZero) { "Stream silence limit of provider '$providerName' must be above 0." }
        require(!connectTimeout.isNegative && !connectTimeout.isZero) { "Connect timeout of provider '$providerName' must be above 0." }
        require(wsUrl.scheme in setOf("ws", "wss") && !wsUrl.host.isNullOrEmpty()) {
            "The ws-url of provider '$providerName' cannot be used: it needs ws or wss and a host."
        }
    }

    private val log = LoggerFactory.getLogger(WebSocketStreamSession::class.java)
    private val mapper = RpcAnswerReader.mapper
    private val ownsHttpClient = httpClient == null
    private val httpClient: HttpClient = httpClient ?: HttpClient.newBuilder().connectTimeout(connectTimeout).build()

    private val opened = AtomicBoolean(false)
    private val closedSent = AtomicBoolean(false)
    private val lock = Any()

    // The one `Closed` event that is waiting to be sent, and the guard that lets one listener call run at a time.
    // [requestClosed] stores the event and a separate thread sends it once [dispatchLock] is free, so that the
    // thread calling `close()` never waits for the listener (SOLANADEXA-84, architecture.md 4.5).
    private val pendingClosed = AtomicReference<StreamEvent.Closed?>(null)
    private val closedNotifierStarted = AtomicBoolean(false)
    private val dispatchLock = ReentrantLock(true) // fair: the waiting `Closed` is not pushed back by new events

    // State below is guarded by [lock].
    private var listener: StreamListener? = null
    private var socket: WebSocket? = null
    private var closeRequested = false
    private val requestTargets = HashMap<Long, String>() // request id -> target
    private val subscriptionTargets = HashMap<Long, String>() // subscription id -> target
    private var expectedTargets: Set<String> = emptySet()
    private val confirmed = HashSet<String>()
    private var lastSlotAt: Instant? = null
    private var liveAt: Instant? = null
    private var lostLive = false

    override val liveSince: Instant? get() = synchronized(lock) { liveAt }

    override fun isLive(now: Instant): Boolean =
        synchronized(lock) {
            if (closeRequested || closedSent.get() || lostLive) return false
            val live = conditionsHold(now)
            if (!live && liveAt != null) lostLive = true // A session that stops being live never becomes live again.
            live
        }

    private fun conditionsHold(now: Instant): Boolean {
        val last = lastSlotAt ?: return false
        return confirmed.containsAll(expectedTargets) && Duration.between(last, now) <= silenceLimit
    }

    override fun open(
        subscriptions: List<ProgramSubscription>,
        listener: StreamListener,
    ) {
        check(opened.compareAndSet(false, true)) { "The stream session of provider '$providerName' was already opened." }
        require(subscriptions.map { it.programId }.toSet().size == subscriptions.size) {
            "The subscriptions of provider '$providerName' hold the same program twice."
        }
        val requests = LinkedHashMap<Long, Pair<String, ObjectNode>>()
        subscriptions.forEachIndexed { index, subscription ->
            val id = index + 1L
            requests[id] = subscription.programId to programRequest(id, subscription)
        }
        val slotId = subscriptions.size + 1L
        requests[slotId] = StreamEvent.Subscribed.SLOT_TARGET to slotRequest(slotId)
        synchronized(lock) {
            this.listener = listener
            requests.forEach { (id, pair) -> requestTargets[id] = pair.first }
            expectedTargets = requests.values.map { it.first }.toSet()
        }
        val texts = requests.values.map { mapper.writeValueAsString(it.second) }
        val builder = httpClient.newWebSocketBuilder().connectTimeout(connectTimeout)
        builder.buildAsync(wsUrl, Receiver(texts)).whenComplete { ws, error ->
            if (error != null) {
                val handshake = unwrap(error) is WebSocketHandshakeException
                log.warn(
                    "Provider '{}': the stream connection could not be opened ({}).",
                    providerName,
                    if (handshake) "handshake refused" else errorName(error),
                )
                requestClosed(StreamClosedReason.REFUSED, if (handshake) "handshake refused" else errorName(error))
            } else {
                val abortNow =
                    synchronized(lock) {
                        socket = ws
                        closeRequested
                    }
                if (abortNow) ws.abort()
            }
        }
    }

    override fun close() {
        val ws =
            synchronized(lock) {
                closeRequested = true
                socket
            }
        requestClosed(StreamClosedReason.CLOSED_BY_CLIENT, null)
        ws?.abort()
        // shutdownNow() does not wait for a connection attempt that is still pending (HttpClient.close() would).
        if (ownsHttpClient) httpClient.shutdownNow()
    }

    // ---- requests

    private fun programRequest(
        id: Long,
        subscription: ProgramSubscription,
    ): ObjectNode =
        mapper.createObjectNode().apply {
            put("jsonrpc", "2.0")
            put("id", id)
            put("method", "programSubscribe")
            putArray("params").apply {
                add(subscription.programId)
                addObject().apply {
                    put("encoding", "base64")
                    put("commitment", "confirmed")
                    val filters = putArray("filters")
                    subscription.filters.forEach { filters.add(filterNode(it)) }
                }
            }
        }

    private fun slotRequest(id: Long): ObjectNode =
        mapper.createObjectNode().apply {
            put("jsonrpc", "2.0")
            put("id", id)
            put("method", "slotSubscribe")
        }

    private fun filterNode(filter: AccountFilter): ObjectNode =
        mapper.createObjectNode().apply {
            when (filter) {
                is AccountFilter.DataSize -> {
                    put("dataSize", filter.size)
                }

                is AccountFilter.Memcmp -> {
                    putObject("memcmp").apply {
                        put("offset", filter.offset)
                        put("bytes", Base58.encode(filter.bytes))
                    }
                }
            }
        }

    // ---- messages

    internal inner class Receiver(
        private val requestTexts: List<String>,
    ) : WebSocket.Listener {
        private val buffer = StringBuilder()

        override fun onOpen(webSocket: WebSocket) {
            synchronized(lock) { socket = webSocket }
            var chain: CompletionStage<*> = CompletableFuture.completedFuture(null)
            requestTexts.forEach { text -> chain = chain.thenCompose { webSocket.sendText(text, true) } }
            chain.whenComplete { _, error ->
                if (error != null) {
                    log.warn("Provider '{}': the stream subscriptions could not be sent ({}).", providerName, errorName(error))
                    requestClosed(StreamClosedReason.ERROR, errorName(error))
                    webSocket.abort()
                }
            }
            webSocket.request(1)
        }

        override fun onText(
            webSocket: WebSocket,
            data: CharSequence,
            last: Boolean,
        ): CompletionStage<*>? {
            buffer.append(data)
            if (last) {
                val text = buffer.toString()
                buffer.setLength(0)
                try {
                    handleMessage(text)
                } catch (e: RuntimeException) {
                    log.warn("Provider '{}': a stream message was skipped ({}).", providerName, e.javaClass.simpleName)
                }
            }
            webSocket.request(1)
            return null
        }

        override fun onClose(
            webSocket: WebSocket,
            statusCode: Int,
            reason: String,
        ): CompletionStage<*>? {
            log.info("Provider '{}': the stream was closed by the server (code {}).", providerName, statusCode)
            requestClosed(StreamClosedReason.SERVER_CLOSED, "code $statusCode")
            return null
        }

        override fun onError(
            webSocket: WebSocket,
            error: Throwable,
        ) {
            log.warn("Provider '{}': the stream broke ({}).", providerName, error.javaClass.simpleName)
            requestClosed(StreamClosedReason.ERROR, error.javaClass.simpleName)
        }
    }

    private fun handleMessage(text: String) {
        val root: JsonNode =
            try {
                mapper.readTree(text)
            } catch (_: JacksonException) {
                skip("it is not JSON")
                return
            }
        if (root == null || !root.isObject) {
            skip("it is not a JSON object")
        } else if (root.has("method")) {
            handleNotification(root)
        } else if (root.has("id")) {
            handleReply(root)
        } else {
            skip("it is not a reply or a notification")
        }
    }

    private fun handleReply(root: JsonNode) {
        val id = root.get("id")?.takeIf { it.isIntegralNumber }?.longValue()
        val target = id?.let { synchronized(lock) { requestTargets.remove(it) } }
        if (target == null) {
            skip("its id is not a request of this session")
            return
        }
        val subscriptionId = root.get("result")?.takeIf { it.isIntegralNumber }?.longValue()
        if (subscriptionId == null) {
            // The session never becomes live; the stream pool drops it when it is not live in time.
            log.warn("Provider '{}': the subscription for '{}' was not confirmed.", providerName, target)
            return
        }
        val event: StreamEvent.Subscribed
        synchronized(lock) {
            subscriptionTargets[subscriptionId] = target
            confirmed += target
            event = StreamEvent.Subscribed(target)
            markLiveIfReady(clock.instant())
        }
        dispatch(event)
    }

    private fun handleNotification(root: JsonNode) {
        val method = root.get("method")?.takeIf { it.isString }?.stringValue()
        val params = root.get("params")
        val result = params?.get("result")
        val subscriptionId = params?.get("subscription")?.takeIf { it.isIntegralNumber }?.longValue()
        val target = subscriptionId?.let { synchronized(lock) { subscriptionTargets[it] } }
        if (result == null || target == null) {
            skip("it is not a notification of a confirmed subscription")
            return
        }
        when (method) {
            "slotNotification" -> {
                val slot = result.get("slot")?.takeIf { it.isIntegralNumber }?.longValue()
                if (target != StreamEvent.Subscribed.SLOT_TARGET || slot == null) {
                    skip("the slot notification cannot be read")
                    return
                }
                val now = clock.instant()
                synchronized(lock) {
                    val last = lastSlotAt
                    if (liveAt != null && last != null && Duration.between(last, now) > silenceLimit) lostLive = true
                    lastSlotAt = now
                    markLiveIfReady(now)
                }
                dispatch(StreamEvent.Slot(providerName, slot, now))
            }

            "programNotification" -> {
                val event = accountEvent(target, result)
                if (event == null) {
                    skip("the account notification cannot be read")
                    return
                }
                dispatch(event)
            }

            else -> {
                skip("its method is not known")
            }
        }
    }

    private fun accountEvent(
        programId: String,
        result: JsonNode,
    ): StreamEvent.AccountChanged? {
        val slot =
            result
                .get("context")
                ?.get("slot")
                ?.takeIf { it.isIntegralNumber }
                ?.longValue() ?: return null
        val value = result.get("value") ?: return null
        val address = value.get("pubkey")?.takeIf { it.isString }?.stringValue() ?: return null
        val account = value.get("account") ?: return null
        val owner = account.get("owner")?.takeIf { it.isString }?.stringValue() ?: return null
        val lamports = account.get("lamports")?.takeIf { it.isIntegralNumber }?.longValue() ?: return null
        val executable = account.get("executable")?.takeIf { it.isBoolean }?.booleanValue() ?: return null
        val encoded =
            account
                .get("data")
                ?.takeIf { it.isArray }
                ?.get(0)
                ?.takeIf { it.isString }
                ?.stringValue() ?: return null
        val data =
            try {
                Base64.getDecoder().decode(encoded)
            } catch (_: IllegalArgumentException) {
                return null
            }
        return StreamEvent.AccountChanged(
            providerName,
            programId,
            address,
            slot,
            Account(owner, lamports, executable, data),
            clock.instant(),
        )
    }

    /** Call with [lock] held. */
    private fun markLiveIfReady(now: Instant) {
        if (liveAt == null && !lostLive && !closeRequested && !closedSent.get() && conditionsHold(now)) liveAt = now
    }

    private fun skip(why: String) {
        log.warn("Provider '{}': a stream message was skipped because {}.", providerName, why)
    }

    // ---- events

    /**
     * Gives [event] to the listener on the calling thread, one call at a time and in the order received. When a close
     * was requested, no new event starts: the waiting `Closed` is the only event left (architecture.md 4.5).
     */
    private fun dispatch(event: StreamEvent) {
        val target = synchronized(lock) { listener } ?: return
        dispatchLock.lock()
        try {
            if (closedSent.get() || pendingClosed.get() != null) return
            invokeListener(target, event)
        } finally {
            dispatchLock.unlock()
        }
    }

    /**
     * Asks for the one `Closed` event (architecture.md 4.5). It never waits for the listener: the event is sent on
     * another thread once the listener call that is running now has ended. The first request wins.
     */
    private fun requestClosed(
        reason: StreamClosedReason,
        detail: String?,
    ) {
        if (synchronized(lock) { listener } == null) return
        if (!pendingClosed.compareAndSet(null, StreamEvent.Closed(providerName, reason, detail))) return
        startClosedNotifier()
    }

    /** Starts the one thread that sends the waiting `Closed` after the running listener call, if there is one. */
    private fun startClosedNotifier() {
        if (!closedNotifierStarted.compareAndSet(false, true)) return
        val notifier =
            Runnable {
                val target = synchronized(lock) { listener } ?: return@Runnable
                dispatchLock.lock()
                try {
                    val event = pendingClosed.get() ?: return@Runnable
                    if (closedSent.compareAndSet(false, true)) invokeListener(target, event)
                } finally {
                    dispatchLock.unlock()
                }
            }
        Thread
            .ofVirtual()
            .name("stream-closed-$providerName")
            .unstarted(notifier)
            .start()
    }

    private fun invokeListener(
        target: StreamListener,
        event: StreamEvent,
    ) {
        try {
            target.onEvent(event)
        } catch (e: RuntimeException) {
            log.warn("Provider '{}': the stream listener failed ({}).", providerName, e.javaClass.simpleName)
        }
    }

    private fun unwrap(error: Throwable): Throwable =
        if (error is java.util.concurrent.CompletionException &&
            error.cause != null
        ) {
            error.cause!!
        } else {
            error
        }

    private fun errorName(error: Throwable): String = unwrap(error).javaClass.simpleName
}
