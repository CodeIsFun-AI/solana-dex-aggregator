package dexagg.app.qa089

// QA acceptance tests for SOLANADEXA-89: the network setting `dexagg.network`, its start checks, its INFO log line,
// and the committed devnet settings form (architecture.md 3.1, 3.2, 13.5, 13.6; technical-standards.md 7).
// The settings layer is reached the way the service reaches it at start: a Spring context binds the settings and runs
// the checks. The spec `solanadexa-89-network-setting.spec.ts` copies this file into a clean clone of the commit
// under test and runs it with Gradle. Every test name starts with its scenario ID.

import dexagg.app.DexAggApplication
import dexagg.app.settings.IndexingProperties
import dexagg.app.settings.NetworkProperties
import dexagg.app.settings.RpcProperties
import dexagg.app.settings.SettingsConfiguration
import dexagg.app.settings.SettingsFailureAnalyzer
import dexagg.solana.dex.keys.Network
import dexagg.solana.dex.keys.Pubkey
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.core.io.ClassPathResource
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@ExtendWith(OutputCaptureExtension::class)
class Qa089SettingsTest {
    /** The settings context, with `application.yaml` loaded, as at start; no profile `test` is ever used. */
    private val runner =
        ApplicationContextRunner()
            .withInitializer(ConfigDataApplicationContextInitializer())
            .withUserConfiguration(SettingsConfiguration::class.java)

    /** One valid provider with a stream, for the cases that are not about the missing `ws-url`. */
    private val oneProvider =
        arrayOf(
            "dexagg.rpc.providers[0].name=free-1",
            "dexagg.rpc.providers[0].kind=FREE",
            "dexagg.rpc.providers[0].url=https://free-1.example",
            "dexagg.rpc.providers[0].ws-url=wss://free-1.example",
        )

    /** One valid provider with no stream. */
    private val noStreamProvider =
        arrayOf(
            "dexagg.rpc.providers[0].name=free-1",
            "dexagg.rpc.providers[0].kind=FREE",
            "dexagg.rpc.providers[0].url=https://free-1.example",
        )

    // ---- Q-089-3: SOLANADEXA-17 AC 1, letter case does not count ----

    @Test
    fun `Q-089-3 SOLANADEXA-17 AC 1 the network setting binds in any letter case`() {
        val values =
            listOf(
                "devnet" to Network.DEVNET,
                "DEVNET" to Network.DEVNET,
                "DevNet" to Network.DEVNET,
                "mainnet" to Network.MAINNET,
                "MAINNET" to Network.MAINNET,
                "MainNet" to Network.MAINNET,
            )
        for ((value, expected) in values) {
            runner.withPropertyValues(*oneProvider, "dexagg.network=$value").run { context ->
                assertEquals(null, context.startupFailure, "dexagg.network=$value must start")
                assertEquals(
                    expected,
                    context.getBean(NetworkProperties::class.java).selected,
                    "architecture.md 3.1: letter case does not count, so dexagg.network=$value selects $expected",
                )
            }
        }
    }

    // ---- Q-089-5 and Q-089-6: architecture 3.2, a wrong value stops the start ----

    @Test
    fun `Q-089-5 architecture 3_2 a wrong network value stops the start and names dexagg network`() {
        assertNetworkRefused("solana")
        assertNetworkRefused("moonnet")
    }

    @Test
    fun `Q-089-6 architecture 3_2 an empty network value stops the start and names dexagg network`() {
        assertNetworkRefused("")
    }

    // ---- Q-089-7 and Q-089-8: architecture 3.2 and 13.5, the no-stream WARN ----

    @Test
    fun `Q-089-7 architecture 13_5 the no ws-url WARN is logged when the full read is longer than the freshness limit`(
        output: CapturedOutput,
    ) {
        runner
            .withPropertyValues(
                *noStreamProvider,
                // The mainnet defaults: a 20 minute full read against a 10 second limit.
                "dexagg.indexing.full-read-time=20m",
                "dexagg.indexing.freshness-limit=10s",
            ).run { context ->
                assertEquals(null, context.startupFailure, "no ws-url is allowed (architecture.md 3.2)")
                assertTrue(
                    output.out.lines().any { "WARN" in it && "No provider in dexagg.rpc.providers has a ws-url" in it },
                    "a 20m full read with a 10s limit must log the WARN: ${output.out}",
                )
            }
    }

    @Test
    fun `Q-089-8 architecture 13_5 no WARN when the full read is not longer than the freshness limit`(
        output: CapturedOutput,
    ) {
        // The devnet values of 13.5: a 5 second full read against a 10 second limit.
        runner
            .withPropertyValues(
                *noStreamProvider,
                "dexagg.indexing.full-read-time=5s",
                "dexagg.indexing.freshness-limit=10s",
            ).run { context ->
                assertEquals(null, context.startupFailure)
                assertFalse(
                    "No provider in dexagg.rpc.providers has a ws-url" in output.out,
                    "a 5s full read within the 10s limit must log no WARN: ${output.out}",
                )
            }
        // The edge: equal values are not "longer than", so they log no WARN either.
        runner
            .withPropertyValues(
                *noStreamProvider,
                "dexagg.indexing.full-read-time=10s",
                "dexagg.indexing.freshness-limit=10s",
            ).run { context ->
                assertEquals(null, context.startupFailure)
                assertFalse(
                    "No provider in dexagg.rpc.providers has a ws-url" in output.out,
                    "equal values must log no WARN: ${output.out}",
                )
            }
    }

    // ---- Q-089-13: architecture 3.1, the chosen network is logged at INFO at start ----

    @Test
    fun `Q-089-13 architecture 3_1 the start logs the chosen network at INFO`(output: CapturedOutput) {
        runner.withPropertyValues(*oneProvider).run { context ->
            assertEquals(null, context.startupFailure)
            assertEquals(Network.MAINNET, context.getBean(NetworkProperties::class.java).selected)
        }
        runner.withPropertyValues(*oneProvider, "dexagg.network=devnet").run { context ->
            assertEquals(null, context.startupFailure)
            assertEquals(Network.DEVNET, context.getBean(NetworkProperties::class.java).selected)
        }
        assertTrue(
            output.out.lines().any { "INFO" in it && "Network: mainnet" in it && "dexagg.network" in it },
            "the default start must log the mainnet network at INFO: ${output.out}",
        )
        assertTrue(
            output.out.lines().any { "INFO" in it && "Network: devnet" in it && "dexagg.network" in it },
            "a devnet start must log the devnet network at INFO: ${output.out}",
        )
    }

    // ---- Q-089-9 and Q-089-11: technical-standards.md 7, the committed devnet form ----

    @Test
    fun `Q-089-9 technical-standards 7 the devnet example file holds no secret`() {
        val body = exampleDataLines().joinToString("\n")
        for (key in listOf("api-key", "password", "username", "secret")) {
            assertFalse(
                Regex("(?i)$key\\s*:").containsMatchIn(body),
                "the example must set no $key: $body",
            )
        }
        for (url in exampleUrls()) {
            assertFalse("@" in url, "a url must hold no user or password: $url")
            assertFalse("?" in url, "a url must hold no key in a query: $url")
        }
        assertTrue(
            "https://api.devnet.solana.com" in body,
            "the only provider is the plain public devnet address: $body",
        )
        assertFalse(
            "key=" in body.lowercase(),
            "the example must hold no key value: $body",
        )
    }

    @Test
    fun `Q-089-11 architecture 13_5 and 13_6 the example file holds the devnet values and the anchor mint comment`() {
        val body = exampleDataLines().joinToString("\n")
        assertTrue(Regex("(?m)^\\s*network\\s*:\\s*devnet\\s*$").containsMatchIn(body), "network: devnet\n$body")
        assertTrue(
            Regex("(?m)^\\s*full-read-time\\s*:\\s*5s\\s*$").containsMatchIn(body),
            "full-read-time: 5s (13.5)\n$body",
        )
        assertTrue(
            Regex("(?m)^\\s*discovery-interval\\s*:\\s*10m\\s*$").containsMatchIn(body),
            "discovery-interval: 10m (13.5)\n$body",
        )
        assertTrue(
            "jdbc:postgresql://localhost:5432/dexagg_devnet" in body,
            "the database dexagg_devnet (13.6)\n$body",
        )
        assertTrue(
            "url: https://api.devnet.solana.com" in body,
            "the public devnet provider (13.5)\n$body",
        )

        // The anchor mint line, and the comment that tells the owner to put the setup tool's mint there (13.4).
        val raw = exampleText().lines()
        val at = raw.indexOfFirst { "usd-anchor-mints:" in it }
        assertTrue(at >= 0, "the example must set usd-anchor-mints (13.4):\n${exampleText()}")
        val nearby = raw.subList(at + 1, minOf(raw.size, at + 7)).map { it.trim() }
        val mint =
            assertNotNull(
                nearby.firstOrNull { it.startsWith("- ") },
                "an anchor mint line must follow usd-anchor-mints: $nearby",
            ).removePrefix("- ").trim().trim('"', '\'')
        Pubkey.fromBase58(mint) // throws when the placeholder is not a valid Solana address
        val comments = nearby.filter { it.startsWith("#") }.joinToString(" ").lowercase()
        assertTrue("anchor mint" in comments, "a comment must name the anchor mint: $nearby")
        assertTrue("setup tool" in comments, "a comment must say to use the mint the setup tool printed: $nearby")
    }

    // ---- Q-089-10: technical-standards.md 7, the example loads as the profile devnet ----

    @Test
    fun `Q-089-10 technical-standards 7 a copy of the example loads as the profile devnet and binds its values`() {
        val folder = Files.createTempDirectory("qa089-devnet-profile")
        try {
            Files.write(folder.resolve("application-devnet.yml"), exampleBytes())
            val context =
                SpringApplicationBuilder(DexAggApplication::class.java)
                    .run(
                        "--spring.profiles.active=devnet",
                        "--spring.config.additional-location=file:$folder/",
                        "--spring.main.web-application-type=none",
                        "--spring.flyway.enabled=false",
                        // No provider is probed while the test runs: the public devnet provider is never called.
                        "--dexagg.rpc.probe-interval=1h",
                    )
            try {
                assertEquals(
                    listOf("devnet"),
                    context.environment.activeProfiles.toList(),
                    "the profile devnet must be active",
                )
                assertEquals(
                    Network.DEVNET,
                    context.getBean(NetworkProperties::class.java).selected,
                    "the example's network: devnet must bind",
                )
                assertEquals(
                    java.time.Duration.ofSeconds(5),
                    context.getBean(IndexingProperties::class.java).fullReadTime,
                    "the example's full-read-time: 5s must bind",
                )
                assertEquals(
                    java.time.Duration.ofMinutes(10),
                    context.getBean(IndexingProperties::class.java).discoveryInterval,
                    "the example's discovery-interval: 10m must bind",
                )
                assertEquals(
                    "jdbc:postgresql://localhost:5432/dexagg_devnet",
                    context.environment.getProperty("spring.datasource.url"),
                    "the example's database dexagg_devnet must bind",
                )
                assertEquals(
                    "public-devnet",
                    context.getBean(RpcProperties::class.java).providers.single().name,
                    "the example's provider must replace the empty default list",
                )
            } finally {
                context.close()
            }
        } finally {
            Files.deleteIfExists(folder.resolve("application-devnet.yml"))
            Files.deleteIfExists(folder)
        }
    }

    // ---- Helpers ----

    private fun assertNetworkRefused(value: String) {
        runner.withPropertyValues(*oneProvider, "dexagg.network=$value").run { context ->
            val failure = assertNotNull(context.startupFailure, "dexagg.network='$value' must stop the start")
            val analysis =
                assertNotNull(
                    SettingsFailureAnalyzer().analyze(failure),
                    "dexagg.network='$value' must fail as a SettingsException",
                )
            val action = analysis.action.orEmpty()
            val text = analysis.description + " " + action
            assertTrue(
                "dexagg.network" in analysis.description,
                "the message must name the wrong setting: $text",
            )
            assertTrue(
                "dexagg.network" in action,
                "the action must name the wrong setting: $text",
            )
            assertTrue(
                "mainnet or devnet" in analysis.description,
                "the message must say the allowed values in words: $text",
            )
            for (inner in listOf("Exception", "java.", "\tat ", "Parameter specified as non-null", "NullPointer")) {
                assertFalse(inner in text, "the message must hold no inner detail ('$inner'): $text")
            }
        }
    }

    private fun exampleText(): String =
        ClassPathResource("application-devnet.example.yml").inputStream.bufferedReader().use { it.readText() }

    private fun exampleBytes(): ByteArray =
        ClassPathResource("application-devnet.example.yml").inputStream.use { it.readBytes() }

    /** The example without its comment lines: the values the owner gets. */
    private fun exampleDataLines(): List<String> =
        exampleText().lines().filter { it.isNotBlank() && !it.trimStart().startsWith("#") }

    private fun exampleUrls(): List<String> =
        Regex("(?m)^\\s*url\\s*:\\s*(\\S+)\\s*$")
            .findAll(exampleDataLines().joinToString("\n"))
            .map { it.groupValues[1] }
            .toList()
}
