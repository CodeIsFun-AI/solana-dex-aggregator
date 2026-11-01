package dexagg.testsupport.fakerpc

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull

class Base58Test {
    @Test
    fun `decodes the system program address to 32 zero bytes`() {
        assertContentEquals(ByteArray(32), Base58.decodeAddress("11111111111111111111111111111111"))
    }

    @Test
    fun `decodes known texts`() {
        assertContentEquals(byteArrayOf(0, 0, 1), Base58.decode("112"))
        assertContentEquals("hello world".toByteArray(), Base58.decode("StV1DL6CwTryKyV"))
        assertContentEquals(ByteArray(0), Base58.decode(""))
    }

    @Test
    fun `decodes the token program address to 32 bytes and back`() {
        val bytes = Base58.decodeAddress(TestAddresses.TOKEN_PROGRAM)!!
        assertEquals(32, bytes.size)
        assertEquals(TestAddresses.TOKEN_PROGRAM, encodeBase58(bytes))
    }

    @Test
    fun `gives null for characters outside the alphabet and for addresses of the wrong size`() {
        for (text in listOf("0", "O", "I", "l", "abc+", "ä")) {
            assertNull(Base58.decode(text), text)
        }
        assertNull(Base58.decodeAddress("1111"))
        assertNull(Base58.decodeAddress("StV1DL6CwTryKyV"))
    }
}
