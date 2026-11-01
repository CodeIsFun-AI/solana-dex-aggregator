package dexagg.solana.rpc

import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/** A base58 address of 32 bytes, all [fill] except the last one, which is [last]. */
internal fun address(
    fill: Int,
    last: Int = fill,
): String = Base58.encode(ByteArray(32) { if (it == 31) last.toByte() else fill.toByte() })

/** An observer that keeps every event. */
internal class RecordingObserver : RpcObserver {
    val events = CopyOnWriteArrayList<RpcCallEvent>()

    override fun onCall(event: RpcCallEvent) {
        events += event
    }
}

/** A scan consumer that keeps every account, and counts restarts. */
internal class RecordingConsumer : ScanConsumer {
    val accounts = mutableListOf<Pair<String, Account>>()
    var restarts = 0

    override fun onAccount(
        address: String,
        account: Account,
    ) {
        accounts += address to account
    }

    override fun onRestart() {
        restarts++
    }
}

/**
 * A small HTTP server that answers every request with a fixed [status] and [body], and keeps the request bodies.
 * For answers the fake RPC server cannot give.
 */
internal class FixedAnswerServer(
    private val status: Int,
    private val body: String,
    private val contentType: String = "application/json",
) : AutoCloseable {
    val requestBodies = CopyOnWriteArrayList<String>()
    private val executor = Executors.newVirtualThreadPerTaskExecutor()
    private val server: HttpServer =
        HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
            executor = this@FixedAnswerServer.executor
            createContext("/") { exchange ->
                requestBodies += String(exchange.requestBody.readAllBytes(), Charsets.UTF_8)
                val bytes = body.toByteArray(Charsets.UTF_8)
                exchange.responseHeaders.set("Content-Type", contentType)
                exchange.sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
                if (bytes.isNotEmpty()) exchange.responseBody.use { it.write(bytes) }
                exchange.close()
            }
            start()
        }

    val url: URI = URI.create("http://127.0.0.1:${server.address.port}/")

    override fun close() {
        server.stop(0)
        executor.shutdownNow()
    }
}
