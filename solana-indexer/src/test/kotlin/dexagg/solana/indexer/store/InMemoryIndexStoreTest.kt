package dexagg.solana.indexer.store

import dexagg.solana.dex.keys.Pubkey
import java.math.BigInteger
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class InMemoryIndexStoreTest {
    private fun key(n: Int) = Pubkey.fromBytes(ByteArray(32) { n.toByte() })

    private fun pool(n: Int) = StoredPool(key(n), "Orca", key(100), key(101), key(102), key(103))

    private val at = Instant.parse("2026-11-03T10:00:00Z")

    private fun loaded(store: IndexStore): List<StoredPool> = mutableListOf<StoredPool>().also { l -> store.loadPools { l += it } }

    @Test
    fun `saved pools are loaded and updated by address`() {
        val store = InMemoryIndexStore()
        store.savePools(listOf(pool(1), pool(2)))
        store.savePools(listOf(pool(1).copy(dex = "Meteora")))
        val all = loaded(store).associateBy { it.address }
        assertEquals(2, all.size)
        assertEquals("Meteora", all.getValue(key(1)).dex)
    }

    @Test
    fun `removePools deletes`() {
        val store = InMemoryIndexStore()
        store.savePools(listOf(pool(1), pool(2)))
        store.removePools(listOf(key(1), key(9)))
        assertEquals(listOf(key(2)), loaded(store).map { it.address })
    }

    @Test
    fun `saveAmounts updates known pools and ignores unknown`() {
        val store = InMemoryIndexStore()
        store.savePools(listOf(pool(1)))
        store.saveAmounts(listOf(AmountUpdate(key(1), BigInteger.TEN, null, at), AmountUpdate(key(5), BigInteger.ONE, BigInteger.ONE, at)))
        val p = loaded(store).single()
        assertEquals(BigInteger.TEN, p.amountA)
        assertNull(p.amountB)
        assertEquals(at, p.amountsReadAt)
    }

    @Test
    fun `setIndexed sets the flag`() {
        val store = InMemoryIndexStore()
        store.savePools(listOf(pool(1), pool(2)))
        store.setIndexed(listOf(key(1)), true)
        assertEquals(listOf(key(1)), loaded(store).filter { it.indexed }.map { it.address })
        store.setIndexed(listOf(key(1)), false)
        assertTrue(loaded(store).none { it.indexed })
    }

    @Test
    fun `tokens and state are kept`() {
        val store = InMemoryIndexStore()
        val t = StoredToken(key(1), key(2), 6, "USDC", at)
        store.saveTokens(listOf(t))
        store.saveTokens(listOf(t.copy(symbol = "USDC2")))
        assertEquals(listOf(t.copy(symbol = "USDC2")), store.loadTokens())
        assertNull(store.getState(IndexStateKeys.LAST_DISCOVERY_AT))
        store.setState(IndexStateKeys.LAST_DISCOVERY_AT, at.toString())
        assertEquals(at.toString(), store.getState(IndexStateKeys.LAST_DISCOVERY_AT))
    }

    @Test
    fun `isEmpty is true only with no pool, no token, and no state key`() {
        val store = InMemoryIndexStore()
        assertTrue(store.isEmpty())

        store.savePools(listOf(pool(1)))
        assertFalse(store.isEmpty(), "a pool is saved data")

        val empty = InMemoryIndexStore()
        empty.saveTokens(listOf(StoredToken(key(1), key(2), 6, "USDC", at)))
        assertFalse(empty.isEmpty(), "only a token row is saved data")

        val stateOnly = InMemoryIndexStore()
        stateOnly.setState(IndexStateKeys.NETWORK, "mainnet")
        assertFalse(stateOnly.isEmpty(), "only a state key is saved data")
    }

    @Test
    fun `failWith makes operations throw`() {
        val store = InMemoryIndexStore()
        store.failWith = IndexStoreException("down")
        assertFailsWith<IndexStoreException> { store.loadTokens() }
        assertFailsWith<IndexStoreException> { store.savePools(listOf(pool(1))) }
        assertFailsWith<IndexStoreException> { store.isEmpty() }
    }
}
