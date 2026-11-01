package dexagg.solana.rpc

import kotlin.test.Test
import kotlin.test.assertEquals

class Base58Test {
    @Test
    fun `encodes known values`() {
        assertEquals("", Base58.encode(ByteArray(0)))
        assertEquals("11111111111111111111111111111111", Base58.encode(ByteArray(32)))
        assertEquals("1", Base58.encode(byteArrayOf(0)))
        assertEquals("2", Base58.encode(byteArrayOf(1)))
        assertEquals("5R", Base58.encode(byteArrayOf(1, 0)))
        // The tag of CPMM and CLMM pools (architecture.md 6.7), as base58.
        assertEquals("iUE1qg7KXeV", Base58.encode(hex("f7ede3f5d7c3de46")))
    }

    @Test
    fun `encodes a known Solana program address`() {
        // SPL Token program id bytes, from the Solana SDK.
        val bytes =
            hex("06ddf6e1d765a193d9cbe146ceeb79ac1cb485ed5f5b37913a8cf5857eff00a9")
        assertEquals("TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA", Base58.encode(bytes))
    }

    private fun hex(text: String): ByteArray = text.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}
