package dexagg.solana.dex.keys

import org.junit.jupiter.api.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull

class Base58Test {
    @Test
    fun `encodes and decodes known values`() {
        val known =
            listOf(
                ByteArray(0) to "",
                byteArrayOf(0) to "1",
                byteArrayOf(0, 0, 57) to "11z",
                byteArrayOf(58) to "21",
                // "Hello World!" in base58 (Bitcoin alphabet), a common test vector.
                "Hello World!".toByteArray() to "2NEpo7TZRRrLZSi2U",
            )
        known.forEach { (bytes, text) ->
            assertEquals(text, Base58.encode(bytes))
            assertContentEquals(bytes, Base58.decodeOrNull(text))
        }
    }

    @Test
    fun `round trip of known keys, also keys with leading zero bytes`() {
        val keys =
            listOf(
                // USDC mint: no leading zero byte.
                "EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v",
                // System program: 32 zero bytes, so 32 leading '1' signs.
                "11111111111111111111111111111111",
                // Sysvar clock: first byte is 6, not zero.
                "SysvarC1ock11111111111111111111111111111111",
                // Token accounts of the Raydium AMM authority (mainnet), with one and two leading zero bytes.
                "1yYy5Vcy5Zop8Q2cPeJhyPtGpn5G46XWMZCR4s6F4y",
                "11RiDGRArdrt8Y83d3hd88ELWRNJbtsbKDFppwF8ev",
            )
        keys.forEach { text ->
            val bytes = Base58.decodeOrNull(text)!!
            assertEquals(32, bytes.size, text)
            assertEquals(text, Base58.encode(bytes))
        }
        assertEquals(0, Base58.decodeOrNull("1yYy5Vcy5Zop8Q2cPeJhyPtGpn5G46XWMZCR4s6F4y")!![0].toInt())
        val twoZeros = Base58.decodeOrNull("11RiDGRArdrt8Y83d3hd88ELWRNJbtsbKDFppwF8ev")!!
        assertEquals(listOf<Byte>(0, 0), twoZeros.take(2))
    }

    @Test
    fun `round trip of bytes with leading zero bytes`() {
        val bytes = ByteArray(32) { if (it < 5) 0 else (it * 7).toByte() }
        val text = Base58.encode(bytes)
        assertEquals("11111", text.take(5))
        assertContentEquals(bytes, Base58.decodeOrNull(text))
    }

    @Test
    fun `refuses signs that are not in the alphabet`() {
        listOf("0", "O", "I", "l", "abc-", "ab c").forEach { assertNull(Base58.decodeOrNull(it), it) }
    }
}
