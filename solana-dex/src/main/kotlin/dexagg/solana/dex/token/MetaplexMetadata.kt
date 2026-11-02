package dexagg.solana.dex.token

import dexagg.solana.dex.keys.ProgramIds
import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.keys.findProgramAddress

/** Reads the Metaplex Token Metadata account of a mint (architecture.md 6.2). */
object MetaplexMetadata {
    private val SEED = "metadata".toByteArray(Charsets.US_ASCII)

    /** The address of the Metaplex metadata account of [mint]: `findProgramAddress(["metadata", program, mint], program)`. */
    fun metadataAddress(mint: Pubkey): Pubkey {
        val program = ProgramIds.METAPLEX_TOKEN_METADATA
        return findProgramAddress(listOf(SEED, program.toBytes(), mint.toBytes()), program).address
    }

    /**
     * Decodes the raw symbol of a Metaplex metadata account owned by [owner]. It checks the owner and that the
     * account is the metadata of [mint]. Use [TokenSymbol.resolve] for the final symbol.
     */
    fun decodeSymbol(
        owner: Pubkey,
        data: ByteArray,
        mint: Pubkey,
    ): String {
        if (owner != ProgramIds.METAPLEX_TOKEN_METADATA) {
            throw TokenDecodeException("The metadata account is owned by $owner, not by the Metaplex Token Metadata program.")
        }
        val reader = ByteReader(data, 0, "The metadata account")
        reader.skip(1) // key
        reader.skip(32) // update authority
        val dataMint = Pubkey.fromBytes(reader.bytes(32))
        if (dataMint != mint) {
            throw TokenDecodeException("The metadata account is for mint $dataMint, not for $mint.")
        }
        reader.string() // name
        return reader.string()
    }
}
