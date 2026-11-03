package dexagg.app.store.qa064

// QA acceptance tests for SOLANADEXA-64: the IndexStore on PostgreSQL (architecture.md 7.10; SOLANADEXA-11 AC 11,
// SOLANADEXA-12 AC 8, saved part). Written by QA from the criteria. They use only the public IndexStore contract through
// the JdbcIndexStore bean, and read the database tables from outside with SQL. A "restart" is a second JdbcIndexStore
// on the same database. The spec `solanadexa-64-index-store.spec.ts` copies this file into a clean clone and runs it.
// Every test name starts with its scenario ID.

import dexagg.app.store.JdbcIndexStore
import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.indexer.store.AmountUpdate
import dexagg.solana.indexer.store.IndexStateKeys
import dexagg.solana.indexer.store.IndexStore
import dexagg.solana.indexer.store.StoredPool
import dexagg.solana.indexer.store.StoredToken
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import java.math.BigInteger
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@SpringBootTest(
    properties = [
        "dexagg.rpc.providers[0].name=test-provider",
        "dexagg.rpc.providers[0].kind=FREE",
        "dexagg.rpc.providers[0].url=http://localhost:1",
    ],
)
@Testcontainers
class Qa064IndexStoreIntegrationTest {
    companion object {
        @Container
        @ServiceConnection
        @JvmStatic
        val postgres = PostgreSQLContainer("postgres:18")
    }

    @Autowired lateinit var store: JdbcIndexStore

    @Autowired lateinit var jdbc: JdbcTemplate

    @Autowired lateinit var tx: PlatformTransactionManager

    private val at = Instant.parse("2026-11-03T10:00:00Z")
    private val max64 = BigInteger("18446744073709551615")

    private fun key(n: Int): Pubkey {
        val b = ByteArray(32)
        b[0] = 7
        b[28] = (n ushr 24).toByte()
        b[29] = (n ushr 16).toByte()
        b[30] = (n ushr 8).toByte()
        b[31] = n.toByte()
        return Pubkey.fromBytes(b)
    }

    private fun pool(n: Int) = StoredPool(key(n), "Raydium CPMM", key(-1), key(-2), key(-3), key(-4))

    private fun token(n: Int, symbol: String = "T$n", decimals: Int = 6) = StoredToken(key(n + 5_000_000), key(-9), decimals, symbol, at)

    private fun restarted() = JdbcIndexStore(jdbc, tx)

    private fun loaded(s: IndexStore = store) = mutableListOf<StoredPool>().also { l -> s.loadPools { l += it } }.associateBy { it.address }

    private fun count(table: String) = jdbc.queryForObject("SELECT count(*) FROM dexagg.$table", Long::class.java)!!

    @BeforeEach
    fun clean() {
        jdbc.execute("TRUNCATE dexagg.pool, dexagg.token, dexagg.index_state")
    }

    @Test
    fun `Q-064-1 F-11 AC 11 pools saved before a restart are loaded after it with every field`() {
        val full = pool(1).copy(amountA = max64, amountB = BigInteger.ZERO, amountsReadAt = at, indexed = true)
        store.savePools(listOf(full, pool(2)))
        val after = loaded(restarted())
        assertEquals(setOf(key(1), key(2)), after.keys)
        assertEquals(full, after.getValue(key(1)))
        assertEquals(pool(2), after.getValue(key(2)))
        assertNull(after.getValue(key(2)).amountA)
        assertEquals(false, after.getValue(key(2)).indexed)
    }

    @Test
    fun `Q-064-2 F-12 AC 8 tokens saved before a restart are loaded after it with symbol and decimals`() {
        val list = listOf(token(1, "USDC", 6), token(2, "SOL", 9), token(3, "", 0), token(4, "ÉTH€", 18), token(5, "x".repeat(200), 255))
        store.saveTokens(list)
        val after = restarted().loadTokens().associateBy { it.mint }
        assertEquals(list.size, after.size)
        list.forEach { assertEquals(it, after.getValue(it.mint)) }
    }

    @Test
    fun `Q-064-3 Technical 100000 pools are saved and loaded through the consumer`() {
        val all = (1..100_000).map { pool(it) }
        store.savePools(all)
        assertEquals(100_000L, count("pool"))
        var n = 0
        restarted().loadPools {
            n++
        }
        assertEquals(100_000, n)
    }

    @Test
    fun `Q-064-4 loadPools gives rows to the consumer while the query runs, an early failure of the consumer stops it`() {
        store.savePools((1..5_000).map { pool(it) })
        var seen = 0
        val failure = runCatching { store.loadPools { if (++seen == 10) throw IllegalStateException("stop") } }.exceptionOrNull()
        assertTrue(failure != null)
        assertEquals(10, seen)
        assertEquals(5_000, loaded().size) // the store still works after it
    }

    @Test
    fun `Q-064-5 savePools inserts and updates by address, also over the batch limit`() {
        val n = IndexStore.MAX_BATCH * 2 + 1
        store.savePools((1..n).map { pool(it) })
        assertEquals(n.toLong(), count("pool"))
        store.savePools((1..n).map { pool(it).copy(dex = "Orca", indexed = true, amountA = BigInteger.TEN) })
        assertEquals(n.toLong(), count("pool"))
        val a = loaded()
        assertTrue(a.values.all { it.dex == "Orca" && it.indexed && it.amountA == BigInteger.TEN })
        store.savePools(emptyList())
        assertEquals(n, loaded().size)
    }

    @Test
    fun `Q-064-6 removePools deletes only the named pools, unknown addresses are ignored`() {
        store.savePools((1..2_500).map { pool(it) })
        store.removePools((1..2_200).map { key(it) } + key(999_999))
        assertEquals((2_201..2_500).map { key(it) }.toSet(), loaded().keys)
        store.removePools(emptyList())
        assertEquals(300, loaded().size)
    }

    @Test
    fun `Q-064-7 saveAmounts changes amounts and read time only, unknown addresses are ignored, null clears`() {
        store.savePools((1..2_100).map { pool(it).copy(indexed = it % 2 == 0) })
        val later = at.plusSeconds(300)
        store.saveAmounts((1..2_100).map { AmountUpdate(key(it), BigInteger.valueOf(it.toLong()), max64, later) } + AmountUpdate(key(-77), BigInteger.ONE, BigInteger.ONE, later))
        val a = loaded()
        assertEquals(2_100, a.size)
        assertEquals(BigInteger.valueOf(2_100), a.getValue(key(2_100)).amountA)
        assertEquals(max64, a.getValue(key(1)).amountB)
        assertEquals(later, a.getValue(key(1)).amountsReadAt)
        assertEquals(true, a.getValue(key(2)).indexed)
        assertEquals(false, a.getValue(key(3)).indexed)
        assertEquals("Raydium CPMM", a.getValue(key(3)).dex)
        store.saveAmounts(listOf(AmountUpdate(key(1), null, null, later)))
        assertNull(loaded().getValue(key(1)).amountA)
    }

    @Test
    fun `Q-064-8 setIndexed sets the flag both ways for the named pools only`() {
        store.savePools((1..2_300).map { pool(it) })
        store.setIndexed((1..2_100).map { key(it) } + key(-5), true)
        assertEquals(2_100, loaded().values.count { it.indexed })
        assertEquals(false, loaded().getValue(key(2_200)).indexed)
        store.setIndexed((1..1_500).map { key(it) }, false)
        assertEquals(600, loaded().values.count { it.indexed })
    }

    @Test
    fun `Q-064-9 saveTokens inserts and updates by mint, also over the batch limit`() {
        val n = IndexStore.MAX_BATCH + 5
        store.saveTokens((1..n).map { token(it) })
        store.saveTokens((1..n).map { token(it, symbol = "NEW$it", decimals = 9) })
        val t = store.loadTokens()
        assertEquals(n, t.size)
        assertTrue(t.all { it.symbol.startsWith("NEW") && it.decimals == 9 })
    }

    @Test
    fun `Q-064-10 state keys read and write, an unknown key is null, a write replaces`() {
        assertNull(store.getState(IndexStateKeys.FIRST_INDEXING_ENDED_AT))
        store.setState(IndexStateKeys.FIRST_INDEXING_ENDED_AT, "2026-11-03T10:00:00Z")
        store.setState(IndexStateKeys.LAST_DISCOVERY_AT, "2026-11-03T11:00:00Z")
        store.setState(IndexStateKeys.LAST_DISCOVERY_AT, "2026-11-03T12:00:00Z")
        val again = restarted()
        assertEquals("2026-11-03T10:00:00Z", again.getState("first_indexing_ended_at"))
        assertEquals("2026-11-03T12:00:00Z", again.getState("last_discovery_at"))
        assertNull(again.getState("other"))
        assertEquals(2L, count("index_state"))
    }

    @Test
    fun `Q-064-11 Flyway made the three tables in schema dexagg with the columns of 7_10`() {
        val cols = jdbc.queryForList(
            "SELECT table_name || '.' || column_name || ':' || data_type || ':' || is_nullable FROM information_schema.columns WHERE table_schema = 'dexagg'",
            String::class.java,
        ).toSet()
        val expected = setOf(
            "pool.address:text:NO", "pool.dex:text", "pool.mint_a:text", "pool.mint_b:text", "pool.vault_a:text", "pool.vault_b:text",
            "pool.amount_a:numeric:YES", "pool.amount_b:numeric:YES", "pool.amounts_read_at:timestamp with time zone:YES", "pool.indexed:boolean",
            "token.mint:text:NO", "token.token_program:text", "token.decimals:smallint", "token.symbol:text", "token.read_at:timestamp with time zone",
            "index_state.key:text:NO", "index_state.value:text",
        )
        expected.forEach { e -> assertTrue(cols.any { it?.startsWith(e) == true }, "missing column $e in $cols") }
        val scale = jdbc.queryForObject("SELECT numeric_precision || ',' || numeric_scale FROM information_schema.columns WHERE table_schema='dexagg' AND table_name='pool' AND column_name='amount_a'", String::class.java)
        assertEquals("20,0", scale)
        val pks = jdbc.queryForList("SELECT table_name FROM information_schema.table_constraints WHERE table_schema='dexagg' AND constraint_type='PRIMARY KEY'", String::class.java).toSet()
        assertTrue(pks.containsAll(setOf("pool", "token", "index_state")), "$pks")
    }

    @Test
    fun `Q-064-12 a database failure is an IndexStoreException with no connection detail`() {
        jdbc.execute("ALTER TABLE dexagg.token RENAME TO token_gone")
        try {
            val e = runCatching { store.loadTokens() }.exceptionOrNull()
            assertTrue(e is dexagg.solana.indexer.store.IndexStoreException, "got $e")
            assertTrue(!(e?.message ?: "").contains("jdbc:"), e?.message)
        } finally {
            jdbc.execute("ALTER TABLE dexagg.token_gone RENAME TO token")
        }
    }
}
