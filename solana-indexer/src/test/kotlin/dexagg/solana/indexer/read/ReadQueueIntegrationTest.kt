package dexagg.solana.indexer.read

import dexagg.solana.rpc.Account
import dexagg.solana.rpc.DataSlice
import dexagg.solana.rpc.MultipleAccountsResult
import dexagg.solana.rpc.SolanaRpc
import dexagg.solana.rpc.SolanaRpcClient
import dexagg.testsupport.fakerpc.FakeAccount
import dexagg.testsupport.fakerpc.FakeRpcServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Integration test of the read queue (SOLANADEXA-67) with the fake RPC server, slowed by a latch. */
class ReadQueueIntegrationTest {
    private lateinit var server: FakeRpcServer
    private lateinit var client: SolanaRpcClient
    private lateinit var queue: ReadQueue
    private val gate = CountDownLatch(1)

    @BeforeEach
    fun setUp() {
        server = FakeRpcServer.start()
        client = SolanaRpcClient("fake", server.url, Duration.ofSeconds(30))
    }

    @AfterEach
    fun tearDown() {
        gate.countDown()
        if (::queue.isInitialized) queue.stop()
        client.close()
        server.stop()
    }

    private fun addr(n: Int): String {
        val bytes = ByteArray(32)
        java.util.Random(n.toLong()).nextBytes(bytes)
        return dexagg.solana.dex.keys.Pubkey
            .fromBytes(bytes)
            .toBase58()
    }

    @Test
    fun `read queue sends calls to the fake server with at most read-concurrency in flight`() {
        val owner = addr(-1)
        val all = (0 until 250).map { addr(it) }
        all.forEach { server.putAccount(FakeAccount(it, owner, it.length.toLong(), false, byteArrayOf(1, 2, 3))) }
        server.putAccount(FakeAccount(CLOCK_SYSVAR_ADDRESS, owner, 1, false, ByteArray(40)))
        val inFlight = AtomicInteger()
        val maxInFlight = AtomicInteger()
        val sizes = CopyOnWriteArrayList<Int>()
        val slow =
            object : SolanaRpc by client {
                override fun getMultipleAccounts(
                    addresses: List<String>,
                    dataSlice: DataSlice?,
                ): MultipleAccountsResult {
                    maxInFlight.accumulateAndGet(inFlight.incrementAndGet(), ::maxOf)
                    try {
                        sizes.add(addresses.size)
                        gate.await(10, TimeUnit.SECONDS)
                        return client.getMultipleAccounts(addresses, dataSlice)
                    } finally {
                        inFlight.decrementAndGet()
                    }
                }
            }
        queue = ReadQueue(slow, Clock.systemUTC(), readConcurrency = 2, maxWait = Duration.ofMillis(20))
        queue.start()
        val done = CopyOnWriteArrayList<ReadOutcome>()
        // 25 items of 10 addresses, priority 4: calls of at most 99 data addresses and the clock.
        for (n in 0 until 25) queue.add(ReadWorkItem(4, all.subList(n * 10, n * 10 + 10), null) { done.add(it) })
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (inFlight.get() < 2 && System.nanoTime() < end) Thread.sleep(2)
        assertEquals(2, inFlight.get())
        gate.countDown()
        while (done.size < 25 && System.nanoTime() < end) Thread.sleep(2)
        assertEquals(25, done.size)
        assertEquals(2, maxInFlight.get())
        assertTrue(sizes.all { it <= 100 })
        assertEquals(server.requestCount("getMultipleAccounts").toInt(), sizes.size)
        done.forEach {
            val ok = it as ReadOutcome.Success
            assertEquals(10, ok.accounts.size)
            assertTrue(ok.accounts.all { account: Account? -> account != null })
            assertNotNull(ok.clockAccount)
        }
    }
}
