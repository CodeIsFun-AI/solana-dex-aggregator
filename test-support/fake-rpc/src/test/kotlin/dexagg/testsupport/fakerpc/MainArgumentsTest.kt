package dexagg.testsupport.fakerpc

import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class MainArgumentsTest {
    @Test
    fun `reads --port and --snapshot in any order`() {
        val expected = MainOptions(8899, Path.of("acceptance-tests/fixtures/a.json"))

        assertEquals(expected, parseArguments(arrayOf("--port", "8899", "--snapshot", "acceptance-tests/fixtures/a.json")))
        assertEquals(expected, parseArguments(arrayOf("--snapshot", "acceptance-tests/fixtures/a.json", "--port", "8899")))
    }

    @Test
    fun `reads --ws-port, which is a free port when not given`() {
        val withWs = parseArguments(arrayOf("--port", "8899", "--snapshot", "a.json", "--ws-port", "8900"))
        assertEquals(8900, withWs.wsPort)
        assertEquals(0, parseArguments(arrayOf("--port", "8899", "--snapshot", "a.json")).wsPort)
        for (bad in listOf("abc", "70000", "-1")) {
            assertFailsWith<IllegalArgumentException>(
                bad,
            ) { parseArguments(arrayOf("--port", "8899", "--snapshot", "a.json", "--ws-port", bad)) }
        }
    }

    @Test
    fun `refuses missing, unknown, and bad arguments`() {
        val bad =
            listOf(
                arrayOf("--port", "8899"),
                arrayOf("--snapshot", "a.json"),
                arrayOf("--port", "abc", "--snapshot", "a.json"),
                arrayOf("--port", "70000", "--snapshot", "a.json"),
                arrayOf("--port", "8899", "--snapshot"),
                arrayOf("--port", "8899", "--snapshot", "a.json", "--verbose", "yes"),
            )
        for (args in bad) {
            assertFailsWith<IllegalArgumentException>(args.joinToString(" ")) { parseArguments(args) }
        }
    }
}
