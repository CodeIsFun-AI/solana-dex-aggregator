package dexagg.solana.indexer.read

import dexagg.solana.rpc.Account
import dexagg.solana.rpc.AccountFilter
import dexagg.solana.rpc.AccountResult
import dexagg.solana.rpc.DataSlice
import dexagg.solana.rpc.EpochInfo
import dexagg.solana.rpc.MultipleAccountsResult
import dexagg.solana.rpc.NoProviderAvailableException
import dexagg.solana.rpc.ScanConsumer
import dexagg.solana.rpc.SolanaRpc
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Unit tests of the read queue (SOLANADEXA-67) with a fake [SolanaRpc]. */
class ReadQueueTest {
    private val now = Instant.parse("2026-11-03T12:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private val queues = mutableListOf<ReadQueue>()

    /** Records every call. Answers an account whose lamports are the slot, for each address. [gate] can hold a call. */
    private class FakeRpc : SolanaRpc {
        data class Call(
            val addresses: List<String>,
            val slice: DataSlice?,
        )

        val calls = CopyOnWriteArrayList<Call>()
        val inFlight = AtomicInteger()
        val maxInFlight = AtomicInteger()

        @Volatile var gate: CountDownLatch? = null

        @Volatile var failures = 0

        override fun getMultipleAccounts(
            addresses: List<String>,
            dataSlice: DataSlice?,
        ): MultipleAccountsResult {
            val now = inFlight.incrementAndGet()
            maxInFlight.accumulateAndGet(now, ::maxOf)
            try {
                calls.add(Call(addresses, dataSlice))
                gate?.await(10, TimeUnit.SECONDS)
                synchronized(this) {
                    if (failures > 0) {
                        failures--
                        throw NoProviderAvailableException("getMultipleAccounts", emptyList())
                    }
                }
                return MultipleAccountsResult(42, addresses.map { Account("owner", 7, false, it.toByteArray()) })
            } finally {
                inFlight.decrementAndGet()
            }
        }

        override fun getSlot(): Long = error("not used")

        override fun getEpochInfo(): EpochInfo = error("not used")

        override fun getAccountInfo(address: String): AccountResult = error("not used")

        override fun getProgramAccounts(
            programId: String,
            filters: List<AccountFilter>,
            dataSlice: DataSlice?,
            consumer: ScanConsumer,
        ): Long = error("not used")

        override fun getTokenAccountsByOwner(
            owner: String,
            mint: String,
            dataSlice: DataSlice?,
            consumer: ScanConsumer,
        ): Long = error("not used")
    }

    private val rpc = FakeRpc()

    @AfterEach
    fun tearDown() {
        rpc.gate?.countDown()
        queues.forEach { it.stop() }
    }

    private fun queue(
        concurrency: Int = 2,
        maxWait: Duration = Duration.ZERO,
        retryDelay: Duration = Duration.ofMillis(10),
    ) = ReadQueue(rpc, clock, concurrency, maxWait, retryDelay).also {
        queues.add(it)
        it.start()
    }

    private fun addr(n: Int) = "Addr%040d".format(n)

    private fun waitFor(
        what: String,
        condition: () -> Boolean,
    ) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!condition()) {
            check(System.nanoTime() < end) { "Timed out waiting for $what." }
            Thread.sleep(2)
        }
    }

    private fun item(
        priority: Int,
        addresses: List<String>,
        slice: DataSlice? = null,
        outcomes: MutableList<ReadOutcome> = CopyOnWriteArrayList(),
    ) = ReadWorkItem(priority, addresses, slice) { outcomes.add(it) }

    @Test
    fun `a call holds at most 100 addresses, each once, and one priority`() {
        val q = queue(concurrency = 1, maxWait = Duration.ofMillis(50))
        val done = CopyOnWriteArrayList<ReadOutcome>()
        // 30 items of 10 addresses; every second one repeats the addresses of the one before. Priority 5 has no clock.
        for (n in 0 until 30) q.add(item(5, (0 until 10).map { addr(n / 2 * 10 + it) }, outcomes = done))
        for (n in 0 until 5) q.add(item(3, listOf(addr(1000 + n)), outcomes = done))
        waitFor("all answers") { done.size == 35 }
        for (call in rpc.calls) {
            assertTrue(call.addresses.size <= 100, "call of ${call.addresses.size}")
            assertEquals(call.addresses.size, call.addresses.toSet().size)
            val priorities = call.addresses.map { if (it.startsWith("Addr0000000000000000000000000000000000100")) 3 else 5 }.toSet()
            assertEquals(1, priorities.size, "two priorities in one call")
        }
        assertTrue(done.all { it is ReadOutcome.Success })
    }

    @Test
    fun `an item gets its accounts in its own order and the context slot and time`() {
        val q = queue()
        val done = CopyOnWriteArrayList<ReadOutcome>()
        q.add(item(5, listOf(addr(3), addr(1), addr(2)), outcomes = done))
        waitFor("answer") { done.size == 1 }
        val ok = done.single() as ReadOutcome.Success
        assertEquals(42, ok.contextSlot)
        assertEquals(now, ok.receivedAt)
        assertEquals(listOf(addr(3), addr(1), addr(2)), ok.accounts.map { String(assertNotNull(it).data) })
        assertNull(ok.clockAccount)
    }

    @Test
    fun `priority 1, 2, and 4 calls hold the clock sysvar and give its account, 3 and 5 do not`() {
        val q = queue()
        for (priority in 1..5) {
            val done = CopyOnWriteArrayList<ReadOutcome>()
            q.add(item(priority, listOf(addr(priority)), outcomes = done))
            waitFor("answer $priority") { done.size == 1 }
            val ok = done.single() as ReadOutcome.Success
            val call = rpc.calls.last { addr(priority) in it.addresses }
            if (priority in setOf(1, 2, 4)) {
                assertTrue(CLOCK_SYSVAR_ADDRESS in call.addresses, "priority $priority")
                assertEquals(CLOCK_SYSVAR_ADDRESS, String(assertNotNull(ok.clockAccount).data))
            } else {
                assertTrue(CLOCK_SYSVAR_ADDRESS !in call.addresses, "priority $priority")
                assertNull(ok.clockAccount)
            }
        }
    }

    @Test
    fun `a call with the clock still holds at most 100 addresses`() {
        val q = queue(concurrency = 1, maxWait = Duration.ofMillis(100))
        val done = CopyOnWriteArrayList<ReadOutcome>()
        for (n in 0 until 3) q.add(item(1, (0 until 50).map { addr(n * 50 + it) }, outcomes = done))
        waitFor("answers") { done.size == 3 }
        assertTrue(rpc.calls.all { it.addresses.size <= 100 })
        assertTrue(rpc.calls.all { CLOCK_SYSVAR_ADDRESS in it.addresses })
    }

    @Test
    fun `items with different data slices are in different calls`() {
        val q = queue(concurrency = 1, maxWait = Duration.ofMillis(50))
        val done = CopyOnWriteArrayList<ReadOutcome>()
        q.add(item(5, listOf(addr(1)), DataSlice(0, 8), done))
        q.add(item(5, listOf(addr(2)), null, done))
        q.add(item(5, listOf(addr(3)), DataSlice(0, 8), done))
        waitFor("answers") { done.size == 3 }
        assertEquals(2, rpc.calls.size)
        assertEquals(
            setOf(addr(1), addr(3)),
            rpc.calls
                .single { it.slice != null }
                .addresses
                .toSet(),
        )
    }

    @Test
    fun `a call waits for more work until its wait time ends`() {
        val q = queue(concurrency = 1, maxWait = Duration.ofMillis(300))
        val done = CopyOnWriteArrayList<ReadOutcome>()
        q.add(item(5, listOf(addr(1)), outcomes = done))
        q.add(item(5, listOf(addr(2)), outcomes = done))
        waitFor("answers") { done.size == 2 }
        assertEquals(1, rpc.calls.size)
    }

    @Test
    fun `F-11 AC 5 with priority 4 and 5 work waiting a priority 1 item goes in the next free call slot`() {
        val gate = CountDownLatch(1)
        rpc.gate = gate
        val q = queue(concurrency = 1)
        val done = CopyOnWriteArrayList<ReadOutcome>()
        q.add(item(5, listOf(addr(100)), outcomes = done))
        waitFor("first call in flight") { rpc.inFlight.get() == 1 }
        q.add(item(5, listOf(addr(101)), outcomes = done))
        q.add(item(4, listOf(addr(102)), outcomes = done))
        q.add(item(1, listOf(addr(103)), outcomes = done))
        q.add(item(4, listOf(addr(104)), outcomes = done))
        gate.countDown()
        waitFor("all answers") { done.size == 5 }
        assertTrue(addr(103) in rpc.calls[1].addresses, "second call: ${rpc.calls[1]}")
        assertTrue(addr(102) in rpc.calls[2].addresses)
        assertTrue(addr(101) in rpc.calls[3].addresses)
    }

    @Test
    fun `at most read-concurrency calls are in flight`() {
        val gate = CountDownLatch(1)
        rpc.gate = gate
        val q = queue(concurrency = 3)
        val done = CopyOnWriteArrayList<ReadOutcome>()
        // A different data slice per item: every item needs its own call.
        for (n in 0 until 10) q.add(item(5, listOf(addr(n)), DataSlice(0, n + 1), done))
        waitFor("3 calls in flight") { rpc.inFlight.get() == 3 }
        assertEquals(3, rpc.maxInFlight.get())
        assertEquals(3, rpc.calls.size)
        gate.countDown()
        waitFor("all answers") { done.size == 10 }
        assertEquals(3, rpc.maxInFlight.get())
    }

    @Test
    fun `a failed call's work is sent again at the same priority`() {
        rpc.failures = 2
        val q = queue(concurrency = 1)
        val done = CopyOnWriteArrayList<ReadOutcome>()
        q.add(item(1, listOf(addr(1)), outcomes = done))
        waitFor("answer") { done.size == 1 }
        assertTrue(done.single() is ReadOutcome.Success)
        assertEquals(3, rpc.calls.size)
        assertTrue(rpc.calls.all { CLOCK_SYSVAR_ADDRESS in it.addresses && addr(1) in it.addresses })
    }

    @Test
    fun `a failed priority 1 call is sent again before waiting lower work`() {
        rpc.failures = 1
        val gate = CountDownLatch(1)
        rpc.gate = gate
        val q = queue(concurrency = 1, retryDelay = Duration.ZERO)
        val done = CopyOnWriteArrayList<ReadOutcome>()
        q.add(item(1, listOf(addr(1)), outcomes = done))
        waitFor("call in flight") { rpc.inFlight.get() == 1 }
        q.add(item(5, listOf(addr(2)), outcomes = done))
        gate.countDown()
        waitFor("answers") { done.size == 2 }
        assertTrue(addr(1) in rpc.calls[1].addresses)
    }

    @Test
    fun `stop ends the workers and fails waiting work`() {
        val gate = CountDownLatch(1)
        rpc.gate = gate
        val q = queue(concurrency = 1)
        val done = CopyOnWriteArrayList<ReadOutcome>()
        q.add(item(5, listOf(addr(1)), outcomes = done))
        waitFor("call in flight") { rpc.inFlight.get() == 1 }
        q.add(item(5, listOf(addr(2)), outcomes = done))
        q.stop()
        waitFor("waiting item failed") { done.any { it is ReadOutcome.Failure } }
        assertTrue((done.first { it is ReadOutcome.Failure } as ReadOutcome.Failure).error is ReadQueueStoppedException)
        waitFor("no call in flight") { rpc.inFlight.get() == 0 }
    }

    @Test
    fun `an item with too many addresses is refused`() {
        val q = queue()
        val tooMany = (0 until 100).map { addr(it) }
        q.add(item(5, tooMany))
        assertTrue(runCatching { q.add(item(1, tooMany)) }.exceptionOrNull() is IllegalArgumentException)
    }
}
