package dexagg.app.store

import dexagg.solana.dex.keys.Network
import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.indexer.store.InMemoryIndexStore
import dexagg.solana.indexer.store.IndexStateKeys
import dexagg.solana.indexer.store.StoredPool
import dexagg.solana.indexer.store.StoredToken
import org.junit.jupiter.api.Test
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Unit tests of the network guard with the fake [InMemoryIndexStore] (SOLANADEXA-90, architecture.md 13.6,
 * SOLANADEXA-17 AC 2 and AC 4).
 */
class SavedDataNetworkGuardTest {
    private fun key(n: Int): Pubkey {
        val bytes = ByteArray(Pubkey.LENGTH)
        bytes[31] = n.toByte()
        bytes[0] = 1
        return Pubkey.fromBytes(bytes)
    }

    private fun pool(n: Int) = StoredPool(key(n), "Orca", key(100), key(101), key(102), key(103))

    private fun token(n: Int) = StoredToken(key(n), key(200), 6, "USDC", Instant.parse("2026-11-03T10:00:00Z"))

    private fun guard(store: InMemoryIndexStore) = SavedDataNetworkGuard(store)

    private fun assertPlain(message: String) {
        assertFalse("Exception" in message, message)
        assertFalse("jdbc:" in message, message)
        assertFalse("password" in message, message)
        assertFalse("null" in message, message)
    }

    @Test
    fun `13_6 no key and no saved data writes the chosen network in lower case`() {
        for (network in listOf(Network.MAINNET, Network.DEVNET)) {
            val store = InMemoryIndexStore()
            guard(store).check(network)
            assertEquals(network.name.lowercase(), store.getState(IndexStateKeys.NETWORK))
        }
    }

    @Test
    fun `13_6 the same value lets the start go on and writes nothing`() {
        val store = InMemoryIndexStore()
        store.savePools(listOf(pool(1)))
        store.setState(IndexStateKeys.NETWORK, "mainnet")
        guard(store).check(Network.MAINNET)
        assertEquals("mainnet", store.getState(IndexStateKeys.NETWORK))
        assertEquals(1, loaded(store).size)
    }

    @Test
    fun `13_6 the same value in another letter case lets the start go on`() {
        val store = InMemoryIndexStore()
        store.setState(IndexStateKeys.NETWORK, "DEVNET")
        guard(store).check(Network.DEVNET)
        assertTrue(loaded(store).isEmpty())
    }

    @Test
    fun `13_6 another value stops with a plain message and changes nothing`() {
        val store = InMemoryIndexStore()
        store.savePools(listOf(pool(1)))
        store.setState(IndexStateKeys.NETWORK, "devnet")
        val before = loaded(store)

        val failure = assertFailsWith<SavedDataNetworkException> { guard(store).check(Network.MAINNET) }

        val text = failure.description + " " + failure.action
        assertTrue("mainnet" in failure.description, text)
        assertTrue("devnet" in failure.description, text)
        assertTrue("Each network needs its own database" in failure.description, text)
        assertTrue("dexagg.network" in text, text)
        assertTrue("spring.datasource.url" in text, text)
        assertPlain(text)
        assertEquals("devnet", store.getState(IndexStateKeys.NETWORK), "the saved key does not change")
        assertEquals(before, loaded(store), "the saved pools do not change")
    }

    @Test
    fun `SOLANADEXA-17 AC 4 another value stops in both directions`() {
        val savedMainnet = InMemoryIndexStore().apply { setState(IndexStateKeys.NETWORK, "mainnet") }
        val failure = assertFailsWith<SavedDataNetworkException> { guard(savedMainnet).check(Network.DEVNET) }
        assertTrue("mainnet" in failure.description, failure.description)
        assertTrue("devnet" in failure.description, failure.description)

        val savedDevnet = InMemoryIndexStore().apply { setState(IndexStateKeys.NETWORK, "devnet") }
        assertFailsWith<SavedDataNetworkException> { guard(savedDevnet).check(Network.MAINNET) }
    }

    @Test
    fun `SOLANADEXA-17 AC 2 no key with saved data counts as mainnet, and a mainnet start writes mainnet`() {
        val store = InMemoryIndexStore()
        store.savePools(listOf(pool(1)))
        store.setState(IndexStateKeys.FIRST_INDEXING_ENDED_AT, "2026-11-01T00:00:00Z")

        guard(store).check(Network.MAINNET)

        assertEquals("mainnet", store.getState(IndexStateKeys.NETWORK))
        assertEquals("2026-11-01T00:00:00Z", store.getState(IndexStateKeys.FIRST_INDEXING_ENDED_AT), "no first indexing runs")
        assertEquals(1, loaded(store).size, "the saved pools stay")
    }

    @Test
    fun `SOLANADEXA-17 AC 4 no key with saved data and a devnet start stops and changes nothing`() {
        val store = InMemoryIndexStore()
        store.savePools(listOf(pool(1)))

        val failure = assertFailsWith<SavedDataNetworkException> { guard(store).check(Network.DEVNET) }

        assertTrue("mainnet" in failure.description, failure.description)
        assertTrue("devnet" in failure.description, failure.description)
        assertNull(store.getState(IndexStateKeys.NETWORK), "the missing key is not written when the start stops")
        assertEquals(1, loaded(store).size, "the saved pools stay")
    }

    @Test
    fun `13_6 only a token row is saved data, so no key means mainnet`() {
        val store = InMemoryIndexStore()
        store.saveTokens(listOf(token(1)))

        guard(store).check(Network.MAINNET)

        assertEquals("mainnet", store.getState(IndexStateKeys.NETWORK))
        assertEquals(1, store.loadTokens().size)
    }

    @Test
    fun `13_6 only a state key is saved data, so no key means mainnet and a devnet start stops`() {
        val store = InMemoryIndexStore()
        store.setState(IndexStateKeys.LAST_DISCOVERY_AT, "2026-11-01T00:00:00Z")

        assertFailsWith<SavedDataNetworkException> { guard(store).check(Network.DEVNET) }

        assertNull(store.getState(IndexStateKeys.NETWORK))
    }

    private fun loaded(store: InMemoryIndexStore): List<StoredPool> =
        mutableListOf<StoredPool>().also { list -> store.loadPools { list += it } }
}
