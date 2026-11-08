package dexagg.solana.dex.token

import dexagg.solana.dex.keys.ProgramIds
import dexagg.solana.dex.keys.Pubkey
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class MintDecoderTest {
    private val splOwner = ProgramIds.SPL_TOKEN
    private val token2022Owner = ProgramIds.TOKEN_2022

    @Test
    fun `USDC mint has 6 decimals and no extension`() {
        val mint = MintDecoder.decode(splOwner, TokenFixtures.load("usdc-mint"))
        assertEquals(MintData(decimals = 6, transferFee = null, tokenMetadataSymbol = null), mint)
    }

    @Test
    fun `mint with no metadata has 9 decimals`() {
        val mint = MintDecoder.decode(splOwner, TokenFixtures.load("no-metadata-mint"))
        assertEquals(MintData(9, null, null), mint)
    }

    @Test
    fun `PYUSD Token-2022 mint has TransferFeeConfig and TokenMetadata`() {
        // Expected values come from reading the account bytes: epoch 605 (0x25d), maximum fee 0, 0 basis points.
        val mint = MintDecoder.decode(token2022Owner, TokenFixtures.load("pyusd-mint"))
        assertEquals(6, mint.decimals)
        val zero = BigInteger.ZERO
        val fee = TransferFee(BigInteger.valueOf(605), zero, 0)
        assertEquals(TransferFeeConfig(fee, fee), mint.transferFee)
        assertEquals("PYUSD", mint.tokenMetadataSymbol)
        assertEquals(zero, mint.transferFee!!.fee(BigInteger.valueOf(1_000_000), 700))
    }

    @Test
    fun `USDC Metaplex metadata gives the symbol USDC`() {
        val usdc = Pubkey.fromBase58("EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v")
        val raw = MetaplexMetadata.decodeSymbol(ProgramIds.METAPLEX_TOKEN_METADATA, TokenFixtures.load("usdc-metadata"), usdc)
        assertEquals("USDC", TokenSymbol.resolve(null, raw))
    }

    @Test
    fun `symbol of the fixtures follows the rule`() {
        val usdc = Pubkey.fromBase58("EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v")
        val usdcMint = MintDecoder.decode(splOwner, TokenFixtures.load("usdc-mint"))
        val metaplex = MetaplexMetadata.decodeSymbol(ProgramIds.METAPLEX_TOKEN_METADATA, TokenFixtures.load("usdc-metadata"), usdc)
        assertEquals("USDC", TokenSymbol.resolve(usdcMint.tokenMetadataSymbol, metaplex))
        val pyusd = MintDecoder.decode(token2022Owner, TokenFixtures.load("pyusd-mint"))
        assertEquals("PYUSD", TokenSymbol.resolve(pyusd.tokenMetadataSymbol, null))
        // SOLANADEXA-12 AC 7: a mint with no metadata account has an empty symbol.
        val noMeta = MintDecoder.decode(splOwner, TokenFixtures.load("no-metadata-mint"))
        assertEquals("", TokenSymbol.resolve(noMeta.tokenMetadataSymbol, null))
    }

    @Test
    fun `metadata address of the fixtures`() {
        assertEquals(
            "5x38Kp4hvdomTCnCrAny4UtMUt5rQBdB6px2K1Ui45Wq",
            MetaplexMetadata.metadataAddress(Pubkey.fromBase58("EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v")).toBase58(),
        )
        assertEquals(
            "AnMNRfThtWkUjKZ4GXonG1fYVLaHFEvpcvLcJaXa2KiK",
            MetaplexMetadata.metadataAddress(Pubkey.fromBase58("Af6CcjXhaJd6tzTrPmPF6jWHGLP9ngAsZUHNez61QcLd")).toBase58(),
        )
    }

    // A synthetic Token-2022 mint (not from the chain) with fees that are not 0, and unknown extensions around them.
    private fun syntheticMint(extensions: ByteArray): ByteArray {
        val data = ByteArray(166)
        data[44] = 9
        data[45] = 1
        data[165] = 1
        return data + extensions
    }

    private fun u16(v: Int) = byteArrayOf(v.toByte(), (v shr 8).toByte())

    private fun u32(v: Int) = u16(v and 0xFFFF) + u16(v shr 16)

    private fun u64(v: Long) = ByteArray(8) { (v shr (8 * it)).toByte() }

    private fun entry(
        type: Int,
        value: ByteArray,
    ) = u16(type) + u16(value.size) + value

    private fun feeValue(
        oldEpoch: Long,
        oldMax: Long,
        oldBps: Int,
        newEpoch: Long,
        newMax: Long,
        newBps: Int,
    ) = ByteArray(72) + u64(oldEpoch) + u64(oldMax) + u16(oldBps) + u64(newEpoch) + u64(newMax) + u16(newBps)

    private fun text(s: String) = u32(s.toByteArray().size) + s.toByteArray()

    @Test
    fun `synthetic mint gives older and newer fee and the symbol, skipping unknown extensions`() {
        val metadata = ByteArray(64) + text("Some Token") + text("SMT\u0000\u0000") + text("https://x")
        val bytes =
            ByteArrayOutputStream().apply {
                write(entry(14, ByteArray(10)))
                write(entry(1, feeValue(5, 100, 25, 9, 200, 50)))
                write(entry(19, metadata))
            }
        val mint = MintDecoder.decode(token2022Owner, syntheticMint(bytes.toByteArray()))
        assertEquals(9, mint.decimals)
        val config = assertNotNull(mint.transferFee)
        assertEquals(TransferFee(BigInteger.valueOf(5), BigInteger.valueOf(100), 25), config.older)
        assertEquals(TransferFee(BigInteger.valueOf(9), BigInteger.valueOf(200), 50), config.newer)
        assertEquals("SMT\u0000\u0000", mint.tokenMetadataSymbol)
        assertEquals("SMT", TokenSymbol.resolve(mint.tokenMetadataSymbol, "OTHER"))
    }

    @Test
    fun `Token-2022 mint with no extension entries has no fee and no symbol`() {
        val mint = MintDecoder.decode(token2022Owner, syntheticMint(ByteArray(0)))
        assertNull(mint.transferFee)
        assertNull(mint.tokenMetadataSymbol)
    }

    @Test
    fun `167 bytes with one tail byte of any value decode with no fee and no symbol`() {
        for (value in listOf(0x00, 0x01, 0xFF)) {
            val data = syntheticMint(byteArrayOf(value.toByte()))
            assertEquals(167, data.size)
            val mint = MintDecoder.decode(token2022Owner, data)
            assertNull(mint.transferFee)
            assertNull(mint.tokenMetadataSymbol)
        }
    }

    @Test
    fun `168 and 169 bytes with tail type 0 decode with no fee and no symbol`() {
        for (tail in listOf(byteArrayOf(0x00, 0x00), byteArrayOf(0x00, 0x00, 0x00))) {
            val mint = MintDecoder.decode(token2022Owner, syntheticMint(tail))
            assertNull(mint.transferFee)
            assertNull(mint.tokenMetadataSymbol)
        }
    }

    @Test
    fun `168 and 169 bytes with a tail type other than 0 give a decode error`() {
        for (tail in listOf(byteArrayOf(0x01, 0x00), byteArrayOf(0x01, 0x00, 0x00))) {
            assertThrows<TokenDecodeException> { MintDecoder.decode(token2022Owner, syntheticMint(tail)) }
        }
    }

    @Test
    fun `a valid list followed by type 0 padding decodes the entries before it`() {
        val feeList = entry(1, feeValue(5, 100, 25, 9, 200, 50))
        // Type 0 ends the list, whatever follows it: two more zero bytes are ignored.
        for (padding in listOf(byteArrayOf(0x00, 0x00), byteArrayOf(0x00, 0x00, 0x01, 0x00))) {
            val mint = MintDecoder.decode(token2022Owner, syntheticMint(feeList + padding))
            val config = assertNotNull(mint.transferFee)
            assertEquals(TransferFee(BigInteger.valueOf(5), BigInteger.valueOf(100), 25), config.older)
            assertEquals(TransferFee(BigInteger.valueOf(9), BigInteger.valueOf(200), 50), config.newer)
        }
    }

    @Test
    fun `a valid list followed by 1 to 3 bytes starting with a type other than 0 gives a decode error`() {
        val feeList = entry(1, feeValue(5, 100, 25, 9, 200, 50))
        // Two and three tail bytes: the type is not 0, and fewer than 2 bytes are left for its length.
        assertThrows<TokenDecodeException> { MintDecoder.decode(token2022Owner, syntheticMint(feeList + byteArrayOf(0x01, 0x00))) }
        assertThrows<TokenDecodeException> {
            MintDecoder.decode(token2022Owner, syntheticMint(feeList + byteArrayOf(0x01, 0x00, 0x05)))
        }
        // One stray byte is padding and never a type: the list ends and the entry before it decodes.
        val mint = MintDecoder.decode(token2022Owner, syntheticMint(feeList + byteArrayOf(0x01)))
        assertNotNull(mint.transferFee)
    }

    @Test
    fun `SOLANADEXA-13 AC 8 a cut TransferFeeConfig header gives a decode error, never no fee`() {
        // The list ends after the type and length of a TransferFeeConfig entry: its value is missing.
        assertThrows<TokenDecodeException> { MintDecoder.decode(token2022Owner, syntheticMint(u16(1) + u16(108))) }
        // The list ends inside the entry header of a TransferFeeConfig: the type is there, the length is not.
        assertThrows<TokenDecodeException> { MintDecoder.decode(token2022Owner, syntheticMint(u16(1) + byteArrayOf(0x00))) }
    }

    @Test
    fun `wrong owner gives a decode error`() {
        assertThrows<TokenDecodeException> { MintDecoder.decode(ProgramIds.CLOCK_SYSVAR, TokenFixtures.load("usdc-mint")) }
        assertThrows<TokenDecodeException> {
            MetaplexMetadata.decodeSymbol(
                splOwner,
                TokenFixtures.load("usdc-metadata"),
                Pubkey.fromBase58("EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v"),
            )
        }
    }

    @Test
    fun `metadata of another mint gives a decode error`() {
        assertThrows<TokenDecodeException> {
            MetaplexMetadata.decodeSymbol(ProgramIds.METAPLEX_TOKEN_METADATA, TokenFixtures.load("usdc-metadata"), ProgramIds.CLOCK_SYSVAR)
        }
    }

    @Test
    fun `cut mint data gives a decode error at every length, never another exception`() {
        for ((owner, name) in listOf(splOwner to "usdc-mint", token2022Owner to "pyusd-mint")) {
            val full = TokenFixtures.load(name)
            for (size in 0 until full.size) {
                val cut = full.copyOf(size)
                try {
                    MintDecoder.decode(owner, cut)
                } catch (e: TokenDecodeException) {
                    // expected for a broken size; a cut that happens to end on an entry border may decode
                }
            }
        }
        assertThrows<TokenDecodeException> { MintDecoder.decode(splOwner, ByteArray(81)) }
        assertThrows<TokenDecodeException> { MintDecoder.decode(splOwner, ByteArray(0)) }
        assertThrows<TokenDecodeException> { MintDecoder.decode(token2022Owner, TokenFixtures.load("pyusd-mint").copyOf(300)) }
        assertThrows<TokenDecodeException> { MintDecoder.decode(token2022Owner, TokenFixtures.load("pyusd-mint").copyOf(100)) }
    }

    @Test
    fun `wrong size, account type, or uninitialized mint gives a decode error`() {
        assertThrows<TokenDecodeException> { MintDecoder.decode(splOwner, TokenFixtures.load("usdc-mint") + ByteArray(1)) }
        val wrongType = TokenFixtures.load("pyusd-mint").also { it[165] = 2 }
        assertThrows<TokenDecodeException> { MintDecoder.decode(token2022Owner, wrongType) }
        val uninitialized = TokenFixtures.load("usdc-mint").also { it[45] = 0 }
        assertThrows<TokenDecodeException> { MintDecoder.decode(splOwner, uninitialized) }
        assertThrows<TokenDecodeException> { MintDecoder.decode(token2022Owner, ByteArray(120).also { it[45] = 1 }) }
    }

    @Test
    fun `extension longer than the data, and a text longer than the data, give a decode error`() {
        assertThrows<TokenDecodeException> { MintDecoder.decode(token2022Owner, syntheticMint(u16(1) + u16(500) + ByteArray(10))) }
        // TransferFeeConfig value too short for its fields.
        assertThrows<TokenDecodeException> { MintDecoder.decode(token2022Owner, syntheticMint(entry(1, ByteArray(20)))) }
        // TokenMetadata whose name length is larger than the rest.
        val badMeta = ByteArray(64) + u32(1_000_000) + ByteArray(4)
        assertThrows<TokenDecodeException> { MintDecoder.decode(token2022Owner, syntheticMint(entry(19, badMeta))) }
        // A length with the high bit set (a negative Int) is also refused.
        val hugeMeta = ByteArray(64) + u32(-1)
        assertThrows<TokenDecodeException> { MintDecoder.decode(token2022Owner, syntheticMint(entry(19, hugeMeta))) }
    }

    @Test
    fun `cut Metaplex data gives a decode error at every length`() {
        val usdc = Pubkey.fromBase58("EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v")
        val full = TokenFixtures.load("usdc-metadata")
        for (size in 0 until 110) {
            assertThrows<TokenDecodeException>("size $size") {
                MetaplexMetadata.decodeSymbol(ProgramIds.METAPLEX_TOKEN_METADATA, full.copyOf(size), usdc)
            }
        }
    }

    @Test
    fun `symbol that is not UTF-8 gives a decode error`() {
        val usdc = Pubkey.fromBase58("EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v")
        val data = byteArrayOf(4) + ByteArray(32) + usdc.toBytes() + u32(0) + u32(2) + byteArrayOf(0xC3.toByte(), 0x28)
        assertThrows<TokenDecodeException> { MetaplexMetadata.decodeSymbol(ProgramIds.METAPLEX_TOKEN_METADATA, data, usdc) }
    }
}
