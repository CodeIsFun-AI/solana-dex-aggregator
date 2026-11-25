package dexagg.app.settings

import dexagg.solana.dex.keys.Network
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.core.env.StandardEnvironment
import org.springframework.core.env.SystemEnvironmentPropertySource
import java.math.BigDecimal
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Binds the settings in a Spring context with `application.yaml` loaded, as at start.
 * Each test sets its own properties; none uses the profile `test`.
 */
@ExtendWith(OutputCaptureExtension::class)
class SettingsBindingIntegrationTest {
    private val runner =
        ApplicationContextRunner()
            .withInitializer(ConfigDataApplicationContextInitializer())
            .withUserConfiguration(SettingsConfiguration::class.java)

    private val oneProvider =
        arrayOf(
            "dexagg.rpc.providers[0].name=free-1",
            "dexagg.rpc.providers[0].kind=FREE",
            "dexagg.rpc.providers[0].url=https://free-1.example/key-1",
            "dexagg.rpc.providers[0].ws-url=wss://free-1.example/key-1",
        )

    @Test
    fun `application yaml gives the defaults of architecture 3_1`() {
        runner.withPropertyValues(*oneProvider).run { context ->
            assertNull(context.startupFailure)
            assertFalse("test" in context.environment.activeProfiles)
            val rpc = context.getBean(RpcProperties::class.java)
            assertEquals(Duration.ofSeconds(3), rpc.requestTimeout)
            assertEquals(Duration.ofMinutes(5), rpc.scanTimeout)
            assertEquals(Duration.ofSeconds(5), rpc.probeInterval)
            assertEquals(Duration.ofSeconds(2), rpc.streamSilenceLimit)
            assertEquals(100, rpc.providers.single().maxAccounts)
            val indexing = context.getBean(IndexingProperties::class.java)
            assertEquals(IndexingProperties().copy(liquidityLimitUsd = indexing.liquidityLimitUsd), indexing)
            assertEquals(0, BigDecimal("10000").compareTo(indexing.liquidityLimitUsd))
            assertEquals(RoutingProperties(), context.getBean(RoutingProperties::class.java))
            assertEquals(PricingProperties(), context.getBean(PricingProperties::class.java))
            // The default network is mainnet (architecture.md 3.1, 13.6).
            assertEquals(Network.MAINNET, context.getBean(NetworkProperties::class.java).selected)
            // The values come from application.yaml, not only from the class defaults.
            assertEquals("3", context.environment.getProperty("dexagg.routing.hop-limit"))
            assertEquals("24h", context.environment.getProperty("dexagg.indexing.registry-sweep-time"))
            assertEquals("mainnet", context.environment.getProperty("dexagg.network"))
        }
    }

    // SOLANADEXA-10 AC 1: providers are added, removed, or changed in settings only.
    @Test
    fun `SOLANADEXA-10 AC 1 - the provider list comes from settings`() {
        runner
            .withPropertyValues(
                "dexagg.rpc.providers[0].name=free-a",
                "dexagg.rpc.providers[0].kind=FREE",
                "dexagg.rpc.providers[0].url=https://a.example",
                "dexagg.rpc.providers[1].name=free-b",
                "dexagg.rpc.providers[1].kind=FREE",
                "dexagg.rpc.providers[1].url=http://b.example:8899",
                "dexagg.rpc.providers[1].max-accounts=50",
                "dexagg.rpc.providers[2].name=paid",
                "dexagg.rpc.providers[2].kind=PAID",
                "dexagg.rpc.providers[2].url=https://paid.example/key",
                "dexagg.rpc.providers[2].ws-url=wss://paid.example/key",
            ).run { context ->
                assertNull(context.startupFailure)
                val providers = context.getBean(RpcProperties::class.java).providers
                assertEquals(
                    listOf(
                        ProviderProperties("free-a", ProviderKind.FREE, "https://a.example"),
                        ProviderProperties("free-b", ProviderKind.FREE, "http://b.example:8899", maxAccounts = 50),
                        ProviderProperties("paid", ProviderKind.PAID, "https://paid.example/key", "wss://paid.example/key"),
                    ),
                    providers,
                )
            }
    }

    // SOLANADEXA-11 AC 3 and SOLANADEXA-13 AC 3 (settings part): the limits come from settings.
    @Test
    fun `SOLANADEXA-11 AC 3 and SOLANADEXA-13 AC 3 - liquidity, freshness, full read and hop limits come from settings`() {
        runner
            .withPropertyValues(
                *oneProvider,
                "dexagg.indexing.liquidity-limit-usd=2500.50",
                "dexagg.indexing.freshness-limit=4s",
                "dexagg.indexing.full-read-time=45m",
                "dexagg.routing.hop-limit=1",
            ).run { context ->
                assertNull(context.startupFailure)
                val indexing = context.getBean(IndexingProperties::class.java)
                assertEquals(BigDecimal("2500.50"), indexing.liquidityLimitUsd)
                assertEquals(Duration.ofSeconds(4), indexing.freshnessLimit)
                assertEquals(Duration.ofMinutes(45), indexing.fullReadTime)
                assertEquals(1, context.getBean(RoutingProperties::class.java).hopLimit)
            }
    }

    @Test
    fun `an environment variable overrides application yaml`() {
        runner
            .withInitializer { context ->
                context.environment.propertySources.replace(
                    StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                    SystemEnvironmentPropertySource(
                        StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                        mapOf<String, Any>(
                            "DEXAGG_ROUTING_HOP_LIMIT" to "2",
                            "DEXAGG_INDEXING_FRESHNESS_LIMIT" to "7s",
                        ),
                    ),
                )
            }.withPropertyValues(*oneProvider)
            .run { context ->
                assertNull(context.startupFailure)
                assertEquals(2, context.getBean(RoutingProperties::class.java).hopLimit)
                assertEquals(Duration.ofSeconds(7), context.getBean(IndexingProperties::class.java).freshnessLimit)
            }
    }

    @Test
    fun `the Jupiter settings bind from application yaml and from a property`() {
        runner.withPropertyValues(*oneProvider).run { context ->
            assertNull(context.startupFailure)
            assertEquals("https://api.jup.ag", context.getBean(JupiterProperties::class.java).baseUrl)
            assertEquals(JupiterProperties(), context.getBean(JupiterProperties::class.java))
        }
        runner
            .withPropertyValues(
                *oneProvider,
                "dexagg.jupiter.base-url=http://localhost:8091",
                "dexagg.jupiter.api-key=local-key",
                "dexagg.jupiter.taker=So11111111111111111111111111111111111111112",
            ).run { context ->
                assertNull(context.startupFailure)
                val jupiter = context.getBean(JupiterProperties::class.java)
                assertEquals("http://localhost:8091", jupiter.baseUrl)
                assertEquals("local-key", jupiter.apiKey)
                assertEquals("So11111111111111111111111111111111111111112", jupiter.taker)
            }
    }

    @Test
    fun `the start fails when no provider is set`() {
        runner.run { context ->
            assertSettingsFailure(context.startupFailure, "dexagg.rpc.providers", "provider list is empty")
        }
    }

    @ParameterizedTest(name = "{0}={1} fails with key {2}")
    @CsvSource(
        delimiter = '|',
        value = [
            "dexagg.rpc.providers[1].name        | free-1               | dexagg.rpc.providers[1].name",
            "dexagg.rpc.providers[1].url         | ftp://free-2.example | dexagg.rpc.providers[1].url",
            "dexagg.rpc.providers[1].url         | not an address       | dexagg.rpc.providers[1].url",
            "dexagg.rpc.providers[1].url         | https:///no-host     | dexagg.rpc.providers[1].url",
            "dexagg.rpc.providers[1].ws-url      | https://free-2.example | dexagg.rpc.providers[1].ws-url",
            "dexagg.rpc.providers[1].max-accounts | 0                   | dexagg.rpc.providers[1].max-accounts",
            "dexagg.rpc.providers[1].max-accounts | 101                 | dexagg.rpc.providers[1].max-accounts",
            "dexagg.indexing.liquidity-limit-usd | -0.01                | dexagg.indexing.liquidity-limit-usd",
            "dexagg.indexing.freshness-limit     | 0s                   | dexagg.indexing.freshness-limit",
            "dexagg.rpc.request-timeout          | -1s                  | dexagg.rpc.request-timeout",
            "dexagg.rpc.scan-timeout             | 0s                   | dexagg.rpc.scan-timeout",
            "dexagg.rpc.probe-interval           | 0s                   | dexagg.rpc.probe-interval",
            "dexagg.rpc.stream-silence-limit     | 0s                   | dexagg.rpc.stream-silence-limit",
            "dexagg.indexing.full-read-time      | 0s                   | dexagg.indexing.full-read-time",
            "dexagg.indexing.discovery-interval  | 0s                   | dexagg.indexing.discovery-interval",
            "dexagg.indexing.registry-sweep-time | -5m                  | dexagg.indexing.registry-sweep-time",
            "dexagg.indexing.price-interval      | 0s                   | dexagg.indexing.price-interval",
            "dexagg.indexing.publish-interval    | 0ms                  | dexagg.indexing.publish-interval",
            "dexagg.indexing.read-concurrency    | 0                    | dexagg.indexing.read-concurrency",
            "dexagg.routing.hop-limit            | 0                    | dexagg.routing.hop-limit",
            "dexagg.pricing.usd-anchor-mints[1]  | not-a-mint           | dexagg.pricing.usd-anchor-mints[1]",
            "dexagg.pricing.usd-anchor-mints[1]  | 1111111111111111111111111111111 | dexagg.pricing.usd-anchor-mints[1]",
            "dexagg.jupiter.base-url            | ftp://api.jup.ag     | dexagg.jupiter.base-url",
            "dexagg.jupiter.base-url            | not an address       | dexagg.jupiter.base-url",
            "dexagg.jupiter.base-url            | https:///no-host     | dexagg.jupiter.base-url",
            "dexagg.jupiter.taker               | not-a-mint           | dexagg.jupiter.taker",
            "dexagg.jupiter.taker               | ''                   | dexagg.jupiter.taker",
            "dexagg.network                     | solana               | dexagg.network",
            "dexagg.network                     | ''                   | dexagg.network",
        ],
    )
    fun `each check of architecture 3_2 stops the start and names the key`(
        key: String,
        value: String,
        expectedKey: String,
    ) {
        runner
            .withPropertyValues(
                *oneProvider,
                "dexagg.rpc.providers[1].name=free-2",
                "dexagg.rpc.providers[1].kind=FREE",
                "dexagg.rpc.providers[1].url=https://free-2.example/key-2",
                "dexagg.pricing.usd-anchor-mints[0]=${PricingProperties.USDC_MINT}",
                "dexagg.pricing.usd-anchor-mints[1]=${PricingProperties.USDT_MINT}",
                "$key=$value",
            ).run { context -> assertSettingsFailure(context.startupFailure, expectedKey, "") }
    }

    @Test
    fun `a kind that is not FREE or PAID stops the start and names the key`() {
        runner
            .withPropertyValues(*oneProvider, "dexagg.rpc.providers[0].kind=CHEAP")
            .run { context ->
                val failure = assertNotNull(context.startupFailure)
                assertSettingsFailure(failure, "dexagg.rpc.providers[0].kind", "is not FREE or PAID")
                assertFalse("key-1" in causes(failure).joinToString { it.message.orEmpty() })
            }
    }

    /** QA Q-027-6l, 6m, 6n: a missing or empty name, kind, or url names its key, with no inner Java error text. */
    @ParameterizedTest(name = "provider {0} {1} fails with a plain message")
    @CsvSource(
        delimiter = '|',
        value = [
            "kind | missing | dexagg.rpc.providers[1].kind | has no kind",
            "kind | empty   | dexagg.rpc.providers[1].kind | has no kind",
            "name | missing | dexagg.rpc.providers[1].name | has no name",
            "name | empty   | dexagg.rpc.providers[1].name | has no name",
            "url  | missing | dexagg.rpc.providers[1].url  | has no url",
            "url  | empty   | dexagg.rpc.providers[1].url  | has no url",
        ],
    )
    fun `a provider with no name, kind, or url stops the start and names the key`(
        field: String,
        how: String,
        expectedKey: String,
        expectedText: String,
    ) {
        val second =
            mapOf(
                "name" to "dexagg.rpc.providers[1].name=free-2",
                "kind" to "dexagg.rpc.providers[1].kind=FREE",
                "url" to "dexagg.rpc.providers[1].url=https://free-2.example/key-2",
            )
        val values =
            second
                .map { (name, value) ->
                    if (name != field) {
                        value
                    } else if (how == "empty") {
                        "dexagg.rpc.providers[1].$name="
                    } else {
                        null
                    }
                }.filterNotNull()
        runner
            .withPropertyValues(*oneProvider, *values.toTypedArray())
            .run { context ->
                val failure = assertNotNull(context.startupFailure)
                assertSettingsFailure(failure, expectedKey, expectedText)
                val analysis = SettingsFailureAnalyzer().analyze(failure)!!
                val text = analysis.description + analysis.action
                for (inner in listOf("Exception", "java.", "Parameter specified as non-null")) {
                    assertFalse(inner in text, text)
                }
                assertFalse("key-2" in text, text)
            }
    }

    @Test
    fun `kind free in lower case starts as FREE`() {
        for (kind in listOf("free", "Free")) {
            runner
                .withPropertyValues(*oneProvider, "dexagg.rpc.providers[0].kind=$kind")
                .run { context ->
                    assertNull(context.startupFailure)
                    assertEquals(
                        ProviderKind.FREE,
                        context
                            .getBean(RpcProperties::class.java)
                            .providers
                            .single()
                            .kind,
                    )
                }
        }
    }

    @Test
    fun `a provider host with an underscore is not an http or https address`() {
        runner
            .withPropertyValues(*oneProvider, "dexagg.rpc.providers[0].url=https://my_node.example/key-1")
            .run { context ->
                assertSettingsFailure(context.startupFailure, "dexagg.rpc.providers[0].url", "is not an http or https address")
            }
        runner
            .withPropertyValues(*oneProvider, "dexagg.rpc.providers[0].ws-url=wss://my_node.example/key-1")
            .run { context ->
                assertSettingsFailure(context.startupFailure, "dexagg.rpc.providers[0].ws-url", "is not a ws or wss address")
            }
        runner
            .withPropertyValues(*oneProvider, "dexagg.rpc.providers[0].url=http://127.0.0.1:8899/key-1")
            .run { context -> assertNull(context.startupFailure) }
    }

    @Test
    fun `a bad provider url is not in the failure message or the log`(output: CapturedOutput) {
        val secretUrl = "htps://bad.example/?api-key=SECRET-KEY-123"
        val secretWsUrl = "https://ws.example/SECRET-WS-456"
        runner
            .withPropertyValues(*oneProvider, "dexagg.rpc.providers[0].url=$secretUrl")
            .run { context ->
                val failure = assertNotNull(context.startupFailure)
                assertSettingsFailure(failure, "dexagg.rpc.providers[0].url", "provider 'free-1'")
                assertNoSecret(failure, output, "SECRET-KEY-123")
            }
        runner
            .withPropertyValues(*oneProvider, "dexagg.rpc.providers[0].ws-url=$secretWsUrl")
            .run { context ->
                val failure = assertNotNull(context.startupFailure)
                assertSettingsFailure(failure, "dexagg.rpc.providers[0].ws-url", "provider 'free-1'")
                assertNoSecret(failure, output, "SECRET-WS-456")
            }
        // A url that is not even an address (the parser's own error text would hold it).
        runner
            .withPropertyValues(*oneProvider, "dexagg.rpc.providers[0].url=https://bad host/SECRET-789")
            .run { context ->
                val failure = assertNotNull(context.startupFailure)
                assertSettingsFailure(failure, "dexagg.rpc.providers[0].url", "")
                assertNoSecret(failure, output, "SECRET-789")
            }
    }

    @Test
    fun `no provider with a ws-url logs a WARN and the service starts`(output: CapturedOutput) {
        runner
            .withPropertyValues(
                "dexagg.rpc.providers[0].name=free-1",
                "dexagg.rpc.providers[0].kind=FREE",
                "dexagg.rpc.providers[0].url=https://free-1.example/key-1",
                // A full read of 20 minutes cannot keep quiet pools fresh within the 10 second limit.
                "dexagg.indexing.full-read-time=20m",
                "dexagg.indexing.freshness-limit=10s",
            ).run { context ->
                assertNull(context.startupFailure)
                assertTrue(output.out.lines().any { "WARN" in it && "No provider in dexagg.rpc.providers has a ws-url" in it })
            }
    }

    @Test
    fun `no ws-url but a full read within the freshness limit logs no WARN`(output: CapturedOutput) {
        runner
            .withPropertyValues(
                "dexagg.rpc.providers[0].name=free-1",
                "dexagg.rpc.providers[0].kind=FREE",
                "dexagg.rpc.providers[0].url=https://free-1.example/key-1",
                // The devnet settings: a 5 second full read with a 10 second limit (architecture.md 13.5).
                "dexagg.indexing.full-read-time=5s",
                "dexagg.indexing.freshness-limit=10s",
            ).run { context ->
                assertNull(context.startupFailure)
                assertFalse("No provider in dexagg.rpc.providers has a ws-url" in output.out, output.out)
            }
    }

    @Test
    fun `the network binds in any letter case and is logged at INFO at start`(output: CapturedOutput) {
        for (value in listOf("devnet", "DEVNET", "DevNet")) {
            runner.withPropertyValues(*oneProvider, "dexagg.network=$value").run { context ->
                assertNull(context.startupFailure)
                assertEquals(Network.DEVNET, context.getBean(NetworkProperties::class.java).selected)
            }
        }
        runner.withPropertyValues(*oneProvider).run { context ->
            assertNull(context.startupFailure)
            assertEquals(Network.MAINNET, context.getBean(NetworkProperties::class.java).selected)
        }
        assertTrue(
            output.out.lines().any { "INFO" in it && "Network: devnet" in it && "dexagg.network" in it },
            output.out,
        )
        assertTrue(
            output.out.lines().any { "INFO" in it && "Network: mainnet" in it && "dexagg.network" in it },
            output.out,
        )
    }

    @Test
    fun `a provider with a ws-url gives no WARN`(output: CapturedOutput) {
        runner.withPropertyValues(*oneProvider).run { context ->
            assertNull(context.startupFailure)
            assertFalse("has a ws-url" in output.out)
        }
    }

    private fun assertSettingsFailure(
        failure: Throwable?,
        expectedKey: String,
        expectedText: String,
    ) {
        assertNotNull(failure, "the start must fail")
        val analysis = assertNotNull(SettingsFailureAnalyzer().analyze(failure), "a SettingsException must cause the failure")
        assertTrue(expectedKey in analysis.description, analysis.description)
        assertTrue(expectedText in analysis.description, analysis.description)
        assertTrue(expectedKey in analysis.action.orEmpty(), analysis.action)
    }

    private fun assertNoSecret(
        failure: Throwable,
        output: CapturedOutput,
        secret: String,
    ) {
        val analysis = SettingsFailureAnalyzer().analyze(failure)!!
        assertFalse(secret in analysis.description + analysis.action)
        assertFalse(secret in failure.stackTraceToString(), "the url must not be in any exception of the chain")
        assertFalse(secret in output.all, "the url must not be in the log")
    }

    private fun causes(failure: Throwable): List<Throwable> = generateSequence(failure) { it.cause }.toList()
}
