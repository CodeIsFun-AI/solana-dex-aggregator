package dexagg.solana.rpc.qa111

// QA acceptance tests for SOLANADEXA-111: NoProviderAvailableException names the true reason, also for providers
// skipped by max-accounts (architecture.md 4.2 rules 3 and 6, ADR-004, ADR-009). Written by QA from the task's
// criteria. They use only the public API of `solana-rpc` (RpcProviderPool, PoolProvider, SolanaRpcClient) and fake
// RPC servers. The spec `acceptance-tests/tests/rpc-pool/solanadexa-111-no-provider-reason.spec.ts` copies this file
// into a clean clone of the commit under test and runs it there. Every test name starts with its scenario ID.

import dexagg.solana.rpc.NoProviderAvailableException
import dexagg.solana.rpc.PoolProvider
import dexagg.solana.rpc.RpcErrorKind
import dexagg.solana.rpc.RpcException
import dexagg.solana.rpc.RpcProviderKind
import dexagg.solana.rpc.RpcProviderPool
import dexagg.solana.rpc.SolanaRpcClient
import dexagg.testsupport.fakerpc.FakeAccount
import dexagg.testsupport.fakerpc.FakeRpcMode
import dexagg.testsupport.fakerpc.FakeRpcServer
import dexagg.testsupport.fakerpc.Snapshot
import java.math.BigInteger
import java.net.URI
import java.time.Duration
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

class Qa111NoProviderReasonIntegrationTest {
    private val toClose = mutableListOf<AutoCloseable>()

    @AfterTest
    fun closeAll() {
        toClose.reversed().forEach { runCatching { it.close() } }
    }

    // ---------- helpers ----------

    private fun key(seed: Int): String {
        val bytes = ByteArray(32) { index -> if (index == 0) 9 else (seed * 7 + index * 3 + 1).toByte() }
        val alphabet = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
        var number = BigInteger(1, bytes)
        val text = StringBuilder()
        val base = BigInteger.valueOf(58)
        while (number > BigInteger.ZERO) {
            val (quotient, remainder) = number.divideAndRemainder(base)
            text.append(alphabet[remainder.toInt()])
            number = quotient
        }
        return text.reverse().toString()
    }

    private val program = key(1)
    private val addresses = (1..101).map { key(100 + it) }

    private fun server(): FakeRpcServer {
        val accounts = addresses.mapIndexed { i, a -> FakeAccount(a, program, 1_000L + i, false, ByteArray(8) { i.toByte() }) }
        return FakeRpcServer.start(Snapshot(slot = 5_000, epoch = 4, accounts = accounts))
            .also { toClose += AutoCloseable { it.stop() } }
    }

    private class Spec(
        val name: String,
        val kind: RpcProviderKind,
        val server: FakeRpcServer,
        val max: Int? = null,
    )

    private fun pool(vararg specs: Spec): RpcProviderPool {
        val providers =
            specs.map {
                val client = SolanaRpcClient(it.name, it.server.url, Duration.ofMillis(800))
                if (it.max == null) PoolProvider(it.name, it.kind, client) else PoolProvider(it.name, it.kind, client, it.max)
            }
        val pool = RpcProviderPool(providers, Duration.ofHours(1))
        pool.start()
        toClose += pool
        return pool
    }

    private fun FakeRpcServer.all(): Long = requestCounts().values.sum()

    /** The message of [failure] must not hold the URL of any fake server. */
    private fun assertNoUrl(
        failure: NoProviderAvailableException,
        vararg servers: FakeRpcServer,
    ) {
        val message = assertNotNull(failure.message)
        servers.forEach { server ->
            assertFalse(message.contains(server.url.toString()), "the message holds a provider URL: $message")
        }
        failure.errors.forEach { error ->
            assertFalse(error.message.orEmpty().contains("http://"), "an error message holds a URL: ${error.message}")
        }
    }

    private fun waitFor(
        what: String,
        condition: () -> Boolean,
    ) {
        val deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos()
        while (System.nanoTime() < deadline) {
            if (condition()) return
            Thread.sleep(10)
        }
        fail("timed out waiting for $what")
    }

    // ---------- scenarios ----------

    @Test
    fun `Q-111-1 every provider skipped by max-accounts is named with its limit and the address count`() {
        val f1 = server()
        val f2 = server()
        val p = server()
        val pool =
            pool(
                Spec("f1", RpcProviderKind.FREE, f1, 10),
                Spec("f2", RpcProviderKind.FREE, f2, 10),
                Spec("p", RpcProviderKind.PAID, p, 10),
            )
        val eleven = addresses.take(11)

        val failure = assertFailsWith<NoProviderAvailableException> { pool.getMultipleAccounts(eleven) }

        assertTrue(failure.errors.isEmpty(), "no provider was tried, so errors must be empty")
        assertEquals(listOf("f1", "f2", "p"), failure.skippedByMaxAccounts, "skipped names must be in list order")
        val message = assertNotNull(failure.message)
        assertTrue("'f1' (limit 10)" in message, message)
        assertTrue("'f2' (limit 10)" in message, message)
        assertTrue("'p' (limit 10)" in message, message)
        assertTrue("11 addresses" in message, message)
        assertFalse("no provider was up" in message, message)
        assertEquals(0, f1.all() + f2.all() + p.all(), "a skipped provider gets no request")
        assertTrue(pool.isUp("f1") && pool.isUp("f2") && pool.isUp("p"), "a skipped provider does not change state")
        assertNoUrl(failure, f1, f2, p)
    }

    @Test
    fun `Q-111-2 tried and skipped providers are named with their true reasons`() {
        val f1 = server()
        val f2 = server()
        val p = server()
        val pool =
            pool(
                Spec("f1", RpcProviderKind.FREE, f1),
                Spec("f2", RpcProviderKind.FREE, f2, 10),
                Spec("p", RpcProviderKind.PAID, p),
            )
        f1.mode = FakeRpcMode.DOWN
        p.mode = FakeRpcMode.DOWN
        val eleven = addresses.take(11)

        val failure = assertFailsWith<NoProviderAvailableException> { pool.getMultipleAccounts(eleven) }

        assertEquals(listOf("f1", "p"), failure.errors.map { it.providerName }, "errors must hold the tried providers in try order")
        assertEquals(listOf("f2"), failure.skippedByMaxAccounts)
        val message = assertNotNull(failure.message)
        assertTrue("'f1' HTTP_STATUS" in message, message)
        assertTrue("'p' HTTP_STATUS" in message, message)
        assertTrue("'f2' (limit 10)" in message, message)
        assertTrue("11 addresses" in message, message)
        assertFalse("no provider was up" in message, message)
        assertEquals(0, f2.all(), "the skipped provider gets no request")
        assertFalse(pool.isUp("f1"), "a failed provider is marked down")
        assertFalse(pool.isUp("p"), "a failed provider is marked down")
        assertTrue(pool.isUp("f2"), "the skipped provider stays up")
        assertNoUrl(failure, f1, f2, p)
    }

    @Test
    fun `Q-111-3 all providers down and none tried says no provider was up with an empty skipped list`() {
        val f1 = server()
        val f2 = server()
        val p = server()
        val pool =
            pool(
                Spec("f1", RpcProviderKind.FREE, f1),
                Spec("f2", RpcProviderKind.FREE, f2),
                Spec("p", RpcProviderKind.PAID, p),
            )
        f1.mode = FakeRpcMode.DOWN
        f2.mode = FakeRpcMode.DOWN
        p.mode = FakeRpcMode.DOWN
        // The first call tries every provider and marks each one down.
        assertFailsWith<NoProviderAvailableException> { pool.getSlot() }
        assertFalse(pool.isUp("f1") || pool.isUp("f2") || pool.isUp("p"))

        val failure = assertFailsWith<NoProviderAvailableException> { pool.getMultipleAccounts(addresses.take(11)) }

        assertTrue(failure.errors.isEmpty(), "no provider was tried")
        assertTrue(failure.skippedByMaxAccounts.isEmpty(), "the limits allow 11 addresses, so nothing is skipped")
        val message = assertNotNull(failure.message)
        assertTrue("no provider was up" in message, message)
        assertNoUrl(failure, f1, f2, p)
    }

    @Test
    fun `Q-111-4 no message holds a provider URL`() {
        val f1 = server()
        val f2 = server()
        val p = server()
        val pool =
            pool(
                Spec("f1", RpcProviderKind.FREE, f1),
                Spec("f2", RpcProviderKind.FREE, f2, 10),
                Spec("p", RpcProviderKind.PAID, p),
            )
        f1.mode = FakeRpcMode.DOWN
        p.mode = FakeRpcMode.DOWN

        val failure = assertFailsWith<NoProviderAvailableException> { pool.getMultipleAccounts(addresses.take(11)) }

        assertNoUrl(failure, f1, f2, p)
        assertTrue(failure.errors.isNotEmpty())
    }

    @Test
    fun `Q-111-6 provider choice is unchanged - free providers in turn, a fitting paid one takes the big call`() {
        val f1 = server()
        val f2 = server()
        val p = server()
        val pool =
            pool(
                Spec("f1", RpcProviderKind.FREE, f1, 10),
                Spec("f2", RpcProviderKind.FREE, f2, 10),
                Spec("p", RpcProviderKind.PAID, p),
            )

        repeat(6) { assertEquals(10, pool.getMultipleAccounts(addresses.take(10)).accounts.size) }
        assertEquals(3, f1.requestCount("getMultipleAccounts"))
        assertEquals(3, f2.requestCount("getMultipleAccounts"))
        assertEquals(0, p.all(), "the paid provider gets nothing while the free ones work")

        repeat(3) { assertEquals(11, pool.getMultipleAccounts(addresses.take(11)).accounts.size) }
        assertEquals(3, f1.requestCount("getMultipleAccounts"), "limit 10 skips the 11-address call")
        assertEquals(3, f2.requestCount("getMultipleAccounts"), "limit 10 skips the 11-address call")
        assertEquals(3, p.requestCount("getMultipleAccounts"), "only the fitting paid provider takes the big call")
    }

    @Test
    fun `Q-111-7 an interrupted call ends with that provider's RpcException and no provider changes state`() {
        val f1 = server()
        val f2 = server()
        val p = server()
        val pool =
            pool(
                Spec("f1", RpcProviderKind.FREE, f1),
                Spec("f2", RpcProviderKind.FREE, f2),
                Spec("p", RpcProviderKind.PAID, p),
            )
        f1.mode = FakeRpcMode.HANG
        val outcome = AtomicReference<Throwable?>(null)

        val caller =
            Thread {
                try {
                    pool.getSlot()
                } catch (e: Throwable) {
                    outcome.set(e)
                }
            }
        caller.start()
        try {
            waitFor("f1 to receive the call") { f1.requestCount("getSlot") >= 1 }
            caller.interrupt()
        } finally {
            caller.join(5_000)
        }
        assertFalse(caller.isAlive, "the call did not end after the interrupt")

        val failure = outcome.get()
        assertNotNull(failure, "the call gave no result")
        val rpcFailure = assertIs<RpcException>(failure, "an interrupted call must give the provider's RpcException")
        assertEquals("f1", rpcFailure.providerName)
        assertEquals(RpcErrorKind.TRANSPORT, rpcFailure.kind)
        assertTrue(pool.isUp("f1"), "an interrupted call does not mark the provider down")
        assertEquals(0, f2.all() + p.all(), "an interrupted call does not go to another provider")
    }
}
