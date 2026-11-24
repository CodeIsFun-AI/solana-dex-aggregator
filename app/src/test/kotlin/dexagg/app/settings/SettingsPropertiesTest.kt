package dexagg.app.settings

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.math.BigDecimal
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Defaults of architecture.md 3.1 and the checks of 3.2, on the settings classes alone. */
class SettingsPropertiesTest {
    private val provider = ProviderSettings(name = "free-1", kind = "FREE", url = "https://free-1.example")

    @Test
    fun `class defaults are the defaults of architecture 3_1`() {
        val rpc = RpcProperties(providers = listOf(provider))
        assertEquals(Duration.ofSeconds(3), rpc.requestTimeout)
        assertEquals(Duration.ofMinutes(5), rpc.scanTimeout)
        assertEquals(Duration.ofSeconds(5), rpc.probeInterval)
        assertEquals(Duration.ofSeconds(2), rpc.streamSilenceLimit)
        assertEquals(100, provider.maxAccounts)
        assertNull(provider.wsUrl)

        val indexing = IndexingProperties()
        assertEquals(0, BigDecimal("10000").compareTo(indexing.liquidityLimitUsd))
        assertEquals(Duration.ofSeconds(10), indexing.freshnessLimit)
        assertEquals(Duration.ofMinutes(20), indexing.fullReadTime)
        assertEquals(Duration.ofHours(6), indexing.discoveryInterval)
        assertEquals(Duration.ofHours(24), indexing.registrySweepTime)
        assertEquals(Duration.ofSeconds(60), indexing.priceInterval)
        assertEquals(Duration.ofSeconds(1), indexing.publishInterval)
        assertEquals(6, indexing.readConcurrency)

        assertEquals(3, RoutingProperties().hopLimit)
        assertEquals(
            JupiterProperties(
                baseUrl = "https://api.jup.ag",
                apiKey = "",
                taker = "GkwFnmMDvn3HGMpJpWBg8tgJxr3NxNvg3AXxvXVPbRGJ",
            ),
            JupiterProperties(),
        )
        assertEquals(
            listOf("EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v", "Es9vMFrzaCERmJfrF4H2FYD4KCoNkY11McCe8BenwNYB"),
            PricingProperties().usdAnchorMints,
        )
    }

    @Test
    fun `a bad Jupiter base-url or taker names its key and never shows the key`() {
        for (address in listOf("ftp://api.jup.ag", "not an address", "https:///no-host", "https://my_node.example")) {
            val failure = assertThrows<SettingsException> { JupiterProperties(baseUrl = address) }
            assertEquals("dexagg.jupiter.base-url", failure.key)
        }
        for (taker in listOf("", "not-a-mint", "1111111111111111111111111111111")) {
            val failure = assertThrows<SettingsException> { JupiterProperties(taker = taker) }
            assertEquals("dexagg.jupiter.taker", failure.key)
        }
        val withKey = JupiterProperties(apiKey = "SECRET-KEY-123")
        assertFalse("SECRET-KEY-123" in withKey.toString(), withKey.toString())
        assertTrue("<hidden>" in withKey.toString())
    }

    @Test
    fun `the default provider list is empty, so it fails`() {
        val failure = assertThrows<SettingsException> { RpcProperties() }
        assertEquals("dexagg.rpc.providers", failure.key)
        assertTrue("provider list is empty" in failure.message!!)
    }

    @Test
    fun `limits at their edges are allowed`() {
        IndexingProperties(liquidityLimitUsd = BigDecimal.ZERO, readConcurrency = 1)
        RoutingProperties(hopLimit = 1)
        PricingProperties(usdAnchorMints = emptyList())
        RpcProperties(
            providers =
                listOf(
                    ProviderSettings("free-1", "FREE", "https://free-1.example", "wss://free-1.example/ws", maxAccounts = 1),
                    ProviderSettings("paid", "PAID", "http://paid.example", maxAccounts = 100),
                ),
            requestTimeout = Duration.ofMillis(1),
        )
    }

    @Test
    fun `kind in any letter case is allowed`() {
        for (text in listOf("free", "Free", "FREE")) {
            val rpc = RpcProperties(providers = listOf(ProviderSettings("free-1", text, "https://free-1.example")))
            assertEquals(ProviderKind.FREE, rpc.providers.single().kind, text)
        }
        val paid = RpcProperties(providers = listOf(ProviderSettings("paid", "paid", "https://paid.example")))
        assertEquals(ProviderKind.PAID, paid.providers.single().kind)
    }

    @Test
    fun `provider text hides url and ws-url`() {
        val checked = ProviderProperties("free-1", ProviderKind.FREE, "https://host/secret-key-1", "wss://host/secret-key-2")
        val raw = ProviderSettings("free-1", "FREE", "https://host/secret-key-1", "wss://host/secret-key-2")
        for (text in listOf(checked.toString(), raw.toString())) {
            assertFalse("secret-key" in text, text)
            assertTrue("free-1" in text)
        }
        val rpc = RpcProperties(providers = listOf(ProviderSettings("free-1", "FREE", "https://h/secret-key")))
        assertFalse("secret-key" in rpc.toString(), rpc.toString())
    }
}
