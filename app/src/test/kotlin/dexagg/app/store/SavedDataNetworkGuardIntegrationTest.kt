package dexagg.app.store

import dexagg.app.startService
import dexagg.solana.dex.keys.Network
import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.indexer.store.IndexStateKeys
import dexagg.solana.indexer.store.StoredPool
import dexagg.solana.indexer.store.StoredToken
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.jdbc.core.JdbcTemplate
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The network guard with the real [JdbcIndexStore] on a throwaway PostgreSQL, one case for each row of the table in
 * architecture.md 13.6, and one whole start that stops (SOLANADEXA-90, SOLANADEXA-17 AC 2 and AC 4).
 */
@SpringBootTest(
    properties = [
        "dexagg.rpc.providers[0].name=test-provider",
        "dexagg.rpc.providers[0].kind=FREE",
        "dexagg.rpc.providers[0].url=http://localhost:1",
    ],
)
@Testcontainers
@ExtendWith(OutputCaptureExtension::class)
class SavedDataNetworkGuardIntegrationTest {
    companion object {
        @Container
        @ServiceConnection
        @JvmStatic
        val postgres = PostgreSQLContainer("postgres:18")
    }

    @Autowired
    lateinit var store: JdbcIndexStore

    @Autowired
    lateinit var guard: SavedDataNetworkGuard

    @Autowired
    lateinit var jdbc: JdbcTemplate

    private val at = Instant.parse("2026-11-03T10:00:00Z")

    private fun key(n: Int): Pubkey {
        val bytes = ByteArray(Pubkey.LENGTH)
        bytes[0] = 1
        bytes[31] = n.toByte()
        return Pubkey.fromBytes(bytes)
    }

    private fun pool(n: Int) = StoredPool(key(n), "Orca", key(100), key(101), key(102), key(103))

    private fun token(n: Int) = StoredToken(key(n), key(200), 6, "USDC", at)

    @BeforeEach
    fun clean() {
        jdbc.execute("TRUNCATE dexagg.pool, dexagg.token, dexagg.index_state")
    }

    @Test
    fun `13_6 no key and no saved data writes the chosen network`() {
        guard.check(Network.MAINNET)
        assertEquals("mainnet", store.getState(IndexStateKeys.NETWORK))

        clean()
        guard.check(Network.DEVNET)
        assertEquals("devnet", store.getState(IndexStateKeys.NETWORK))
    }

    @Test
    fun `13_6 the same value lets the start go on`() {
        store.setState(IndexStateKeys.NETWORK, "mainnet")
        guard.check(Network.MAINNET)
        assertEquals("mainnet", store.getState(IndexStateKeys.NETWORK))
    }

    @Test
    fun `13_6 another value stops with a plain message and changes no table`() {
        store.savePools(listOf(pool(1)))
        store.saveTokens(listOf(token(2)))
        store.setState(IndexStateKeys.NETWORK, "devnet")
        store.setState(IndexStateKeys.FIRST_INDEXING_ENDED_AT, at.toString())
        val before = snapshot()

        val failure = assertThrows<SavedDataNetworkException> { guard.check(Network.MAINNET) }

        val text = failure.description + " " + failure.action
        assertTrue("mainnet" in failure.description, text)
        assertTrue("devnet" in failure.description, text)
        assertTrue("Each network needs its own database" in failure.description, text)
        assertTrue("dexagg.network" in text, text)
        assertTrue("spring.datasource.url" in text, text)
        assertFalse(postgres.jdbcUrl in text, text)
        assertFalse(postgres.password in text, text)
        assertEquals(before, snapshot(), "every table is unchanged")
    }

    @Test
    fun `SOLANADEXA-17 AC 2 no key with saved data counts as mainnet and a mainnet start goes on`() {
        store.savePools(listOf(pool(1)))
        store.saveTokens(listOf(token(2)))
        store.setState(IndexStateKeys.FIRST_INDEXING_ENDED_AT, at.toString())
        val poolsBefore = rows("pool")
        val tokensBefore = rows("token")
        val statesBefore = rows("index_state")

        guard.check(Network.MAINNET)

        assertEquals("mainnet", store.getState(IndexStateKeys.NETWORK))
        assertEquals(poolsBefore, rows("pool"), "the saved pools stay")
        assertEquals(tokensBefore, rows("token"), "the saved tokens stay")
        assertEquals(
            (statesBefore + listOf(listOf("network", "mainnet"))).sortedBy { it.joinToString("|") },
            rows("index_state"),
            "only the network key is written; no first indexing runs",
        )
    }

    @Test
    fun `SOLANADEXA-17 AC 4 no key with saved data and a devnet start stops and changes no table`() {
        store.savePools(listOf(pool(1)))
        val before = snapshot()

        assertThrows<SavedDataNetworkException> { guard.check(Network.DEVNET) }

        assertNull(store.getState(IndexStateKeys.NETWORK), "the missing key is not written when the start stops")
        assertEquals(before, snapshot(), "every table is unchanged")
    }

    @Test
    fun `13_6 only a token row or only a state key is saved data`() {
        store.saveTokens(listOf(token(1)))
        assertFalse(store.isEmpty())

        clean()
        store.setState(IndexStateKeys.LAST_DISCOVERY_AT, at.toString())
        assertFalse(store.isEmpty())

        clean()
        assertTrue(store.isEmpty())
    }

    @Test
    fun `SOLANADEXA-17 AC 4 a whole start on the other network stops with the plain message and changes no table`(output: CapturedOutput) {
        store.savePools(listOf(pool(1)))
        store.setState(IndexStateKeys.NETWORK, "devnet")
        val before = snapshot()

        val failure =
            assertThrows<SavedDataNetworkException> {
                startService(
                    arrayOf(
                        "--spring.main.web-application-type=none",
                        "--spring.datasource.url=${postgres.jdbcUrl}",
                        "--spring.datasource.username=${postgres.username}",
                        "--spring.datasource.password=${postgres.password}",
                        "--dexagg.network=mainnet",
                        "--dexagg.rpc.providers[0].name=free-1",
                        "--dexagg.rpc.providers[0].kind=FREE",
                        "--dexagg.rpc.providers[0].url=http://localhost:1",
                        "--dexagg.rpc.probe-interval=1h",
                    ),
                )
            }

        assertTrue("APPLICATION FAILED TO START" in output.out, output.out)
        assertTrue("The saved data belongs to devnet, but dexagg.network is mainnet." in output.out, output.out)
        assertFalse("SavedDataNetworkException" in output.out, output.out)
        assertEquals(before, snapshot(), "every table is unchanged")

        val text = failure.description + " " + failure.action
        assertFalse(postgres.jdbcUrl in text, text)
        assertFalse(postgres.password in text, text)
    }

    @Test
    fun `SOLANADEXA-17 AC 4 a whole start stops on an empty saved value on both networks and changes no table`(output: CapturedOutput) {
        store.savePools(listOf(pool(1)))
        store.saveTokens(listOf(token(2)))
        store.setState(IndexStateKeys.NETWORK, "")
        store.setState(IndexStateKeys.FIRST_INDEXING_ENDED_AT, at.toString())
        val before = snapshot()

        for (network in listOf("mainnet", "devnet")) {
            val failure = assertThrows<SavedDataNetworkException> { startService(startArgs(network)) }

            assertUnknownStartMessage(failure, network, output.out)
            assertEquals(before, snapshot(), "every table is unchanged after a $network start")
        }
    }

    @Test
    fun `SOLANADEXA-17 AC 4 a whole start stops on an unknown saved text on both networks and changes no table`(output: CapturedOutput) {
        store.savePools(listOf(pool(1)))
        store.setState(IndexStateKeys.NETWORK, "hand-edit-7f3c")
        val before = snapshot()

        for (network in listOf("mainnet", "devnet")) {
            val failure = assertThrows<SavedDataNetworkException> { startService(startArgs(network)) }

            assertUnknownStartMessage(failure, network, output.out)
            assertEquals(before, snapshot(), "every table is unchanged after a $network start")
        }
    }

    @Test
    fun `13_6 the other-value message names a saved DEVNET in lower case`() {
        store.setState(IndexStateKeys.NETWORK, "DEVNET")

        val failure = assertThrows<SavedDataNetworkException> { guard.check(Network.MAINNET) }

        val text = failure.description + " " + failure.action
        assertTrue("The saved data belongs to devnet, but dexagg.network is mainnet." in text, text)
        assertFalse("DEVNET" in text, "the message names the saved network in lower case")
        assertEquals("DEVNET", store.getState(IndexStateKeys.NETWORK), "the saved key keeps its value")
    }

    private fun startArgs(network: String): Array<String> =
        arrayOf(
            "--spring.main.web-application-type=none",
            "--spring.datasource.url=${postgres.jdbcUrl}",
            "--spring.datasource.username=${postgres.username}",
            "--spring.datasource.password=${postgres.password}",
            "--dexagg.network=$network",
            "--dexagg.rpc.providers[0].name=free-1",
            "--dexagg.rpc.providers[0].kind=FREE",
            "--dexagg.rpc.providers[0].url=http://localhost:1",
            "--dexagg.rpc.probe-interval=1h",
        )

    /** The unknown-value stop: the whole content list of 13.6, plain (3.2), and the saved text is not shown. */
    private fun assertUnknownStartMessage(
        failure: SavedDataNetworkException,
        chosenNetwork: String,
        output: String,
    ) {
        val text = failure.description + " " + failure.action
        assertTrue("APPLICATION FAILED TO START" in output, output)
        assertTrue("The saved network value is not mainnet or devnet" in output, output)
        assertTrue("cannot tell which network the saved data belongs to" in output, output)
        assertTrue("Each network needs its own database" in output, output)
        assertTrue("dexagg.network is $chosenNetwork" in failure.description, text)
        assertTrue("dexagg.network" in text, text)
        assertTrue("spring.datasource.url" in text, text)
        assertTrue("the key network of the table dexagg.index_state" in text, text)
        assertTrue("must hold mainnet or devnet" in text, text)
        assertFalse("SavedDataNetworkException" in output, output)
        assertFalse("hand-edit-7f3c" in output, output)
        assertFalse(postgres.jdbcUrl in text, text)
        assertFalse(postgres.password in text, text)
    }

    /** Every row of the saved-data tables, as sorted text, to check that a start changed nothing. */
    private fun snapshot(): Map<String, List<List<String>>> = listOf("pool", "token", "index_state").associateWith { rows(it) }

    private fun rows(table: String): List<List<String>> =
        jdbc
            .queryForList("SELECT * FROM dexagg.$table")
            .map { row -> row.entries.sortedBy { it.key }.map { it.value?.toString().orEmpty() } }
            .sortedBy { it.joinToString("|") }
}
