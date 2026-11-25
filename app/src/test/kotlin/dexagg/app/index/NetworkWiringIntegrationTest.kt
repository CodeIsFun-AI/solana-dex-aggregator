package dexagg.app.index

import dexagg.app.DexAggApplication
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
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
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

/**
 * SOLANADEXA-89: `app` takes the adapters from `DexAdapters` for the network of `dexagg.network`, and gives that
 * same network to the indexer, so the balance reader uses its vault authorities (architecture.md 13.2, 13.6). One
 * start for each network watches the RPC calls the running service sends to the fake server.
 */
class NetworkWiringIntegrationTest {
    companion object {
        private val postgres = PostgreSQLContainer("postgres:18")

        @JvmStatic
        @BeforeAll
        fun startDatabase() {
            postgres.start()
        }
    }

    /** A pool that records the program of each scan and the owner of each token-account call. */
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

    @ParameterizedTest(name = "the {0} service uses the {0} adapters and vault authorities")
    @EnumSource(Network::class)
    fun `SOLANADEXA-17 AC 1 the service of each network uses that network's adapters and vault authorities`(network: Network) {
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

        // Each case is a very first start, so the indexer scans at once (architecture.md 7.8).
        clearDatabase()
        context =
            SpringApplicationBuilder(DexAggApplication::class.java)
                .sources(RecordingRpcConfiguration::class.java)
                .run(
                    "--spring.main.web-application-type=none",
                    "--spring.datasource.url=${postgres.jdbcUrl}",
                    "--spring.datasource.username=${postgres.username}",
                    "--spring.datasource.password=${postgres.password}",
                    "--dexagg.network=${network.name.lowercase()}",
                    "--dexagg.rpc.providers[0].name=free-1",
                    "--dexagg.rpc.providers[0].kind=FREE",
                    "--dexagg.rpc.providers[0].url=${server.url}",
                    "--dexagg.rpc.probe-interval=200ms",
                )
        val app = context!!
        val recorder = app.getBean(RecordingRpc::class.java)
        // `app` gives the indexer no adapter list of its own: the registry is the DexAdapters list of the network.
        val registry = app.getBean(AdapterRegistry::class.java)
        assertEquals(expectedPrograms, registry.adapters.map { it.programId.toBase58() }.toSet())

        app.getBean(Indexer::class.java).start()
        await("the indexer scans the five programs of $network") {
            recorder.programs.toSet().containsAll(expectedPrograms)
        }
        await("the balance reader asks the two vault authorities of $network") {
            recorder.owners.toSet().containsAll(expectedAuthorities)
        }
        // Only the program addresses of the chosen network are scanned: no mainnet address on a devnet run. This
        // equality is the strict check the awaits above do not make; sets never shrink, so any program or owner
        // outside the chosen network stays in the recorded set and fails here.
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

    private fun await(
        what: String,
        timeoutSeconds: Long = 60,
        condition: () -> Boolean,
    ) {
        val limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds)
        while (!condition()) {
            check(System.nanoTime() < limit) { "Waited too long for: $what" }
            Thread.sleep(20)
        }
    }

    /** Clears the saved data, so each case runs as a very first start. */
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
