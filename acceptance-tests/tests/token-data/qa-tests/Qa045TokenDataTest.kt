package dexagg.solana.dex.token.qa045

// QA acceptance tests for SOLANADEXA-45: Solana token data (architecture.md 6.2, SOLANADEXA-12 AC 6, 7, SOLANADEXA-13 AC 8).
// Written by QA from the criteria. They use only the public API of `solana-dex`: MintDecoder, MintData, TransferFee,
// TransferFeeConfig, MetaplexMetadata, TokenSymbol, TokenDecodeException, Pubkey, ProgramIds. Mints with fees are built
// here by QA, byte by byte, from the layout of architecture.md 6.2. The spec `solanadexa-45-token-data.spec.ts` copies
// this file into a clean clone of the commit under test and runs it there. Every test name starts with its scenario ID.

import dexagg.solana.dex.keys.ProgramIds
import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.token.MetaplexMetadata
import dexagg.solana.dex.token.MintDecoder
import dexagg.solana.dex.token.TokenDecodeException
import dexagg.solana.dex.token.TokenSymbol
import dexagg.solana.dex.token.TransferFee
import dexagg.solana.dex.token.TransferFeeConfig
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private val USDC = Pubkey.fromBase58("EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v")
private val PYUSD = Pubkey.fromBase58("2b1kV6DkPAnxd5ixfnxCpjxmKwqjjaYmCZfHsFu24GXo")
private val LP_MINT = Pubkey.fromBase58("Af6CcjXhaJd6tzTrPmPF6jWHGLP9ngAsZUHNez61QcLd")
private val SYSTEM = Pubkey.fromBase58("11111111111111111111111111111111")
private val U64_MAX = BigInteger("18446744073709551615")

private fun fixture(name: String): ByteArray {
    val text =
        checkNotNull(Qa045TokenDataTest::class.java.getResourceAsStream("/fixtures/$name.b64")) { "Missing fixture $name" }
            .bufferedReader()
            .readLines()
            .filterNot { it.startsWith("#") || it.isBlank() }
            .joinToString("")
    return Base64.getDecoder().decode(text)
}

private fun ByteArrayOutputStream.le(
    value: BigInteger,
    size: Int,
) {
    val big = value.toByteArray().reversedArray()
    for (i in 0 until size) write(if (i < big.size) big[i].toInt() and 0xFF else 0)
}

private fun ByteArrayOutputStream.text(value: String) {
    le(BigInteger.valueOf(value.toByteArray().size.toLong()), 4)
    write(value.toByteArray())
}

private fun fee(
    epoch: Long,
    max: BigInteger,
    bps: Int,
) = TransferFee(BigInteger.valueOf(epoch), max, bps)

private fun entry(
    out: ByteArrayOutputStream,
    type: Int,
    value: ByteArray,
) {
    out.le(BigInteger.valueOf(type.toLong()), 2)
    out.le(BigInteger.valueOf(value.size.toLong()), 2)
    out.write(value)
}

private fun feeValue(
    older: Triple<Long, BigInteger, Int>,
    newer: Triple<Long, BigInteger, Int>,
): ByteArray {
    val v = ByteArrayOutputStream()
    v.write(ByteArray(72))
    for (f in listOf(older, newer)) {
        v.le(BigInteger.valueOf(f.first), 8)
        v.le(f.second, 8)
        v.le(BigInteger.valueOf(f.third.toLong()), 2)
    }
    return v.toByteArray()
}

private fun metadataValue(
    name: String,
    symbol: String,
): ByteArray {
    val v = ByteArrayOutputStream()
    v.write(ByteArray(64))
    v.text(name)
    v.text(symbol)
    v.text("https://example.invalid/x.json")
    v.le(BigInteger.ZERO, 4)
    return v.toByteArray()
}

private fun token2022Mint(
    decimals: Int,
    extensions: ByteArrayOutputStream.() -> Unit,
): ByteArray {
    val out = ByteArrayOutputStream()
    val base = ByteArray(82)
    base[44] = decimals.toByte()
    base[45] = 1
    out.write(base)
    out.write(ByteArray(83)) // up to byte 165
    out.write(1) // account type: mint
    out.extensions()
    return out.toByteArray()
}

private fun assertDecodeError(block: () -> Unit) {
    assertFailsWith<TokenDecodeException> { block() }
}

class Qa045TokenDataTest {
    // ---- decoding of the real fixtures ----

    @Test
    fun `Q-045-1 USDC mint (SPL Token) gives 6 decimals, no fee, no Token-2022 symbol`() {
        val data = MintDecoder.decode(ProgramIds.SPL_TOKEN, fixture("usdc-mint"))
        assertEquals(6, data.decimals)
        assertNull(data.transferFee)
        assertNull(data.tokenMetadataSymbol)
    }

    @Test
    fun `Q-045-2 USDC Metaplex metadata gives the symbol USDC`() {
        val raw = MetaplexMetadata.decodeSymbol(ProgramIds.METAPLEX_TOKEN_METADATA, fixture("usdc-metadata"), USDC)
        assertEquals("USDC", TokenSymbol.resolve(null, raw))
        assertEquals("USDC", TokenSymbol.clean(raw))
    }

    @Test
    fun `Q-045-3 PYUSD mint (Token-2022) gives 6 decimals, its transfer fee config and symbol PYUSD`() {
        val data = MintDecoder.decode(ProgramIds.TOKEN_2022, fixture("pyusd-mint"))
        assertEquals(6, data.decimals)
        val config = assertNotNull(data.transferFee)
        assertEquals(BigInteger.valueOf(605), config.older.epoch)
        assertEquals(BigInteger.valueOf(605), config.newer.epoch)
        assertEquals(0, config.older.basisPoints)
        assertEquals(0, config.newer.basisPoints)
        assertEquals("PYUSD", TokenSymbol.resolve(data.tokenMetadataSymbol, null))
        assertEquals(BigInteger.ZERO, config.fee(BigInteger.valueOf(1_000_000), 700))
    }

    @Test
    fun `Q-045-4 mint with no metadata gets an empty symbol`() {
        val data = MintDecoder.decode(ProgramIds.SPL_TOKEN, fixture("no-metadata-mint"))
        assertEquals(9, data.decimals)
        assertNull(data.transferFee)
        assertNull(data.tokenMetadataSymbol)
        assertEquals("", TokenSymbol.resolve(data.tokenMetadataSymbol, null))
    }

    @Test
    fun `Q-045-5 Metaplex metadata address is the program address of the mint`() {
        assertEquals("5x38Kp4hvdomTCnCrAny4UtMUt5rQBdB6px2K1Ui45Wq", MetaplexMetadata.metadataAddress(USDC).toBase58())
        assertEquals("AnMNRfThtWkUjKZ4GXonG1fYVLaHFEvpcvLcJaXa2KiK", MetaplexMetadata.metadataAddress(LP_MINT).toBase58())
    }

    // ---- fee rule ----

    @Test
    fun `Q-045-6 fee with 0 basis points is 0`() {
        val config = TransferFeeConfig(fee(1, BigInteger.TEN, 0), fee(5, BigInteger.TEN, 0))
        assertEquals(BigInteger.ZERO, config.fee(BigInteger.valueOf(1_000_000), 1))
        assertEquals(BigInteger.ZERO, config.fee(U64_MAX, 9))
        assertEquals(BigInteger.ZERO, config.fee(BigInteger.ZERO, 9))
    }

    @Test
    fun `Q-045-7 fee rounds up`() {
        val config = TransferFeeConfig(fee(0, U64_MAX, 1), fee(0, U64_MAX, 1))
        assertEquals(BigInteger.ONE, config.fee(BigInteger.ONE, 1)) // 0.0001 rounds up to 1
        assertEquals(BigInteger.ONE, config.fee(BigInteger.valueOf(10_000), 1)) // exactly 1, no extra
        assertEquals(BigInteger.TWO, config.fee(BigInteger.valueOf(10_001), 1)) // 1.0001 rounds up to 2
        val fifty = TransferFeeConfig(fee(0, U64_MAX, 50), fee(0, U64_MAX, 50))
        assertEquals(BigInteger.valueOf(5), fifty.fee(BigInteger.valueOf(901), 1)) // 4.505 -> 5
        assertEquals(BigInteger.ZERO, fifty.fee(BigInteger.ZERO, 1))
    }

    @Test
    fun `Q-045-8 fee is capped at the maximum fee`() {
        val config = TransferFeeConfig(fee(0, BigInteger.valueOf(100), 100), fee(10, BigInteger.valueOf(30), 500))
        assertEquals(BigInteger.valueOf(100), config.fee(BigInteger.valueOf(1_000_000), 5)) // older: 10,000 -> 100
        assertEquals(BigInteger.valueOf(30), config.fee(BigInteger.valueOf(1_000_000), 10)) // newer: 50,000 -> 30
        assertEquals(BigInteger.valueOf(30), config.fee(U64_MAX, 11)) // no overflow at 64 bits
        assertEquals(BigInteger.valueOf(20), config.fee(BigInteger.valueOf(400), 10)) // below cap: 20
    }

    @Test
    fun `Q-045-9 older fee before the newer epoch, newer fee from the newer epoch on`() {
        val config = TransferFeeConfig(fee(0, U64_MAX, 100), fee(10, U64_MAX, 200))
        val amount = BigInteger.valueOf(1_000_000)
        assertEquals(BigInteger.valueOf(10_000), config.fee(amount, 0))
        assertEquals(BigInteger.valueOf(10_000), config.fee(amount, 9))
        assertEquals(BigInteger.valueOf(20_000), config.fee(amount, 10)) // exactly at the newer epoch
        assertEquals(BigInteger.valueOf(20_000), config.fee(amount, 11))
        assertEquals(BigInteger.valueOf(20_000), config.fee(amount, Long.MAX_VALUE))
    }

    @Test
    fun `Q-045-10 Token-2022 mint with a transfer fee decodes and the fee follows the epoch`() {
        val mint =
            token2022Mint(9) {
                entry(this, 1, feeValue(Triple(100L, BigInteger.valueOf(500), 25), Triple(200L, BigInteger.valueOf(900), 300)))
            }
        val data = MintDecoder.decode(ProgramIds.TOKEN_2022, mint)
        assertEquals(9, data.decimals)
        val config = assertNotNull(data.transferFee)
        assertEquals(fee(100, BigInteger.valueOf(500), 25), config.older)
        assertEquals(fee(200, BigInteger.valueOf(900), 300), config.newer)
        assertEquals(BigInteger.valueOf(251), config.fee(BigInteger.valueOf(100_001), 199)) // 25 bps: 250.0025 -> 251
        assertEquals(BigInteger.valueOf(900), config.fee(BigInteger.valueOf(100_001), 200)) // 3,000.03 -> cap 900
        assertEquals(BigInteger.valueOf(500), config.fee(BigInteger.valueOf(1_000_000), 150)) // 2,500 -> cap 500
    }

    @Test
    fun `Q-045-11 unknown extensions are skipped and TokenMetadata symbol is read after a fee extension`() {
        val mint =
            token2022Mint(6) {
                entry(this, 14, ByteArray(33)) // an extension QA does not care about
                entry(this, 1, feeValue(Triple(1L, BigInteger.TEN, 10), Triple(2L, BigInteger.TEN, 20)))
                entry(this, 19, metadataValue("Test Token", "TST\u0000\u0000 "))
            }
        val data = MintDecoder.decode(ProgramIds.TOKEN_2022, mint)
        assertEquals(6, data.decimals)
        assertEquals(fee(2, BigInteger.TEN, 20), assertNotNull(data.transferFee).newer)
        assertEquals("TST", TokenSymbol.resolve(data.tokenMetadataSymbol, "OTHER"))
    }

    // ---- symbol rule ----

    @Test
    fun `Q-045-12 symbol rule - first found wins, ends are trimmed, else empty`() {
        assertEquals("AAA", TokenSymbol.resolve("AAA", "BBB"))
        assertEquals("BBB", TokenSymbol.resolve(null, "BBB"))
        assertEquals("", TokenSymbol.resolve(null, null))
        assertEquals("AB", TokenSymbol.resolve("\u0000 AB \u0000\u0000", null))
        assertEquals("A B", TokenSymbol.resolve(null, "  A B\u0000"))
        assertEquals("", TokenSymbol.resolve(null, "\u0000\u0000  "))
        assertEquals("X\u0000Y", TokenSymbol.clean("X\u0000Y")) // only the ends
    }

    @Test
    fun `Q-045-13 Token-2022 TokenMetadata symbol is found with a NUL padded value`() {
        val mint = token2022Mint(6) { entry(this, 19, metadataValue("N", "ABC\u0000\u0000\u0000")) }
        val data = MintDecoder.decode(ProgramIds.TOKEN_2022, mint)
        assertEquals("ABC", TokenSymbol.resolve(data.tokenMetadataSymbol, null))
        assertNull(data.transferFee)
    }

    // ---- decode errors ----

    @Test
    fun `Q-045-14 mint with a wrong owner gives a decode error`() {
        for (owner in listOf(SYSTEM, ProgramIds.METAPLEX_TOKEN_METADATA, USDC)) {
            assertDecodeError { MintDecoder.decode(owner, fixture("usdc-mint")) }
            assertDecodeError { MintDecoder.decode(owner, fixture("pyusd-mint")) }
        }
    }

    @Test
    fun `Q-045-15 metadata with a wrong owner or for another mint gives a decode error`() {
        val data = fixture("usdc-metadata")
        assertDecodeError { MetaplexMetadata.decodeSymbol(SYSTEM, data, USDC) }
        assertDecodeError { MetaplexMetadata.decodeSymbol(ProgramIds.SPL_TOKEN, data, USDC) }
        assertDecodeError { MetaplexMetadata.decodeSymbol(ProgramIds.METAPLEX_TOKEN_METADATA, data, PYUSD) }
    }

    @Test
    fun `Q-045-16 cut mint data never crashes, and cut inside the fixed part or an extension is a decode error`() {
        for (name in listOf("usdc-mint", "pyusd-mint", "no-metadata-mint")) {
            val owner = if (name == "pyusd-mint") ProgramIds.TOKEN_2022 else ProgramIds.SPL_TOKEN
            val full = fixture(name)
            for (size in 0 until full.size) {
                val cut = full.copyOf(size)
                try {
                    MintDecoder.decode(owner, cut)
                    assertTrue(size > 165 || size == 82, "$name cut to $size bytes must not decode")
                } catch (e: TokenDecodeException) {
                    assertNotNull(e.message)
                }
            }
        }
        val fee = feeValue(Triple(1L, BigInteger.TEN, 10), Triple(2L, BigInteger.TEN, 20))
        val mint = token2022Mint(6) { entry(this, 1, fee) }
        // Sizes 166 to 169 leave no whole entry header (0 to 3 stray bytes): no criterion decides them (see the QA report).
        for (size in 170 until mint.size) {
            try {
                MintDecoder.decode(ProgramIds.TOKEN_2022, mint.copyOf(size))
                throw AssertionError("synthetic mint cut to $size of ${mint.size} bytes must not decode")
            } catch (e: TokenDecodeException) {
                assertNotNull(e.message)
            }
        }
        assertDecodeError { MintDecoder.decode(ProgramIds.TOKEN_2022, ByteArray(0)) }
    }

    @Test
    fun `Q-045-17 cut Metaplex data never crashes, and cut before the end of the symbol is a decode error`() {
        val full = fixture("usdc-metadata")
        val nameLength = full[65].toInt() and 0xFF
        val symbolEnd = 1 + 32 + 32 + 4 + nameLength + 4 + 10
        for (size in 0 until full.size) {
            val cut = full.copyOf(size)
            try {
                MetaplexMetadata.decodeSymbol(ProgramIds.METAPLEX_TOKEN_METADATA, cut, USDC)
                assertTrue(size >= symbolEnd, "cut to $size bytes must not decode")
            } catch (e: TokenDecodeException) {
                assertNotNull(e.message)
            }
        }
    }

    @Test
    fun `Q-045-18 wrong size mint gives a decode error`() {
        val spl = fixture("usdc-mint")
        assertDecodeError { MintDecoder.decode(ProgramIds.SPL_TOKEN, spl + ByteArray(1)) }
        assertDecodeError { MintDecoder.decode(ProgramIds.SPL_TOKEN, spl + ByteArray(100)) }
        assertDecodeError { MintDecoder.decode(ProgramIds.TOKEN_2022, spl + ByteArray(10)) }
    }

    @Test
    fun `Q-045-19 extension with a length longer than the data gives a decode error`() {
        val mint = token2022Mint(6) { entry(this, 1, ByteArray(10)) }
        val broken = mint.copyOf()
        broken[broken.size - 10 - 2] = 0xFF.toByte() // length low byte of the extension: far more than the data
        broken[broken.size - 10 - 1] = 0xFF.toByte()
        assertDecodeError { MintDecoder.decode(ProgramIds.TOKEN_2022, broken) }
    }

    @Test
    fun `Q-045-20 symbol length longer than the data gives a decode error`() {
        val value = metadataValue("N", "ABC")
        val bad = value.copyOf()
        // the symbol length field starts after 64 + 4 + 1 bytes
        bad[69] = 0xFF.toByte()
        bad[70] = 0xFF.toByte()
        bad[71] = 0xFF.toByte()
        bad[72] = 0x7F
        val mint = token2022Mint(6) { entry(this, 19, bad) }
        assertDecodeError { MintDecoder.decode(ProgramIds.TOKEN_2022, mint) }
    }

    @Test
    fun `Q-045-21 symbol that is not valid UTF-8 gives a decode error, not a crash`() {
        val value = metadataValue("N", "ABC")
        value[73] = 0xFF.toByte()
        value[74] = 0xFE.toByte()
        val mint = token2022Mint(6) { entry(this, 19, value) }
        assertDecodeError { MintDecoder.decode(ProgramIds.TOKEN_2022, mint) }
    }

    @Test
    fun `Q-045-22 the error message has no stack trace and names the problem`() {
        val e = assertFailsWith<TokenDecodeException> { MintDecoder.decode(SYSTEM, fixture("usdc-mint")) }
        val message = e.message ?: ""
        assertTrue(message.isNotBlank())
        assertTrue(!message.contains("\tat ") && !message.contains("Exception"), message)
    }
}
