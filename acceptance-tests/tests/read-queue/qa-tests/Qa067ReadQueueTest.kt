package dexagg.solana.indexer.qa067

import dexagg.solana.indexer.read.CLOCK_SYSVAR_ADDRESS
import dexagg.solana.indexer.read.ReadCallback
import dexagg.solana.indexer.read.ReadOutcome
import dexagg.solana.indexer.read.ReadQueue
import dexagg.solana.indexer.read.ReadWorkItem
import dexagg.solana.rpc.Account
import dexagg.solana.rpc.DataSlice
import dexagg.solana.rpc.MultipleAccountsResult
import dexagg.solana.rpc.NoProviderAvailableException
import dexagg.solana.rpc.SolanaRpc
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** QA acceptance tests of SOLANADEXA-67. Scenario IDs Q-067-n are the first word of each test name. Only the public ReadQueue and a fake SolanaRpc are used. */
class Qa067ReadQueueTest {
    private class Call(
        val addresses: List<String>,
        val slice: DataSlice?,
        val at: Long = System.nanoTime(),
    )

    private val calls = CopyOnWriteArrayList<Call>()
    private val inFlight = AtomicInteger()
    private val maxInFlight = AtomicInteger()
    private val queues = mutableListOf<ReadQueue>()
    private val now = Instant.parse("2026-11-03T12:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)

    /** Behaviour of the fake: called before each answer; may block or throw. */
    @Volatile private var beforeAnswer: (Call, Int) -> Unit = { _, _ -> }

    private fun account(address: String) = Account("Owner", 1, false, address.toByteArray())

    private val rpc: SolanaRpc =
        Proxy.newProxyInstance(SolanaRpc::class.java.classLoader, arrayOf(SolanaRpc::class.java)) { _, method, args ->
            if (method.name != "getMultipleAccounts") {
                if (method.name == "toString") "FakeRpc" else if (method.name == "hashCode") 1 else null
            } else {
                @Suppress("UNCHECKED_CAST")
                val addresses = args[0] as List<String>
                val call = Call(addresses, args[1] as DataSlice?)
                val index = calls.size
                calls.add(call)
                val now = inFlight.incrementAndGet()
                maxInFlight.updateAndGet { maxOf(it, now) }
                try {
                    try {
                        beforeAnswer(call, index)
                    } catch (e: InvocationTargetException) {
                        throw e.targetException
                    }
                    MultipleAccountsResult(777L, addresses.map { if (it.startsWith("missing")) null else account(it) })
                } finally {
                    inFlight.decrementAndGet()
                }
            }
        } as SolanaRpc

    private fun queue(
        concurrency: Int = 1,
        retryDelay: Duration = Duration.ofMillis(50),
    ): ReadQueue = ReadQueue(rpc, clock, concurrency, Duration.ofMillis(200), retryDelay).also {
        queues += it
        it.start()
    }

    @AfterEach
    fun tearDown() = queues.forEach { it.stop() }

    private class Collector : ReadCallback {
        val outcomes = CopyOnWriteArrayList<ReadOutcome>()

        override fun onOutcome(outcome: ReadOutcome) {
            outcomes += outcome
        }

        val success get() = outcomes.firstOrNull() as? ReadOutcome.Success
    }

    private fun waitFor(
        seconds: Long = 15,
        what: String = "condition",
        condition: () -> Boolean,
    ) {
        val end = System.nanoTime() + seconds * 1_000_000_000
        while (!condition()) {
            check(System.nanoTime() < end) { "Timed out waiting for $what" }
            Thread.sleep(5)
        }
    }

    private fun addrs(
        prefix: String,
        n: Int,
    ) = (1..n).map { "$prefix$it" }

    private fun item(
        priority: Int,
        addresses: List<String>,
        collector: Collector = Collector(),
        slice: DataSlice? = null,
    ) = ReadWorkItem(priority, addresses, slice, collector)

    private fun priorityOf(address: String): Int? = if (address.startsWith("p")) address[1].digitToInt() else null

    /** Blocks the first call of the fake until released. */
    private fun blockFirstCall(): CountDownLatch {
        val release = CountDownLatch(1)
        beforeAnswer = { _, index -> if (index == 0) release.await(20, TimeUnit.SECONDS) }
        return release
    }

    @Test
    fun `Q-067-1 F-11 AC 5 priority 1 goes in the next free slot before waiting priority 4 and 5`() {
        val q = queue(1)
        val release = blockFirstCall()
        q.add(item(5, listOf("p5first")))
        waitFor(what = "first call") { calls.size == 1 }
        q.add(item(5, addrs("p5x", 100 - 1)))
        q.add(item(4, listOf("p4a")))
        q.add(item(5, listOf("p5b")))
        val c1 = Collector()
        q.add(item(1, listOf("p1a"), c1))
        release.countDown()
        waitFor(what = "p1 answer") { c1.outcomes.isNotEmpty() }
        assertTrue(calls[1].addresses.contains("p1a"), "second call was ${calls[1].addresses.take(3)}")
        assertTrue(calls[1].addresses.none { it.startsWith("p4") || it.startsWith("p5") })
    }

    @Test
    fun `Q-067-2 a call never holds more than 100 addresses or two priorities`() {
        val q = queue(3)
        val collectors = mutableListOf<Collector>()
        for (priority in 1..5) {
            for (k in 0 until 7) {
                val c = Collector()
                collectors += c
                q.add(item(priority, addrs("p$priority-$k-", 37), c))
            }
        }
        waitFor(what = "all answers") { collectors.all { it.outcomes.isNotEmpty() } }
        assertTrue(calls.size >= 5)
        for (call in calls) {
            assertTrue(call.addresses.size <= 100, "call of ${call.addresses.size}")
            val priorities = call.addresses.filter { it != CLOCK_SYSVAR_ADDRESS }.map { priorityOf(it) }.toSet()
            assertEquals(1, priorities.size, "priorities $priorities")
        }
        assertTrue(collectors.all { it.outcomes.single() is ReadOutcome.Success })
    }

    @Test
    fun `Q-067-3 priority 1 2 and 4 calls hold the Clock address and priority 3 and 5 do not`() {
        val q = queue(1)
        val collectors = (1..5).associateWith { Collector() }
        for (p in 1..5) q.add(item(p, listOf("p$p-a"), collectors.getValue(p)))
        waitFor(what = "all answers") { collectors.values.all { it.outcomes.isNotEmpty() } }
        for (p in 1..5) {
            val call = calls.single { it.addresses.contains("p$p-a") }
            val expected = p in setOf(1, 2, 4)
            assertEquals(expected, call.addresses.contains(CLOCK_SYSVAR_ADDRESS), "priority $p")
            assertTrue(call.addresses.count { it == CLOCK_SYSVAR_ADDRESS } <= 1)
            val success = collectors.getValue(p).success!!
            if (expected) {
                assertEquals(CLOCK_SYSVAR_ADDRESS, String(success.clockAccount!!.data))
            } else {
                assertEquals(null, success.clockAccount)
            }
        }
    }

    @Test
    fun `Q-067-4 the Clock address counts in the 100 limit`() {
        val q = queue(1)
        val a = Collector()
        val b = Collector()
        q.add(item(1, addrs("p1a-", 60), a))
        q.add(item(1, addrs("p1b-", 60), b))
        waitFor(what = "answers") { a.outcomes.isNotEmpty() && b.outcomes.isNotEmpty() }
        assertTrue(calls.all { it.addresses.size <= 100 })
        assertTrue(calls.size >= 2)
        val c = Collector()
        q.add(item(2, addrs("p2-", 99), c))
        waitFor(what = "99") { c.outcomes.isNotEmpty() }
        assertTrue(calls.last().addresses.size <= 100)
        assertTrue(c.outcomes.single() is ReadOutcome.Success)
    }

    @Test
    fun `Q-067-5 each address is in a call once and both callers get their accounts`() {
        val q = queue(1)
        val a = Collector()
        val b = Collector()
        q.add(item(3, listOf("x1", "x2", "x3", "x3"), a))
        q.add(item(3, listOf("x3", "x2", "x4"), b))
        waitFor(what = "answers") { a.outcomes.isNotEmpty() && b.outcomes.isNotEmpty() }
        for (call in calls) assertEquals(call.addresses.size, call.addresses.toSet().size)
        assertEquals(listOf("x1", "x2", "x3"), a.success!!.accounts.map { String(it!!.data) })
        assertEquals(listOf("x3", "x2", "x4"), b.success!!.accounts.map { String(it!!.data) })
    }

    @Test
    fun `Q-067-6 items with different data slices are never in the same call`() {
        val q = queue(1)
        val a = Collector()
        val b = Collector()
        val c = Collector()
        q.add(item(3, listOf("s1"), a, DataSlice(0, 8)))
        q.add(item(3, listOf("s2"), b, null))
        q.add(item(3, listOf("s3"), c, DataSlice(8, 8)))
        waitFor(what = "answers") { listOf(a, b, c).all { it.outcomes.isNotEmpty() } }
        assertEquals(3, calls.size)
        assertEquals(DataSlice(0, 8), calls.single { it.addresses.contains("s1") }.slice)
        assertEquals(null, calls.single { it.addresses.contains("s2") }.slice)
        assertEquals(DataSlice(8, 8), calls.single { it.addresses.contains("s3") }.slice)
    }

    @Test
    fun `Q-067-7 at most read-concurrency calls are in flight with a slow server`() {
        val q = queue(3)
        val gate = CountDownLatch(1)
        beforeAnswer = { _, _ -> gate.await(20, TimeUnit.SECONDS) }
        val collectors = (0 until 9).map { Collector() }
        collectors.forEachIndexed { i, c -> q.add(item(5, addrs("p5-$i-", 100), c)) }
        waitFor(what = "3 in flight") { inFlight.get() == 3 }
        Thread.sleep(400)
        assertEquals(3, inFlight.get())
        assertEquals(3, maxInFlight.get())
        gate.countDown()
        waitFor(what = "all answers") { collectors.all { it.outcomes.isNotEmpty() } }
        assertEquals(3, maxInFlight.get())
        assertEquals(9, calls.size)
    }

    @Test
    fun `Q-067-8 a call that fails with NoProviderAvailable is sent again at the same priority`() {
        val q = queue(1)
        val release = CountDownLatch(1)
        beforeAnswer = { _, index ->
            if (index == 0) throw NoProviderAvailableException("getMultipleAccounts", emptyList())
            if (index == 1) release.await(20, TimeUnit.SECONDS)
        }
        val c = Collector()
        q.add(item(1, listOf("p1a"), c))
        waitFor(what = "second call") { calls.size >= 2 }
        // while the retry is blocked, lower priority work waits; it must not overtake a retry
        assertTrue(calls[1].addresses.contains("p1a"))
        release.countDown()
        waitFor(what = "answer") { c.outcomes.isNotEmpty() }
        assertTrue(c.outcomes.single() is ReadOutcome.Success)
        assertEquals(listOf("p1a"), c.success!!.accounts.map { String(it!!.data) })
    }

    @Test
    fun `Q-067-10 a single item is sent after about 200 ms and not at once`() {
        val q = queue(1)
        val c = Collector()
        val start = System.nanoTime()
        q.add(item(3, listOf("w1"), c))
        waitFor(what = "answer", seconds = 3) { c.outcomes.isNotEmpty() }
        val sentAfterMs = (calls.single().at - start) / 1_000_000
        assertTrue(sentAfterMs in 150..1500, "sent after $sentAfterMs ms")
    }

    @Test
    fun `Q-067-11 a full call is sent without waiting for 200 ms`() {
        val q = queue(1)
        val c = Collector()
        val start = System.nanoTime()
        q.add(item(5, addrs("f", 100), c))
        waitFor(what = "answer", seconds = 3) { c.outcomes.isNotEmpty() }
        val sentAfterMs = (calls.single().at - start) / 1_000_000
        assertTrue(sentAfterMs < 150, "sent after $sentAfterMs ms")
        assertEquals(100, calls.single().addresses.size)
    }

    @Test
    fun `Q-067-12 priority 1 and 2 work is never dropped while the queue has more work than it sends`() {
        val q = queue(2)
        val gate = CountDownLatch(1)
        beforeAnswer = { _, _ -> gate.await(20, TimeUnit.SECONDS) }
        val collectors = mutableListOf<Collector>()
        for (i in 0 until 60) {
            for (p in listOf(5, 4, 3, 2, 1)) {
                val c = Collector()
                collectors += c
                q.add(item(p, addrs("p$p-$i-", 40), c))
            }
        }
        gate.countDown()
        waitFor(seconds = 60, what = "all 300 answers") { collectors.all { it.outcomes.isNotEmpty() } }
        assertTrue(collectors.all { it.outcomes.single() is ReadOutcome.Success })
        val answered = calls.flatMap { it.addresses }.toSet()
        for (p in 1..5) for (i in 0 until 60) assertTrue("p$p-$i-1" in answered)
    }

    @Test
    fun `Q-067-13 the callback gets context slot received time and accounts in order and missing as null`() {
        val q = queue(1)
        val c = Collector()
        q.add(item(3, listOf("z1", "missing2", "z3"), c))
        waitFor(what = "answer") { c.outcomes.isNotEmpty() }
        val s = c.success!!
        assertEquals(777L, s.contextSlot)
        assertEquals(now, s.receivedAt)
        assertEquals(listOf("z1", null, "z3"), s.accounts.map { it?.let { a -> String(a.data) } })
    }

    @Test
    fun `Q-067-14 stop ends the workers waiting items get a failure and no call is sent after`() {
        val q = queue(1)
        val release = blockFirstCall()
        val inFlightItem = Collector()
        q.add(item(5, listOf("a"), inFlightItem))
        waitFor(what = "first call") { calls.size == 1 }
        val waiting = Collector()
        q.add(item(5, listOf("b"), waiting))
        val stopper = Thread { q.stop() }
        stopper.start()
        stopper.join(10_000)
        assertTrue(!stopper.isAlive, "stop() did not return")
        release.countDown()
        waitFor(what = "waiting failure") { waiting.outcomes.isNotEmpty() }
        assertTrue(waiting.outcomes.single() is ReadOutcome.Failure)
        Thread.sleep(500)
        assertEquals(1, calls.size, "a call was sent after stop")
        assertTrue(runCatching { q.add(item(5, listOf("c"))) }.isFailure)
    }

    @Test
    fun `Q-067-15 a callback that throws does not stop the queue`() {
        val q = queue(1)
        q.add(ReadWorkItem(3, listOf("t1"), null) { throw IllegalStateException("boom") })
        val c = Collector()
        q.add(item(3, listOf("t2"), c))
        waitFor(what = "answer") { c.outcomes.isNotEmpty() }
        assertTrue(c.outcomes.single() is ReadOutcome.Success)
    }
}
