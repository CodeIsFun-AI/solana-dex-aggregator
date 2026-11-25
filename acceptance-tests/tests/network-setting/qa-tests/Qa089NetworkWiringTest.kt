package dexagg.app.qa089

// QA acceptance tests for SOLANADEXA-89 at the running-service level: `app` takes its five adapters from
// `DexAdapters` for the network of `dexagg.network`, and gives that same network to the indexer, so the balance reader
// asks the vault authorities of that network (architecture.md 7.5, 13.2, 13.6; SOLANADEXA-17 AC 1). The spec
// `solanadexa-89-network-setting.spec.ts` copies this file into a clean clone of the commit under test and runs it
// with Gradle. Every test name starts with its scenario ID.

import dexagg.app.DexAggApplication
import dexagg.app.index.AdapterRegistry
import dexagg.solana.dex.keys.Network
import dexagg.solana.dex.keys.NetworkAddresses
import dexagg.solana.indexer.Indexer
import dexagg.solana.rpc.AccountFilter
import dexagg.solana.rpc.DataSlice
import dexagg.solana.rpc.ScanConsumer
import dexagg.solana.rpc.SolanaRpc
import dexagg.testsupport.fakerpc.FakeRpcServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import org.testcontainers.postgresql.PostgreSQLContainer
import java.sql.DriverManager
import java.sql.SQLException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals

class Qa089NetworkWiringTest {
    companion object {
        private val postgres = PostgreSQLContainer("postgres:18")

        @JvmStatic
        @BeforeAll
        fun startDatabase() {
            postgres.start()
        }
    }

    /** A provider pool that records the program of each scan and the owner of each token-account call. */
    class RecordingRpc(
        private val delegate: SolanaRpc,
    ) : SolanaRpc by delegate {
        val programs = CopyOnWriteArrayList<String>()
        val owners = CopyOnWriteArrayList<String>()

        override fun getProgramAccounts(
            programId: String,
            filters: List<AccountFilter>,
            dataSlice: DataSlice?,
            consumer: ScanConsumer,
        ): Long {
            programs += programId
            return delegate.getProgramAccounts(programId, filters, dataSlice, consumer)
        }

        override fun getTokenAccountsByOwner(
            owner: String,
            mint: String,
            dataSlice: DataSlice?,
            consumer: ScanConsumer,
        ): Long {
            owners += owner
            return delegate.getTokenAccountsByOwner(owner, mint, dataSlice, consumer)
        }

        override fun getMultipleAccounts(
            addresses: List<String>,
            dataSlice: DataSlice?,
        ) = delegate.getMultipleAccounts(addresses, dataSlice)
    }

    /** Gives the indexer the recording pool in place of the provider pool. */
    @TestConfiguration(proxyBeanMethods = false)
    class RecordingRpcConfiguration {
        @Bean
        @Primary
        fun recordingRpc(
            @Qualifier("rpcProviderPool") delegate: SolanaRpc,
        ): RecordingRpc = RecordingRpc(delegate)
    }

    private lateinit var server: FakeRpcServer
    private var context: ConfigurableApplicationContext? = null

    @BeforeEach
    fun setUp() {
        server = FakeRpcServer.start()
    }

    @AfterEach
    fun tearDown() {
        context?.close()
        context = null
        server.stop()
    }

    // ---- Q-089-1: SOLANADEXA-17 AC 1, no network setting means mainnet ----

    @Test
    fun `Q-089-1 SOLANADEXA-17 AC 1 with no network setting the service uses the mainnet table`() {
        assertStartUses(Network.MAINNET, networkSetting = null)
    }

    // ---- Q-089-2: SOLANADEXA-17 AC 1, devnet uses the devnet table ----

    @Test
    fun `Q-089-2 SOLANADEXA-17 AC 1 with devnet the service uses the devnet table`() {
        assertStartUses(Network.DEVNET, networkSetting = "devnet")
    }

    // ---- Q-089-4: SOLANADEXA-17 AC 1, the other setting applies after a restart, with no new build ----

    @Test
    fun `Q-089-4 SOLANADEXA-17 AC 1 a restart with the other network uses the other table with no new build`() {
        assertStartUses(Network.DEVNET, networkSetting = "devnet")
        context?.close()
        context = null
        // The same compiled service and the same settings file; only the setting value changed (PD-9).
        assertStartUses(Network.MAINNET, networkSetting = null)
    }

    /**
     * Starts the service for [network] and checks the two rules from outside:
     * * the adapter registry is exactly `DexAdapters.of(network)` (app keeps no list of its own), and
     * * the running indexer scans only that network's five programs, and the balance reader asks only that
     *   network's two vault authorities.
     */
    private fun assertStartUses(
        network: Network,
        networkSetting: String?,
    ) {
        val addresses = NetworkAddresses.of(network)
        val expectedPrograms =
            setOf(
                addresses.raydiumAmmV4.toBase58(),
                addresses.raydiumCpmm.toBase58(),
                addresses.raydiumClmm.toBase58(),
                addresses.orcaWhirlpools.toBase58(),
                addresses.meteoraDlmm.toBase58(),
            )
        val expectedAuthorities =
            setOf(addresses.raydiumAmmVaultAuthority.toBase58(), addresses.raydiumCpmmVaultAuthority.toBase58())

        clearDatabase()
        val app = start(networkSetting)
        context = app
        val recorder = app.getBean(RecordingRpc::class.java)

        // `app` has no adapter list of its own: the registry is the DexAdapters list of the chosen network.
        assertEquals(
            expectedPrograms,
            app.getBean(AdapterRegistry::class.java).adapters.map { it.programId.toBase58() }.toSet(),
            "app must take the five $network adapters from DexAdapters.of($network)",
        )

        app.getBean(Indexer::class.java).start()
        await("the indexer scans the five programs of $network") {
            recorder.programs.toSet().containsAll(expectedPrograms)
        }
        await("the balance reader asks the two vault authorities of $network") {
            recorder.owners.toSet().containsAll(expectedAuthorities)
        }
        // The awaited conditions are reached at the first calls; these strict checks are the rule: a program of the
        // other network on a devnet run (or the other way round) stays in the recorded set and fails here.
        assertEquals(
            expectedPrograms,
            recorder.programs.toSet(),
            "the indexer scanned ${recorder.programs.toSet()}, not only the five programs of $network",
        )
        assertEquals(
            expectedAuthorities,
            recorder.owners.toSet(),
            "the balance reader asked ${recorder.owners.toSet()}, not only the two vault authorities of $network",
        )
    }

    /** Starts the whole service (not the indexer) with a throwaway database and one fake provider. */
    private fun start(networkSetting: String?): ConfigurableApplicationContext {
        val args =
            buildList {
                add("--spring.main.web-application-type=none")
                add("--spring.datasource.url=${postgres.jdbcUrl}")
                add("--spring.datasource.username=${postgres.username}")
                add("--spring.datasource.password=${postgres.password}")
                add("--dexagg.rpc.providers[0].name=free-1")
                add("--dexagg.rpc.providers[0].kind=FREE")
                add("--dexagg.rpc.providers[0].url=${server.url}")
                add("--dexagg.rpc.probe-interval=200ms")
                if (networkSetting != null) add("--dexagg.network=$networkSetting")
            }.toTypedArray()
        return SpringApplicationBuilder(DexAggApplication::class.java)
            .sources(RecordingRpcConfiguration::class.java)
            .run(*args)
    }

    private fun await(
        what: String,
        timeoutSeconds: Long = 90,
        condition: () -> Boolean,
    ) {
        val limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds)
        while (!condition()) {
            check(System.nanoTime() < limit) { "Waited too long for: $what" }
            Thread.sleep(20)
        }
    }

    /** Clears the saved data, so each start runs as a very first start. */
    private fun clearDatabase() {
        try {
            DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { connection ->
                connection.createStatement().use { statement ->
                    statement.execute("DELETE FROM dexagg.pool")
                    statement.execute("DELETE FROM dexagg.token")
                    statement.execute("DELETE FROM dexagg.index_state")
                }
            }
        } catch (_: SQLException) {
            // Before the first Flyway run the schema does not exist yet; there is nothing to clear then.
        }
    }
}
