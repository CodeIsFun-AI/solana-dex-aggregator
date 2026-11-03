package dexagg.solana.rpc

import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.time.Duration
import java.util.concurrent.ExecutionException
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * The JSON-RPC client for one provider (architecture.md 4.1). Each call sends exactly one HTTP POST to [url] and
 * never retries. A call that gets no full answer within [requestTimeout] fails with [RpcErrorKind.TIMEOUT]. Scans
 * (`getProgramAccounts`, `getTokenAccountsByOwner`) use [scanTimeout] instead (default: the same as [requestTimeout]), for the whole call including the
 * reading of the answer. After each call, the [observer] gets one event.
 *
 * The [url] may hold an API key: it is never logged and never put in an exception message. Errors name the provider
 * by its [name]. Safe for many threads.
 *
 * A scan reads the answer as a stream and hands on each account at once: the whole body and the whole list are never
 * in memory. [close] stops the timer of scans and closes the HTTP client, if this client made it.
 */
class SolanaRpcClient(
    val name: String,
    private val url: URI,
    private val requestTimeout: Duration,
    private val observer: RpcObserver = RpcObserver.NONE,
    httpClient: HttpClient? = null,
    private val scanTimeout: Duration = requestTimeout,
) : SolanaRpc,
    AutoCloseable {
    init {
        require(name.isNotBlank()) { "Provider name must not be empty." }
        require(!requestTimeout.isNegative && !requestTimeout.isZero) { "Request timeout of provider '$name' must be above 0." }
        require(!scanTimeout.isNegative && !scanTimeout.isZero) { "Scan timeout of provider '$name' must be above 0." }
        // The message names the provider only, and the JDK error is not kept: its message holds the whole URL.
        require(isUsableUrl(url)) { "The URL of provider '$name' cannot be used: it needs http or https and a host." }
    }

    private val ownsHttpClient = httpClient == null
    private val httpClient: HttpClient = httpClient ?: HttpClient.newBuilder().connectTimeout(requestTimeout).build()
    private val nextId = AtomicLong(1)
    private val mapper = RpcAnswerReader.mapper
    private val watchdog: ScheduledThreadPoolExecutor by lazy {
        watchdogStarted.set(true)
        ScheduledThreadPoolExecutor(1) { task -> Thread(task, "rpc-scan-timer-$name").apply { isDaemon = true } }
            .apply { removeOnCancelPolicy = true }
    }
    private val watchdogStarted = AtomicBoolean(false)

    override fun getSlot(): Long =
        call("getSlot", params(commitment())) { result ->
            val slot = RpcAnswerReader.slot(result)
            slot to slot
        }

    override fun getEpochInfo(): EpochInfo =
        call("getEpochInfo", params(commitment())) { result ->
            val info = RpcAnswerReader.epochInfo(result)
            info to info.absoluteSlot
        }

    override fun getAccountInfo(address: String): AccountResult =
        call("getAccountInfo", params(mapper.nodeFactory.stringNode(address), accountConfig())) { result ->
            val answer = RpcAnswerReader.accountResult(result)
            answer to answer.contextSlot
        }

    override fun getMultipleAccounts(
        addresses: List<String>,
        dataSlice: DataSlice?,
    ): MultipleAccountsResult {
        require(addresses.size <= SolanaRpc.MAX_MULTIPLE_ACCOUNTS) {
            "getMultipleAccounts takes at most ${SolanaRpc.MAX_MULTIPLE_ACCOUNTS} addresses, not ${addresses.size}."
        }
        val list = mapper.createArrayNode()
        addresses.forEach { list.add(it) }
        return call("getMultipleAccounts", params(list, accountConfig().withSlice(dataSlice))) { result ->
            val answer = RpcAnswerReader.multipleAccounts(result, addresses.size)
            answer to answer.contextSlot
        }
    }

    override fun getProgramAccounts(
        programId: String,
        filters: List<AccountFilter>,
        dataSlice: DataSlice?,
        consumer: ScanConsumer,
    ): Long {
        val config =
            accountConfig().withSlice(dataSlice).apply {
                put("withContext", true)
                val filterList = putArray("filters")
                filters.forEach { filterList.add(filterNode(it)) }
            }
        return scanCall("getProgramAccounts", params(mapper.nodeFactory.stringNode(programId), config), consumer)
    }

    override fun getTokenAccountsByOwner(
        owner: String,
        mint: String,
        dataSlice: DataSlice?,
        consumer: ScanConsumer,
    ): Long {
        val filter = mapper.createObjectNode().put("mint", mint)
        val config = accountConfig().withSlice(dataSlice)
        return scanCall("getTokenAccountsByOwner", params(mapper.nodeFactory.stringNode(owner), filter, config), consumer)
    }

    private fun ObjectNode.withSlice(dataSlice: DataSlice?): ObjectNode {
        if (dataSlice != null) {
            putObject("dataSlice").apply {
                put("offset", dataSlice.offset)
                put("length", dataSlice.length)
            }
        }
        return this
    }

    /**
     * Sends a scan and reads its answer as a stream, within [scanTimeout] for the whole call. The consumer gets each
     * account at once. Returns the context slot.
     */
    private fun scanCall(
        method: String,
        params: ArrayNode,
        consumer: ScanConsumer,
    ): Long {
        val body = requestBody(method, params)
        val started = System.nanoTime()
        try {
            val slot = scanExchange(method, mapper.writeValueAsBytes(body), started, consumer)
            notify(method, started, RpcOutcome.Success(slot))
            return slot
        } catch (e: RpcException) {
            notify(method, started, failureOutcome(e))
            throw e
        }
    }

    private fun scanExchange(
        method: String,
        body: ByteArray,
        started: Long,
        consumer: ScanConsumer,
    ): Long {
        val deadline = started + scanTimeout.toNanos()
        val request =
            HttpRequest
                .newBuilder(url)
                .timeout(scanTimeout)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build()
        val future = httpClient.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream())
        val response: HttpResponse<InputStream> =
            try {
                future.get(maxOf(deadline - System.nanoTime(), 1L), TimeUnit.NANOSECONDS)
            } catch (e: TimeoutException) {
                future.cancel(true)
                throw scanTimeoutFailure(method)
            } catch (e: InterruptedException) {
                future.cancel(true)
                Thread.currentThread().interrupt()
                throw failure(RpcErrorKind.TRANSPORT, method, "the call was interrupted")
            } catch (e: ExecutionException) {
                if (e.cause is HttpTimeoutException) throw scanTimeoutFailure(method)
                val type = e.cause?.javaClass?.simpleName ?: "unknown error"
                val what = if (e.cause is IOException) "no connection, or the connection broke" else "the call failed"
                throw failure(RpcErrorKind.TRANSPORT, method, "$what ($type)")
            }
        val stream = response.body()
        val timedOut = AtomicBoolean(false)
        val timer =
            watchdog.schedule(
                {
                    timedOut.set(true)
                    runCatching { stream.close() }
                },
                maxOf(deadline - System.nanoTime(), 1L),
                TimeUnit.NANOSECONDS,
            )
        try {
            if (response.statusCode() !in 200..299) {
                // An error answer is small; this throws the matching problem.
                RpcAnswerReader.readResult(response.statusCode(), stream.readNBytes(MAX_ERROR_BODY))
                throw AnswerProblem(RpcErrorKind.HTTP_STATUS, "HTTP status ${response.statusCode()}")
            }
            return ScanStreamReader.read(stream, consumer)
        } catch (problem: AnswerProblem) {
            if (timedOut.get()) throw scanTimeoutFailure(method)
            throw RpcException(
                kind = problem.kind,
                providerName = name,
                method = method,
                message = problem.detail,
                rpcCode = problem.rpcCode,
                rpcMessage = problem.rpcMessage,
                httpStatus = response.statusCode(),
            )
        } catch (e: IOException) {
            if (timedOut.get()) throw scanTimeoutFailure(method)
            throw failure(RpcErrorKind.TRANSPORT, method, "the connection broke while the answer was read (${e.javaClass.simpleName})")
        } finally {
            timer.cancel(false)
            runCatching { stream.close() }
        }
    }

    private fun scanTimeoutFailure(method: String) =
        failure(RpcErrorKind.TIMEOUT, method, "no full answer within ${scanTimeout.toMillis()} ms")

    /** Closes the HTTP client, if this client made it. */
    override fun close() {
        if (watchdogStarted.get()) watchdog.shutdownNow()
        if (ownsHttpClient) httpClient.close()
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

    private fun commitment(): ObjectNode = mapper.createObjectNode().put("commitment", COMMITMENT)

    private fun accountConfig(): ObjectNode = commitment().put("encoding", ENCODING)

    private fun params(vararg values: JsonNode): ArrayNode = mapper.createArrayNode().apply { values.forEach { add(it) } }

    /** Sends one call, reads its result with [read] (value and slot), and tells the observer. */
    private fun <T> call(
        method: String,
        params: ArrayNode,
        read: (JsonNode) -> Pair<T, Long>,
    ): T {
        val body = requestBody(method, params)
        val started = System.nanoTime()
        try {
            val response = send(method, mapper.writeValueAsBytes(body))
            val (value, slot) =
                try {
                    read(RpcAnswerReader.readResult(response.statusCode(), response.body()))
                } catch (problem: AnswerProblem) {
                    throw RpcException(
                        kind = problem.kind,
                        providerName = name,
                        method = method,
                        message = problem.detail,
                        rpcCode = problem.rpcCode,
                        rpcMessage = problem.rpcMessage,
                        httpStatus = response.statusCode(),
                    )
                }
            notify(method, started, RpcOutcome.Success(slot))
            return value
        } catch (e: RpcException) {
            notify(method, started, failureOutcome(e))
            throw e
        }
    }

    private fun requestBody(
        method: String,
        params: ArrayNode,
    ): ObjectNode =
        mapper.createObjectNode().apply {
            put("jsonrpc", "2.0")
            put("id", nextId.getAndIncrement())
            put("method", method)
            set("params", params)
        }

    /** The observer outcome of [e], with the same values; the HTTP status only for the kinds of 4.1 that keep it. */
    private fun failureOutcome(e: RpcException): RpcOutcome.Failure {
        val isRpcError = e.kind == RpcErrorKind.RPC_ERROR
        val keepsStatus = isRpcError || e.kind == RpcErrorKind.HTTP_STATUS
        return RpcOutcome.Failure(
            kind = e.kind,
            rpcCode = if (isRpcError) e.rpcCode else null,
            httpStatus = if (keepsStatus) e.httpStatus else null,
            rpcMessage = if (isRpcError) e.rpcMessage else null,
        )
    }

    private fun send(
        method: String,
        body: ByteArray,
    ): HttpResponse<ByteArray> {
        val request =
            HttpRequest
                .newBuilder(url)
                .timeout(requestTimeout)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build()
        val future = httpClient.sendAsync(request, HttpResponse.BodyHandlers.ofByteArray())
        try {
            return future.get(requestTimeout.toNanos(), TimeUnit.NANOSECONDS)
        } catch (e: TimeoutException) {
            future.cancel(true)
            throw failure(RpcErrorKind.TIMEOUT, method, "no full answer within ${requestTimeout.toMillis()} ms")
        } catch (e: InterruptedException) {
            future.cancel(true)
            Thread.currentThread().interrupt()
            throw failure(RpcErrorKind.TRANSPORT, method, "the call was interrupted")
        } catch (e: ExecutionException) {
            val cause = e.cause
            if (cause is HttpTimeoutException) {
                throw failure(RpcErrorKind.TIMEOUT, method, "no full answer within ${requestTimeout.toMillis()} ms")
            }
            // Only the exception type is kept: JDK messages may hold the address, which may hold an API key.
            val type = cause?.javaClass?.simpleName ?: "unknown error"
            val what = if (cause is IOException) "no connection, or the connection broke" else "the call failed"
            throw failure(RpcErrorKind.TRANSPORT, method, "$what ($type)")
        }
    }

    private fun failure(
        kind: RpcErrorKind,
        method: String,
        detail: String,
    ) = RpcException(kind = kind, providerName = name, method = method, message = detail)

    private fun notify(
        method: String,
        started: Long,
        outcome: RpcOutcome,
    ) {
        observer.onCall(RpcCallEvent(name, method, Duration.ofNanos(System.nanoTime() - started), outcome))
    }

    override fun toString(): String = "SolanaRpcClient(name=$name)"

    private companion object {
        const val COMMITMENT = "confirmed"
        const val ENCODING = "base64"
        const val MAX_ERROR_BODY = 1 shl 20

        /** True when the JDK request builder takes [url], the same way [send] builds each request. */
        fun isUsableUrl(url: URI): Boolean {
            val scheme = url.scheme?.lowercase()
            if (scheme != "http" && scheme != "https") return false
            if (url.host.isNullOrEmpty()) return false
            return try {
                HttpRequest.newBuilder(url)
                true
            } catch (e: IllegalArgumentException) {
                false
            }
        }
    }
}
