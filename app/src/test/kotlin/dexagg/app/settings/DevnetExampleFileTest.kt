package dexagg.app.settings

import org.junit.jupiter.api.Test
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean
import org.springframework.core.io.ClassPathResource
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The committed devnet profile form of technical-standards.md 7 and architecture.md 13.5, 13.6. */
class DevnetExampleFileTest {
    private fun values(): Map<String, String> {
        val properties =
            YamlPropertiesFactoryBean()
                .apply { setResources(ClassPathResource("application-devnet.example.yml")) }
                .getObject()!!
        return properties.stringPropertyNames().associateWith { properties.getProperty(it) }
    }

    @Test
    fun `the example holds the devnet values of architecture 13_5 and 13_6`() {
        val values = values()
        assertEquals("devnet", values["dexagg.network"])
        assertEquals("https://api.devnet.solana.com", values["dexagg.rpc.providers[0].url"])
        assertEquals("FREE", values["dexagg.rpc.providers[0].kind"])
        assertEquals("5s", values["dexagg.indexing.full-read-time"])
        assertEquals("10m", values["dexagg.indexing.discovery-interval"])
        assertEquals("jdbc:postgresql://localhost:5432/dexagg_devnet", values["spring.datasource.url"])
        // The anchor mint line, with the placeholder the owner replaces (13.4).
        assertTrue("11111111111111111111111111111111" == values["dexagg.pricing.usd-anchor-mints[0]"])
    }

    @Test
    fun `the example file holds no secret`() {
        val values = values()
        val secrets =
            values.filterKeys {
                it.contains("api-key", ignoreCase = true) ||
                    it.endsWith("password") ||
                    it.contains("secret", ignoreCase = true)
            }
        secrets.forEach { (key, value) ->
            assertTrue(value.isNullOrEmpty(), "the example file must hold no secret: $key")
        }
        values.forEach { (key, value) ->
            assertFalse(value.contains("SECRET", ignoreCase = true), "the example file holds no secret: $key")
        }
        // A provider url must be a plain public address, never a key placeholder to fill in.
        values.filterKeys { it.startsWith("dexagg.rpc.providers") && it.endsWith(".url") }.forEach { (key, value) ->
            assertFalse("<" in value, "$key must be a real public address, not a placeholder")
        }
    }
}
