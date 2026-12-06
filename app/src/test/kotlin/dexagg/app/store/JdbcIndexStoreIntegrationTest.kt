package dexagg.app.store

import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.pool.PriceFraction
import dexagg.solana.indexer.store.AmountUpdate
import dexagg.solana.indexer.store.IndexStateKeys
import dexagg.solana.indexer.store.StoredPool
import dexagg.solana.indexer.store.StoredToken
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.jdbc.core.JdbcTemplate
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import java.math.BigInteger
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The IndexStore on a throwaway PostgreSQL. Covers SOLANADEXA-11 AC 11 and SOLANADEXA-12 AC 8 (saved part). */
@SpringBootTest(
    properties = [
        "dexagg.rpc.providers[0].name=test-provider",
        "dexagg.rpc.providers[0].kind=FREE",
        "dexagg.rpc.providers[0].url=http://localhost:1",
    ],
)
@Testcontainers
class JdbcIndexStoreIntegrationTest {
    companion object {
        @Container
        @ServiceConnection
        @JvmStatic
        val postgres = PostgreSQLContainer("postgres:18")
    }

    @Autowired
    lateinit var store: JdbcIndexStore

    @Autowired
    lateinit var jdbc: JdbcTemplate

    private val at = Instant.parse("2026-11-03T10:00:00Z")

    private fun key(n: Int): Pubkey {
        val b = ByteArray(32)
        b[28] = (n ushr 24).toByte()
        b[29] = (n ushr 16).toByte()
        b[30] = (n ushr 8).toByte()
        b[31] = n.toByte()
        b[0] = 1
        return Pubkey.fromBytes(b)
    }

    private fun pool(n: Int) = StoredPool(key(n), "Orca", key(-1), key(-2), key(-3), key(-4))

    private fun loaded(): List<StoredPool> = mutableListOf<StoredPool>().also { l -> store.loadPools { l += it } }

    @BeforeEach
    fun clean() {
        jdbc.execute("TRUNCATE dexagg.pool, dexagg.token, dexagg.index_state")
    }

    @Test
    fun `F-11 AC 11 saved pools are loaded, with amounts and flag`() {
        val big = BigInteger("18446744073709551615")
        store.savePools(listOf(pool(1).copy(amountA = big, amountB = BigInteger.ZERO, amountsReadAt = at, indexed = true), pool(2)))
        val all = loaded().associateBy { it.address }
        assertEquals(2, all.size)
        assertEquals(pool(1).copy(amountA = big, amountB = BigInteger.ZERO, amountsReadAt = at, indexed = true), all.getValue(key(1)))
        assertEquals(pool(2), all.getValue(key(2)))
        assertNull(all.getValue(key(2)).amountA)
    }

    @Test
    fun `savePools updates a known pool`() {
        store.savePools(listOf(pool(1)))
        store.savePools(listOf(pool(1).copy(dex = "Meteora", indexed = true)))
        val p = loaded().single()
        assertEquals("Meteora", p.dex)
        assertTrue(p.indexed)
    }

    @Test
    fun `removePools deletes`() {
        store.savePools(listOf(pool(1), pool(2), pool(3)))
        store.removePools(listOf(key(1), key(3), key(99)))
        assertEquals(listOf(key(2)), loaded().map { it.address })
    }

    @Test
    fun `saveAmounts updates amounts and read time`() {
        store.savePools(listOf(pool(1)))
        store.saveAmounts(
            listOf(AmountUpdate(key(1), BigInteger.TEN, BigInteger.TWO, at), AmountUpdate(key(9), BigInteger.ONE, BigInteger.ONE, at)),
        )
        val p = loaded().single()
        assertEquals(BigInteger.TEN, p.amountA)
        assertEquals(BigInteger.TWO, p.amountB)
        assertEquals(at, p.amountsReadAt)
    }

    @Test
    fun `ADR-024 a spot price is saved and loaded exactly, also a 78-digit numerator`() {
        val numerator = BigInteger("1" + "0".repeat(77))
        val denominator = BigInteger("3")
        store.savePools(
            listOf(
                pool(1).copy(amountsReadAt = at, spotPrice = PriceFraction(numerator, denominator)),
                pool(2),
            ),
        )
        val all = loaded().associateBy { it.address }
        assertEquals(PriceFraction(numerator, denominator), all.getValue(key(1)).spotPrice)
        assertNull(all.getValue(key(2)).spotPrice, "a pool with no spot price loads with none")
    }

    @Test
    fun `ADR-024 saveAmounts writes a spot price with no amount change`() {
        store.savePools(listOf(pool(1).copy(amountA = BigInteger.TEN, amountB = BigInteger.TWO, amountsReadAt = at)))
        val spot = PriceFraction(BigInteger.TWO, BigInteger.valueOf(3))
        store.saveAmounts(listOf(AmountUpdate(key(1), BigInteger.TEN, BigInteger.TWO, at, spot)))
        val p = loaded().single()
        assertEquals(spot, p.spotPrice)
        assertEquals(BigInteger.TEN, p.amountA)
        assertEquals(BigInteger.TWO, p.amountB)
    }

    @Test
    fun `setIndexed updates the flag`() {
        store.savePools(listOf(pool(1), pool(2)))
        store.setIndexed(listOf(key(1)), true)
        assertEquals(listOf(key(1)), loaded().filter { it.indexed }.map { it.address })
        store.setIndexed(listOf(key(1)), false)
        assertTrue(loaded().none { it.indexed })
    }

    @Test
    fun `F-12 AC 8 saved tokens are loaded with symbol and decimals`() {
        val t = StoredToken(key(1), key(2), 6, "USDC", at)
        store.saveTokens(listOf(t, StoredToken(key(3), key(2), 9, "", at)))
        store.saveTokens(listOf(t.copy(symbol = "USDC2", decimals = 8)))
        val all = store.loadTokens().associateBy { it.mint }
        assertEquals(t.copy(symbol = "USDC2", decimals = 8), all.getValue(key(1)))
        assertEquals("", all.getValue(key(3)).symbol)
    }

    @Test
    fun `state is read and written`() {
        assertNull(store.getState(IndexStateKeys.FIRST_INDEXING_ENDED_AT))
        store.setState(IndexStateKeys.FIRST_INDEXING_ENDED_AT, at.toString())
        store.setState(IndexStateKeys.FIRST_INDEXING_ENDED_AT, "2026-11-04T00:00:00Z")
        assertEquals("2026-11-04T00:00:00Z", store.getState(IndexStateKeys.FIRST_INDEXING_ENDED_AT))
    }

    @Test
    fun `SOLANADEXA-90 isEmpty is true only with no pool, no token, and no state key`() {
        assertTrue(store.isEmpty())

        store.savePools(listOf(pool(1)))
        assertFalse(store.isEmpty(), "a pool is saved data")

        jdbc.execute("TRUNCATE dexagg.pool, dexagg.token, dexagg.index_state")
        store.saveTokens(listOf(StoredToken(key(1), key(2), 6, "USDC", at)))
        assertFalse(store.isEmpty(), "only a token row is saved data")

        jdbc.execute("TRUNCATE dexagg.pool, dexagg.token, dexagg.index_state")
        store.setState(IndexStateKeys.NETWORK, "mainnet")
        assertFalse(store.isEmpty(), "only a state key is saved data")
    }

    @Test
    fun `100000 pools are saved and loaded one by one with no full list`() {
        val total = 100_000
        (0 until total).chunked(5_000).forEach { r -> store.savePools(r.map { pool(it) }) }
        var count = 0
        var seen = 0
        store.loadPools { p ->
            count++
            if (p.address == key(77_777)) seen++
        }
        assertEquals(total, count)
        assertEquals(1, seen)
    }
}
