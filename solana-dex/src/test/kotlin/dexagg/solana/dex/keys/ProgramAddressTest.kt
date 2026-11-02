package dexagg.solana.dex.keys

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.security.MessageDigest
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ProgramAddressTest {
    private val usdcMint = Pubkey.fromBase58("EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v")
    private val wrappedSolMint = Pubkey.fromBase58("So11111111111111111111111111111111111111112")
    private val associatedTokenProgram = Pubkey.fromBase58("ATokenGPvbdGVxr1b2hvZbsiqW5xWH25efTNsLJA8knL")
    private val systemProgram = Pubkey.fromBase58("11111111111111111111111111111111")

    private fun associatedTokenAccount(
        owner: String,
        mint: Pubkey,
    ) = findProgramAddress(
        listOf(Pubkey.fromBase58(owner).toBytes(), ProgramIds.SPL_TOKEN.toBytes(), mint.toBytes()),
        associatedTokenProgram,
    )

    @Test
    fun `Metaplex metadata address of the USDC mint`() {
        // Source: Solana mainnet, getAccountInfo of 5x38Kp4hvdomTCnCrAny4UtMUt5rQBdB6px2K1Ui45Wq on 2026-11-02.
        // Its owner is the Metaplex program, and its data holds the USDC mint, the name "USD Coin" and the symbol "USDC".
        val metadata =
            findProgramAddress(
                listOf("metadata".toByteArray(), ProgramIds.METAPLEX_TOKEN_METADATA.toBytes(), usdcMint.toBytes()),
                ProgramIds.METAPLEX_TOKEN_METADATA,
            )
        assertEquals(ProgramAddress(Pubkey.fromBase58("5x38Kp4hvdomTCnCrAny4UtMUt5rQBdB6px2K1Ui45Wq"), 255), metadata)
    }

    @Test
    fun `associated token account of a USDC holder`() {
        // Source: Solana mainnet, getTokenAccountsByOwner(2wmVCSfPxGPjrnMMn7rchp4uaeoTqN39mXFC2zhPdri9, USDC mint)
        // on 2026-11-02 gives this one account. The owner is the update authority of the USDC metadata.
        val account = associatedTokenAccount("2wmVCSfPxGPjrnMMn7rchp4uaeoTqN39mXFC2zhPdri9", usdcMint)
        assertEquals(ProgramAddress(Pubkey.fromBase58("Boa4U4LqByXXxDndijcYHHpfA8qf47SNYLV16zLYKxph"), 255), account)
    }

    @Test
    fun `associated token account of the Raydium AMM authority for wrapped SOL`() {
        // Source: Solana mainnet, getTokenAccountsByOwner(5Q544fKrFoe6tsEbD7S8EmxGTJYAKtTVhAW5Q5pge4j1, wrapped SOL mint)
        // on 2026-11-02 lists this account.
        val account = associatedTokenAccount("5Q544fKrFoe6tsEbD7S8EmxGTJYAKtTVhAW5Q5pge4j1", wrappedSolMint)
        assertEquals(ProgramAddress(Pubkey.fromBase58("qx84tiXFKS93Md34ENxNBNu33vPsEJ4BU1o7KYHm6pV"), 255), account)
    }

    @Test
    fun `address whose bump 255 is on the curve takes bump 254`() {
        // Source: Solana documentation, "Program Derived Address" page (solana.com/docs/core/pda):
        // seeds ["helloWorld"] with program 11111111111111111111111111111111 give this PDA and bump 254.
        val seeds = listOf("helloWorld".toByteArray())
        val address = findProgramAddress(seeds, systemProgram)
        assertEquals(ProgramAddress(Pubkey.fromBase58("46GZzzetjCURsdFPb7rcnspbEMnCBXe9kpjrsZAkKb6X"), 254), address)

        // The hash with bump 255 is a valid Ed25519 point, so the rule skips it.
        val bump255Hash =
            MessageDigest.getInstance("SHA-256").run {
                update(seeds[0])
                update(255.toByte())
                update(systemProgram.toBytes())
                update("ProgramDerivedAddress".toByteArray())
                digest()
            }
        assertTrue(isOnEd25519Curve(bump255Hash))
        assertFalse(isOnEd25519Curve(address.address.toBytes()))
    }

    @Test
    fun `seeds that break the Solana rules are refused`() {
        assertThrows<InvalidSeedsException> { findProgramAddress(listOf(ByteArray(33)), systemProgram) }
        assertThrows<InvalidSeedsException> { findProgramAddress(List(16) { ByteArray(1) }, systemProgram) }
        findProgramAddress(listOf(ByteArray(32)), systemProgram)
        findProgramAddress(List(15) { ByteArray(1) }, systemProgram)
    }
}
