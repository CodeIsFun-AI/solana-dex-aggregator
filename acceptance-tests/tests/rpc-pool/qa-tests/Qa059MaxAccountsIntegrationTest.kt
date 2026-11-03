package dexagg.solana.rpc.qa059

// QA acceptance tests for SOLANADEXA-59: the account limit per provider and call (architecture.md 3.1, 4.2 rule 3,
// ADR-012, SOLANADEXA-10 AC 2 and AC 7). Written by QA from the task's criteria. They use only the public API of
// `solana-rpc` (RpcProviderPool, PoolProvider, SolanaRpcClient, RpcObserver) and fake RPC servers.
// The spec `acceptance-tests/tests/rpc-pool/solanadexa-59-max-accounts.spec.ts` copies this file into a clean clone
// of the commit under test and runs it there. Every test name starts with its scenario ID.

import dexagg.solana.rpc.NoProviderAvailableException
import dexagg.solana.rpc.PoolProvider
import dexagg.solana.rpc.RpcCallEvent
import dexagg.solana.rpc.RpcObserver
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
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class Qa059MaxAccountsIntegrationTest {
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
        return FakeRpcServer.start(Snapshot(slot = 5_000, epoch = 4, accounts = accounts)).also { toClose += AutoCloseable { it.stop() } }
    }

    private class Events : RpcObserver {
        val list: MutableList<RpcCallEvent> = CopyOnWriteArrayList()

        override fun onCall(event: RpcCallEvent) {
            list += event
        }
    }

    private class Spec(
        val name: String,
        val kind: RpcProviderKind,
        val server: FakeRpcServer,
        val max: Int? = null,
    )

    private fun pool(
        vararg specs: Spec,
        observer: RpcObserver = RpcObserver.NONE,
    ): RpcProviderPool {
        val providers =
            specs.map {
                val client = SolanaRpcClient(it.name, it.server.url, Duration.ofMillis(800), observer)
                if (it.max == null) PoolProvider(it.name, it.kind, client) else PoolProvider(it.name, it.kind, client, it.max)
            }
        val pool = RpcProviderPool(providers, Duration.ofHours(1))
        pool.start()
        toClose += pool
        return pool
    }

    private fun FakeRpcServer.gma(): Long = requestCount("getMultipleAccounts")

    private fun FakeRpcServer.all(): Long = requestCounts().values.sum()

    // ---------- scenarios ----------

    @Test
    fun `Q-059-1 AC 2 calls of 100 addresses go only to F2, paid gets nothing`() {
        val f1 = server()
        val f2 = server()
        val p = server()
        val pool = pool(Spec("f1", RpcProviderKind.FREE, f1, 10), Spec("f2", RpcProviderKind.FREE, f2, 100), Spec("p", RpcProviderKind.PAID, p))
        repeat(8) { assertEquals(100, pool.getMultipleAccounts(addresses.take(100)).accounts.size) }
        assertEquals(0, f1.all())
        assertEquals(8, f2.gma())
        assertEquals(0, p.all())
    }

    @Test
    fun `Q-059-2 AC 7 F1 still gets calls of 10 addresses and other methods`() {
        val f1 = server()
        val f2 = server()
        val p = server()
        val pool = pool(Spec("f1", RpcProviderKind.FREE, f1, 10), Spec("f2", RpcProviderKind.FREE, f2, 100), Spec("p", RpcProviderKind.PAID, p))
        repeat(6) { pool.getMultipleAccounts(addresses.take(10)) }
        repeat(6) { pool.getSlot() }
        assertTrue(f1.gma() > 0, "F1 got no call of 10 addresses")
        assertTrue(f1.requestCount("getSlot") > 0, "F1 got no getSlot")
        assertTrue(f2.gma() > 0)
        assertEquals(0, p.all())
    }

    @Test
    fun `Q-059-3 edge - 10 addresses are allowed by limit 10, 11 are skipped`() {
        val f1 = server()
        val f2 = server()
        val pool = pool(Spec("f1", RpcProviderKind.FREE, f1, 10), Spec("f2", RpcProviderKind.FREE, f2, 100))
        repeat(6) { pool.getMultipleAccounts(addresses.take(10)) }
        assertEquals(3, f1.gma(), "10 addresses must be allowed for limit 10 (round robin)")
        f1.resetRequestCounts()
        f2.resetRequestCounts()
        repeat(6) { pool.getMultipleAccounts(addresses.take(11)) }
        assertEquals(0, f1.all())
        assertEquals(6, f2.gma())
    }

    @Test
    fun `Q-059-4 skipped provider has no request, error, or observer event`() {
        val events = Events()
        val f1 = server()
        val f2 = server()
        val pool = pool(Spec("f1", RpcProviderKind.FREE, f1, 5), Spec("f2", RpcProviderKind.FREE, f2), observer = events)
        repeat(5) { pool.getMultipleAccounts(addresses.take(50)) }
        assertEquals(0, f1.all())
        assertTrue(events.list.none { it.providerName == "f1" }, "f1 has observer events")
        assertEquals(5, events.list.count { it.providerName == "f2" })
        assertTrue(pool.isUp("f1"))
    }

    @Test
    fun `Q-059-5 every provider skipped gives NoProviderAvailable with no request`() {
        val f1 = server()
        val p = server()
        val pool = pool(Spec("f1", RpcProviderKind.FREE, f1, 10), Spec("p", RpcProviderKind.PAID, p, 20))
        val failure = assertFailsWith<NoProviderAvailableException> { pool.getMultipleAccounts(addresses.take(50)) }
        assertTrue(failure.errors.isEmpty())
        assertEquals(0, f1.all())
        assertEquals(0, p.all())
        assertTrue(pool.isUp("f1") && pool.isUp("p"))
        // the next call that fits works
        assertEquals(10, pool.getMultipleAccounts(addresses.take(10)).accounts.size)
    }

    @Test
    fun `Q-059-6 skipped F1 and F2 down - paid takes the call`() {
        val f1 = server()
        val f2 = server()
        val p = server()
        val pool = pool(Spec("f1", RpcProviderKind.FREE, f1, 10), Spec("f2", RpcProviderKind.FREE, f2, 100), Spec("p", RpcProviderKind.PAID, p))
        f2.mode = FakeRpcMode.DOWN
        assertEquals(100, pool.getMultipleAccounts(addresses.take(100)).accounts.size)
        assertEquals(0, f1.all())
        assertEquals(1, p.gma())
        assertTrue(!pool.isUp("f2"))
    }

    @Test
    fun `Q-059-7 default max-accounts is 100 - 100 allowed, 101 refused by the pool`() {
        val f1 = server()
        val pool = pool(Spec("f1", RpcProviderKind.FREE, f1))
        assertEquals(100, pool.getMultipleAccounts(addresses.take(100)).accounts.size)
        assertEquals(1, f1.gma())
        // 101 is above every possible limit; nothing is sent to the provider
        runCatching { pool.getMultipleAccounts(addresses) }
        assertEquals(1, f1.gma())
    }
}
