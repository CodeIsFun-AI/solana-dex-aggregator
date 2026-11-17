package dexagg.testsupport.fakerpc

import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The order in which the fake stream sends its messages: the answer to a subscribe request goes out before any
 * notification of that subscription, also when the slot changes or an account is put at the same moment on
 * another thread (architecture.md 4.4, fixed detail "Order of an answer and notifications"; SOLANADEXA-106).
 */
class StreamOrderIntegrationTest {
    private lateinit var server: FakeRpcServer
    private val clients = mutableListOf<StreamClient>()
    private val program = TestAddresses.address(7)

    /** Many connections, so that the race with the other threads is likely to happen on a fault. */
    private val clientCount = 50

    @BeforeTest
    fun start() {
        server = FakeRpcServer.start(Snapshot(slot = 100, epoch = 1))
    }

    @AfterTest
    fun stop() {
        clients.forEach { runCatching { it.close() } }
        server.stop()
    }

    private fun connect(): StreamClient = StreamClient.connect(server.wsUrl).also { clients += it }

    private fun awaitCondition(
        what: String,
        condition: () -> Boolean,
    ) {
        val limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(StreamClient.TIMEOUT_SECONDS)
        while (!condition()) {
            if (System.nanoTime() > limit) fail("Did not happen in time: $what")
            Thread.onSpinWait()
        }
    }

    /** Runs [work] again and again on [threads] threads until it is closed. */
    private class Hammer(
        private val stop: AtomicBoolean,
        private val threads: List<Thread>,
    ) : AutoCloseable {
        override fun close() {
            stop.set(true)
            threads.forEach { it.join(TimeUnit.SECONDS.toMillis(StreamClient.TIMEOUT_SECONDS)) }
        }
    }

    /** Runs [work] on [threads] threads again and again, with no pause, until the [Hammer] is closed. */
    private fun hammer(
        name: String,
        threads: Int,
        work: () -> Unit,
    ): Hammer {
        val stop = AtomicBoolean(false)
        val started =
            (1..threads).map { index ->
                Thread(
                    {
                        while (!stop.get()) work()
                    },
                    "$name-$index",
                ).apply {
                    isDaemon = true
                    start()
                }
            }
        return Hammer(stop, started)
    }

    // ---- slot order

    @Test
    fun `in UP the answer to slotSubscribe goes out before its first slotNotification while the slot changes`() {
        checkSlotOrder(StreamMode.UP)
    }

    @Test
    fun `in DROP the answer to slotSubscribe goes out before its first slotNotification while the slot changes`() {
        checkSlotOrder(StreamMode.DROP)
    }

    private fun checkSlotOrder(mode: StreamMode) {
        server.streamMode = mode
        val slot = AtomicLong(10_000)
        val subscribed = mutableListOf<Pair<StreamClient, Int>>()
        // The slot keeps changing while the clients send their subscribe requests, and stops once all
        // subscriptions are counted, so that the checks read only the messages of that moment.
        hammer("slot-change", 1) { server.slot = slot.incrementAndGet() }.use {
            for (client in 1..clientCount) {
                val connection = connect()
                subscribed += connection to connection.request("slotSubscribe")
            }
            awaitCondition("all $clientCount slot subscriptions of mode $mode are counted") {
                server.streamSubscriptionCount("slotSubscribe") == clientCount
            }
        }
        subscribed.forEach { (client, requestId) ->
            val subscriptionId = firstAnswer(client, requestId, "slotSubscribe")
            val notification = client.nextWithin(WAIT_MILLIS) ?: fail("No slotNotification came after the answer to request $requestId")
            assertEquals(
                "slotNotification",
                notification.get("method")?.stringValue(),
                "The message after the answer to request $requestId must be a slotNotification, but was $notification",
            )
            assertEquals(
                subscriptionId,
                notification.get("params")?.get("subscription")?.longValue(),
                "The slotNotification after the answer to request $requestId carries another subscription: $notification",
            )
        }
    }

    // ---- account order

    @Test
    fun `the answer to programSubscribe goes out before its first programNotification while accounts are put`() {
        server.streamMode = StreamMode.UP
        val accounts =
            (0 until 10).map { index ->
                FakeAccount(TestAddresses.address(20, index), program, 1_000_000, false, ByteArray(8) { it.toByte() })
            }
        val next = AtomicLong(0)
        val subscribed = mutableListOf<Pair<StreamClient, Int>>()
        // Accounts keep being put while the clients send their subscribe requests, and the puts stop once all
        // subscriptions are counted, so that the checks read only the messages of that moment.
        hammer("account-put", 1) { server.putAccount(accounts[(next.getAndIncrement() % accounts.size).toInt()]) }.use {
            for (client in 1..clientCount) {
                val connection = connect()
                subscribed += connection to connection.request("programSubscribe", program, mapOf("encoding" to "base64"))
            }
            awaitCondition("all $clientCount program subscriptions are counted") {
                server.streamSubscriptionCount("programSubscribe") == clientCount
            }
        }
        subscribed.forEach { (client, requestId) ->
            val subscriptionId = firstAnswer(client, requestId, "programSubscribe")
            val notification = client.nextWithin(WAIT_MILLIS) ?: fail("No programNotification came after the answer to request $requestId")
            assertEquals(
                "programNotification",
                notification.get("method")?.stringValue(),
                "The message after the answer to request $requestId must be a programNotification, but was $notification",
            )
            assertEquals(
                subscriptionId,
                notification.get("params")?.get("subscription")?.longValue(),
                "The programNotification after the answer to request $requestId carries another subscription: $notification",
            )
        }
    }

    /**
     * Reads the first message of [client] and checks that it is the answer to [requestId]. Returns its
     * subscription id. The first message must be the answer: any notification of this subscription must come later.
     */
    private fun firstAnswer(
        client: StreamClient,
        requestId: Int,
        method: String,
    ): Long {
        val answer = client.nextWithin(WAIT_MILLIS) ?: fail("No answer came to the $method request $requestId")
        assertEquals(
            requestId,
            answer.get("id")?.intValue(),
            "The first message after the $method request $requestId must be its answer, but was $answer",
        )
        val subscriptionId = answer.get("result")
        assertNotNull(subscriptionId, "The answer to the $method request $requestId has no result: $answer")
        assertTrue(subscriptionId.isIntegralNumber, "The answer to the $method request $requestId has no subscription id: $answer")
        return subscriptionId.longValue()
    }

    // ---- a subscription asked for in SILENT

    @Test
    fun `a slot subscription asked for in SILENT gets no answer and gets slot notifications when the mode is UP again`() {
        server.streamMode = StreamMode.SILENT
        val client = connect()
        val requestId = client.request("slotSubscribe")
        awaitCondition("the SILENT slot subscription is counted") { server.streamSubscriptionCount("slotSubscribe") == 1 }

        server.streamMode = StreamMode.UP
        server.slot = 4242

        val message = client.nextWithin(WAIT_MILLIS) ?: fail("No slotNotification came after the mode was UP again")
        assertEquals(
            null,
            message.get("id"),
            "No answer may come to the SILENT request $requestId, but the first message was $message",
        )
        assertEquals(
            "slotNotification",
            message.get("method")?.stringValue(),
            "The first message after the mode was UP again must be a slotNotification, but was $message",
        )
        assertEquals(
            4242,
            message
                .get("params")
                ?.get("result")
                ?.get("slot")
                ?.longValue(),
            "The slotNotification carries another slot: $message",
        )
        assertTrue(
            message
                .get("params")
                ?.get("subscription")
                ?.isIntegralNumber == true,
            "The slotNotification has no subscription id: $message",
        )
    }

    companion object {
        private const val WAIT_MILLIS = StreamClient.TIMEOUT_SECONDS * 1000
    }
}
