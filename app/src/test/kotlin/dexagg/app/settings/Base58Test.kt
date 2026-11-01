package dexagg.app.settings

import org.junit.jupiter.api.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Base58Test {
    @Test
    fun `decodes known values, with leading ones as zero bytes`() {
        assertContentEquals(ByteArray(0), Base58.decode(""))
        assertContentEquals(byteArrayOf(0), Base58.decode("1"))
        assertContentEquals(byteArrayOf(0, 0, 57), Base58.decode("11z"))
        assertContentEquals(byteArrayOf(58), Base58.decode("21"))
        // "Hello World!" in base58 (Bitcoin alphabet).
        assertContentEquals("Hello World!".toByteArray(), Base58.decode("2NEpo7TZRRrLZSi2U"))
    }

    @Test
    fun `refuses signs that are not in the alphabet`() {
        assertNull(Base58.decode("0OIl"))
        assertNull(Base58.decode("abc-"))
    }

    @Test
    fun `a Solana address decodes to exactly 32 bytes`() {
        assertTrue(isSolanaAddress(PricingProperties.USDC_MINT))
        assertTrue(isSolanaAddress(PricingProperties.USDT_MINT))
        assertTrue(isSolanaAddress("11111111111111111111111111111111")) // System program: 32 zero bytes.
        assertFalse(isSolanaAddress("1111111111111111111111111111111")) // 31 zero bytes.
        assertFalse(isSolanaAddress("")) // 0 bytes.
        assertFalse(isSolanaAddress("EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwy")) // 29 bytes.
        assertFalse(isSolanaAddress("EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1vv")) // Too long.
        assertFalse(isSolanaAddress("EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt10")) // '0' is not base58.
        assertFalse(isSolanaAddress("x".repeat(10_000)))
    }
}
