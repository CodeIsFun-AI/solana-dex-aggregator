package dexagg.app.settings

import dexagg.app.DexAggApplication
import dexagg.solana.dex.keys.Network
import org.junit.jupiter.api.Test
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.core.io.ClassPathResource
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.writeBytes
import kotlin.test.assertEquals

/**
 * SOLANADEXA-89: Spring loads the committed devnet form as the profile `devnet` (technical-standards.md 7,
 * architecture.md 13.6). The test copies the example to `application-devnet.yml` in a temporary folder and starts
 * the application with that folder as an additional config location. No indexer starts, and the provider probe
 * waits an hour, so no test calls a real devnet provider (technical-standards.md 8).
 */
class DevnetProfileIntegrationTest {
    @Test
    fun `the example file loads as the devnet profile and binds the devnet settings`() {
        val folder: Path = Files.createTempDirectory("devnet-profile")
        try {
            folder.resolve("application-devnet.yml").writeBytes(
                ClassPathResource("application-devnet.example.yml").inputStream.readBytes(),
            )
            val context =
                SpringApplicationBuilder(DexAggApplication::class.java)
                    .run(
                        "--spring.profiles.active=devnet",
                        "--spring.config.additional-location=file:$folder/",
                        "--spring.main.web-application-type=none",
                        "--spring.flyway.enabled=false",
                        // No provider probe during the test; the devnet provider is never called.
                        "--dexagg.rpc.probe-interval=1h",
                    )
            try {
                assertEquals(Network.DEVNET, context.getBean(NetworkProperties::class.java).selected)
                val indexing = context.getBean(IndexingProperties::class.java)
                assertEquals(Duration.ofSeconds(5), indexing.fullReadTime)
                assertEquals(Duration.ofMinutes(10), indexing.discoveryInterval)
                assertEquals("devnet", context.environment.getProperty("dexagg.network"))
                assertEquals(
                    "jdbc:postgresql://localhost:5432/dexagg_devnet",
                    context.environment.getProperty("spring.datasource.url"),
                )
                // The provider list also comes from the profile file, not from the defaults.
                assertEquals(
                    "public-devnet",
                    context
                        .getBean(RpcProperties::class.java)
                        .providers
                        .single()
                        .name,
                )
            } finally {
                context.close()
            }
        } finally {
            Files.deleteIfExists(folder.resolve("application-devnet.yml"))
            Files.deleteIfExists(folder)
        }
    }
}
