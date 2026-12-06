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

    @Test
    fun `SOLANADEXA-17 AC 4 an empty saved value stops on both networks with the unknown message and changes nothing`() {
        for (network in listOf(Network.MAINNET, Network.DEVNET)) {
            val store = InMemoryIndexStore()
            store.savePools(listOf(pool(1)))
            store.setState(IndexStateKeys.NETWORK, "")
            val before = loaded(store)

            val failure = assertFailsWith<SavedDataNetworkException> { guard(store).check(network) }

            assertUnknownMessage(failure, network.name.lowercase(), savedText = "")
            assertEquals("", store.getState(IndexStateKeys.NETWORK), "the saved key keeps its value")
            assertEquals(before, loaded(store), "the saved pools do not change")
        }
    }

    @Test
    fun `SOLANADEXA-17 AC 4 an unknown saved text stops on both networks and the message never shows it`() {
        for (network in listOf(Network.MAINNET, Network.DEVNET)) {
            val store = InMemoryIndexStore()
            store.savePools(listOf(pool(1)))
            store.setState(IndexStateKeys.NETWORK, "hand-edit-7f3c")
            val before = loaded(store)

            val failure = assertFailsWith<SavedDataNetworkException> { guard(store).check(network) }

            assertUnknownMessage(failure, network.name.lowercase(), savedText = "hand-edit-7f3c")
            assertEquals("hand-edit-7f3c", store.getState(IndexStateKeys.NETWORK), "the saved key keeps its value")
            assertEquals(before, loaded(store), "the saved pools do not change")
        }
    }

    @Test
    fun `13_6 a value of only spaces, or a network with a space around it, is unknown`() {
        for (savedValue in listOf(" ", "   ", " devnet", "devnet ", " mainnet ")) {
            for (network in listOf(Network.MAINNET, Network.DEVNET)) {
                val store = InMemoryIndexStore()
                store.setState(IndexStateKeys.NETWORK, savedValue)

                val failure = assertFailsWith<SavedDataNetworkException> { guard(store).check(network) }

                // A value of only spaces cannot be searched for in a message that holds spaces, so no text check.
                assertUnknownMessage(failure, network.name.lowercase(), savedText = null)
                assertEquals(savedValue, store.getState(IndexStateKeys.NETWORK), "the saved key keeps its value")
            }
        }
    }

    @Test
    fun `13_6 letter case does not count, and the other-value message names the network in lower case`() {
        val sameValue = InMemoryIndexStore().apply { setState(IndexStateKeys.NETWORK, "DEVNET") }
        guard(sameValue).check(Network.DEVNET)
        assertEquals("DEVNET", sameValue.getState(IndexStateKeys.NETWORK), "a start that goes on writes nothing")

        val otherValue = InMemoryIndexStore().apply { setState(IndexStateKeys.NETWORK, "DEVNET") }
        val failure = assertFailsWith<SavedDataNetworkException> { guard(otherValue).check(Network.MAINNET) }

        val text = failure.description + " " + failure.action
        assertTrue("The saved data belongs to devnet, but dexagg.network is mainnet." in text, text)
        assertFalse("DEVNET" in text, "the message names the saved network in lower case")
        assertEquals("DEVNET", otherValue.getState(IndexStateKeys.NETWORK), "the saved key keeps its value")
    }

    @Test
    fun `SOLANADEXA-17 AC 4 the unknown message follows 3_2 and does not change a state key saved data`() {
        val store = InMemoryIndexStore()
        store.setState(IndexStateKeys.LAST_DISCOVERY_AT, "2026-11-01T00:00:00Z")
        store.setState(IndexStateKeys.NETWORK, "line one\nline two")

        val failure = assertFailsWith<SavedDataNetworkException> { guard(store).check(Network.MAINNET) }

        assertUnknownMessage(failure, "mainnet", savedText = "line one\nline two")
        assertEquals("2026-11-01T00:00:00Z", store.getState(IndexStateKeys.LAST_DISCOVERY_AT))
        assertEquals("line one\nline two", store.getState(IndexStateKeys.NETWORK))
    }

    /** Every part of the 13.6 content list for an unknown value, and a plain message (3.2). */
    private fun assertUnknownMessage(
        failure: SavedDataNetworkException,
        chosenNetwork: String,
        savedText: String?,
    ) {
        val text = failure.description + " " + failure.action
        assertTrue("The saved network value is not mainnet or devnet" in failure.description, text)
        assertTrue("cannot tell which network the saved data belongs to" in failure.description, text)
        assertTrue("dexagg.network is $chosenNetwork" in failure.description, text)
        assertTrue("Each network needs its own database" in failure.description, text)
        assertTrue("dexagg.network" in text, text)
        assertTrue("spring.datasource.url" in text, text)
        assertTrue("the key network of the table dexagg.index_state" in text, text)
        assertTrue("must hold mainnet or devnet" in text, text)
        assertPlain(text)
        if (!savedText.isNullOrBlank()) {
            assertFalse(savedText in text, "the message never shows the saved text")
        }
    }

    private fun loaded(store: InMemoryIndexStore): List<StoredPool> =
        mutableListOf<StoredPool>().also { list -> store.loadPools { list += it } }
}
