package dexagg.app.settings

import org.junit.jupiter.api.Test
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean
import org.springframework.core.io.ClassPathResource
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The settings files of technical-standards.md 7. */
class SettingsFilesTest {
    private fun keys(file: String): Set<String> =
        YamlPropertiesFactoryBean()
            .apply { setResources(ClassPathResource(file)) }
            .getObject()!!
            .keys
            // Not stringPropertyNames(): it leaves out keys with number values.
            .map { it.toString() }
            .map { it.replace(Regex("\\[\\d+]"), "[]") }
            .toSet()

    @Test
    fun `the example file has every key of application yaml and every provider field`() {
        val defaults = keys("application.yaml").filterNot { it == "dexagg.rpc.providers" }.toSet()
        val example = keys("application-test.example.yml")
        assertEquals(emptySet(), defaults - example, "keys missing in application-test.example.yml")
        val providerFields = listOf("name", "kind", "url", "ws-url", "max-accounts")
        providerFields.forEach { assertTrue("dexagg.rpc.providers[].$it" in example, "missing provider field $it") }
    }

    @Test
    fun `the example provider addresses are placeholders, not real keys`() {
        val values =
            YamlPropertiesFactoryBean()
                .apply { setResources(ClassPathResource("application-test.example.yml")) }
                .getObject()!!
        val addresses = values.stringPropertyNames().filter { it.endsWith(".url") || it.endsWith(".ws-url") }
        assertTrue(addresses.isNotEmpty())
        addresses.filter { it.startsWith("dexagg.rpc.providers") }.forEach { key ->
            assertTrue(values.getProperty(key).endsWith("/<your-key>"), "$key must be a placeholder")
        }
    }

    @Test
    fun `the default provider list in application yaml is empty`() {
        val values =
            YamlPropertiesFactoryBean()
                .apply { setResources(ClassPathResource("application.yaml")) }
                .getObject()!!
        assertEquals("", values.getProperty("dexagg.rpc.providers"))
    }
}
