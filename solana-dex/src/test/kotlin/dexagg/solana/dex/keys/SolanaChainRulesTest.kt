package dexagg.solana.dex.keys

import org.junit.jupiter.api.Test
import java.math.BigInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SolanaChainRulesTest {
    private val rules = SolanaChainRules()

    @Test
    fun `chain name and largest token amount`() {
        assertEquals("solana", rules.chain)
        assertEquals(BigInteger("18446744073709551615"), rules.maxTokenAmount)
    }

    @Test
    fun `SOLANADEXA-12 AC 3 and AC 4 - a mint text looks like an address, a symbol does not`() {
        assertTrue(rules.looksLikeAddress("EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v"))
        assertFalse(rules.looksLikeAddress("USDC"))
        assertFalse(rules.looksLikeAddress("usdc"))
    }

    @Test
    fun `text looks like an address only when it decodes to exactly 32 bytes`() {
        assertTrue(rules.looksLikeAddress("11111111111111111111111111111111")) // 32 zero bytes.
        assertTrue(rules.looksLikeAddress(Base58.encode(ByteArray(32) { 0xFF.toByte() }))) // Largest 32-byte text.
        assertFalse(rules.looksLikeAddress("1111111111111111111111111111111")) // 31 bytes.
        assertFalse(rules.looksLikeAddress("111111111111111111111111111111111")) // 33 bytes.
        assertFalse(rules.looksLikeAddress(Base58.encode(ByteArray(31) { 7 })))
        assertFalse(rules.looksLikeAddress(Base58.encode(ByteArray(33) { 7 })))
        assertFalse(rules.looksLikeAddress(""))
        assertFalse(rules.looksLikeAddress("x".repeat(10_000)))
    }

    @Test
    fun `text with 0, O, I, or l does not look like an address`() {
        val valid = "EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v"
        listOf('0', 'O', 'I', 'l').forEach { sign ->
            assertFalse(rules.looksLikeAddress(valid.dropLast(1) + sign), "with '$sign'")
        }
    }
}
