package dexagg.solana.dex.keys

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

class PubkeyTest {
    private val usdcText = "EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v"

    @Test
    fun `reads and shows base58 text`() {
        val key = Pubkey.fromBase58(usdcText)
        assertEquals(usdcText, key.toBase58())
        assertEquals(usdcText, key.toString())
        assertEquals(32, key.toBytes().size)
        assertEquals(key, Pubkey.fromBytes(key.toBytes()))
    }

    @Test
    fun `equality is by bytes`() {
        val first = Pubkey.fromBase58(usdcText)
        val second = Pubkey.fromBytes(Base58.decodeOrNull(usdcText)!!)
        assertEquals(first, second)
        assertEquals(first.hashCode(), second.hashCode())
        assertNotEquals(first, Pubkey.fromBase58("11111111111111111111111111111111"))
    }

    @Test
    fun `the key cannot be changed from outside`() {
        val bytes = ByteArray(32) { 1 }
        val key = Pubkey.fromBytes(bytes)
        bytes[0] = 9
        key.toBytes()[1] = 9
        assertContentEquals(ByteArray(32) { 1 }, key.toBytes())
    }

    @Test
    fun `bad text gives a clear error`() {
        val badSign = assertThrows<InvalidPubkeyException> { Pubkey.fromBase58("EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt10") }
        assertContains(badSign.message!!, "not base58")
        val tooShort = assertThrows<InvalidPubkeyException> { Pubkey.fromBase58("1111111111111111111111111111111") }
        assertContains(tooShort.message!!, "31 bytes, not 32")
        val tooLong = assertThrows<InvalidPubkeyException> { Pubkey.fromBase58("x".repeat(10_000)) }
        assertContains(tooLong.message!!, "10000 signs")
        assertThrows<InvalidPubkeyException> { Pubkey.fromBase58("") }
        assertThrows<InvalidPubkeyException> { Pubkey.fromBytes(ByteArray(31)) }
    }

    @Test
    fun `fromBase58OrNull gives null for bad text`() {
        assertEquals(Pubkey.fromBase58(usdcText), Pubkey.fromBase58OrNull(usdcText))
        assertNull(Pubkey.fromBase58OrNull("USDC"))
        assertNull(Pubkey.fromBase58OrNull("x".repeat(45)))
    }

    @Test
    fun `program address constants are valid keys`() {
        assertEquals("TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA", ProgramIds.SPL_TOKEN.toBase58())
        assertEquals("TokenzQdBNbLqP5VEhdkAS6EPFLC1PHnBqCXEpPxuEb", ProgramIds.TOKEN_2022.toBase58())
        assertEquals("metaqbxxUerdq28cj1RbAWkYQm3ybzjb6a8bt518x1s", ProgramIds.METAPLEX_TOKEN_METADATA.toBase58())
        assertEquals("SysvarC1ock11111111111111111111111111111111", ProgramIds.CLOCK_SYSVAR.toBase58())
    }
}
