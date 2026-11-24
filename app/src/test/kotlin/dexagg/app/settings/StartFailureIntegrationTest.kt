package dexagg.app.settings

import dexagg.app.DexAggApplication
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.boot.SpringApplication
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Starts the whole service as the owner does, and shows the message printed when a setting is wrong.
 * The settings fail before any database use; Flyway is off so no database is needed.
 */
@ExtendWith(OutputCaptureExtension::class)
class StartFailureIntegrationTest {
    private val baseArgs =
        arrayOf(
            "--spring.main.web-application-type=none",
            "--spring.flyway.enabled=false",
        )

    private fun start(vararg args: String) {
        assertThrows<Throwable> { SpringApplication.run(DexAggApplication::class.java, *baseArgs, *args).close() }
    }

    @Test
    fun `a start without the owner's settings stops with the provider list message`(output: CapturedOutput) {
        start()
        assertTrue("APPLICATION FAILED TO START" in output.out, output.out)
        assertTrue("Setting dexagg.rpc.providers: the provider list is empty" in output.out, output.out)
    }

    @Test
    fun `a bad Jupiter base-url stops the start and its message names the key without the key`(output: CapturedOutput) {
        start(
            "--dexagg.rpc.providers[0].name=free-1",
            "--dexagg.rpc.providers[0].kind=FREE",
            "--dexagg.rpc.providers[0].url=https://free-1.example",
            "--dexagg.jupiter.base-url=ftp://api.jup.ag/?api-key=SECRET-KEY-123",
        )
        assertTrue("APPLICATION FAILED TO START" in output.out, output.out)
        assertTrue("dexagg.jupiter.base-url" in output.out, output.out)
        assertFalse("SECRET-KEY-123" in output.all, output.all)
    }

    @Test
    fun `a bad Jupiter taker stops the start and its message never shows the key`(output: CapturedOutput) {
        start(
            "--dexagg.rpc.providers[0].name=free-1",
            "--dexagg.rpc.providers[0].kind=FREE",
            "--dexagg.rpc.providers[0].url=https://free-1.example",
            "--dexagg.jupiter.taker=not-a-mint",
            "--dexagg.jupiter.api-key=SECRET-KEY-123",
        )
        assertTrue("APPLICATION FAILED TO START" in output.out, output.out)
        assertTrue("dexagg.jupiter.taker" in output.out, output.out)
        assertFalse("SECRET-KEY-123" in output.all, output.all)
    }

    @Test
    fun `a bad provider url stops the start, the message names the key and never shows the url`(output: CapturedOutput) {
        start(
            "--dexagg.rpc.providers[0].name=free-1",
            "--dexagg.rpc.providers[0].kind=FREE",
            "--dexagg.rpc.providers[0].url=ftp://bad.example/?api-key=SECRET-KEY-123",
        )
        assertTrue("APPLICATION FAILED TO START" in output.out, output.out)
        assertTrue("dexagg.rpc.providers[0].url" in output.out, output.out)
        assertFalse("SECRET-KEY-123" in output.all, output.all)
    }

    @Test
    fun `a bad kind stops the start and the message names the key`(output: CapturedOutput) {
        start(
            "--dexagg.rpc.providers[0].name=free-1",
            "--dexagg.rpc.providers[0].kind=CHEAP",
            "--dexagg.rpc.providers[0].url=https://free-1.example/SECRET-KEY-123",
        )
        assertTrue("APPLICATION FAILED TO START" in output.out, output.out)
        assertTrue("dexagg.rpc.providers[0].kind" in output.out, output.out)
        assertFalse("SECRET-KEY-123" in output.all, output.all)
    }

    @Test
    fun `a provider with no kind or no name stops the start with a plain message that names the key`(output: CapturedOutput) {
        start(
            "--dexagg.rpc.providers[0].name=free-1",
            "--dexagg.rpc.providers[0].url=https://free-1.example/SECRET-KEY-123",
        )
        start(
            "--dexagg.rpc.providers[0].kind=FREE",
            "--dexagg.rpc.providers[0].url=https://free-1.example/SECRET-KEY-123",
        )
        assertTrue("Setting dexagg.rpc.providers[0].kind: provider 'free-1' has no kind" in output.out, output.out)
        assertTrue("Setting dexagg.rpc.providers[0].name: the provider has no name" in output.out, output.out)
        assertFalse("NullPointerException" in output.all, output.all)
        assertFalse("Parameter specified as non-null" in output.all, output.all)
        assertFalse("SECRET-KEY-123" in output.all, output.all)
    }
}
