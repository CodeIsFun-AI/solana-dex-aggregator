package dexagg.solana.dex.token.qa079

// QA acceptance tests for SOLANADEXA-79: the end of the Token-2022 extension list (architecture.md 6.2,
// SOLANADEXA-13 AC 8 fee side). Written by QA from the criteria. They use only the public API of `solana-dex`:
// MintDecoder, MintData, TransferFee, TransferFeeConfig, TokenDecodeException, ProgramIds. The mints are built here,
// byte by byte, from the layout of architecture.md 6.2, except the real PYUSD mint used for the product criterion.
// The spec `solanadexa-79-extension-tail.spec.ts` copies this file into a clean clone of the commit under test and
// runs it there. Every test name starts with its scenario ID.

import dexagg.solana.dex.keys.ProgramIds
import dexagg.solana.dex.token.MintData
import dexagg.solana.dex.token.MintDecoder
import dexagg.solana.dex.token.TokenDecodeException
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

private val TOKEN_2022 = ProgramIds.TOKEN_2022
private val SPL_TOKEN = ProgramIds.SPL_TOKEN

private fun fixture(name: String): ByteArray {
    val text =
        checkNotNull(Qa079ExtensionTailTest::class.java.getResourceAsStream("/fixtures/$name.b64")) { "Missing fixture $name" }
            .bufferedReader()
            .readLines()
            .filterNot { it.startsWith("#") || it.isBlank() }
            .joinToString("")
    return Base64.getDecoder().decode(text)
}

private fun le16(value: Int): ByteArray =
    byteArrayOf((value and 0xFF).toByte(), ((value shr 8) and 0xFF).toByte())

private fun le32(value: Int): ByteArray = le16(value) + le16(value shr 16)

private fun le64(value: Long): ByteArray = ByteArray(8) { index -> ((value shr (8 * index)) and 0xFF).toByte() }

/** A Token-2022 mint account: the 82-byte base, zeros up to byte 165, the account type byte 1, then [tail]. */
private fun mint2022(
    decimals: Int = 9,
    tail: ByteArray = ByteArray(0),
): ByteArray {
    val out = ByteArrayOutputStream()
    val base = ByteArray(82)
    base[44] = decimals.toByte()
    base[45] = 1
    out.write(base)
    out.write(ByteArray(83)) // bytes 82 to 164
    out.write(1) // byte 165: account type, mint
    out.write(tail)
    return out.toByteArray()
}

/** One extension entry: type (u16), length (u16), value. */
private fun entry(
    type: Int,
    value: ByteArray,
): ByteArray = le16(type) + le16(value.size) + value

/** A `TransferFeeConfig` value (type 1): 72 bytes of authorities and withheld amount, then the older and newer fee. */
private fun feeValue(
    olderEpoch: Long,
    olderMax: Long,
    olderBps: Int,
    newerEpoch: Long,
    newerMax: Long,
    newerBps: Int,
): ByteArray {
    val out = ByteArrayOutputStream()
    out.write(ByteArray(72))
    for ((epoch, max, bps) in listOf(Triple(olderEpoch, olderMax, olderBps), Triple(newerEpoch, newerMax, newerBps))) {
        out.write(le64(epoch))
        out.write(le64(max))
        out.write(le16(bps))
    }
    return out.toByteArray()
}

private fun text(value: String): ByteArray {
    val bytes = value.toByteArray()
    return le32(bytes.size) + bytes
}

/** A `TokenMetadata` value (type 19): 64 zero bytes, then name, symbol, and URI, then extra bytes. */
private fun metadataValue(
    name: String,
    symbol: String,
): ByteArray = ByteArray(64) + text(name) + text(symbol) + text("https://example.invalid/x.json") + le32(0)

private fun assertDecodeError(block: () -> Unit) {
    assertFailsWith<TokenDecodeException> { block() }
}

class Qa079ExtensionTailTest {
    private val feeBytes = feeValue(100, 500, 25, 200, 900, 300)
    private val feeConfig =
        TransferFeeConfig(
            TransferFee(BigInteger.valueOf(100), BigInteger.valueOf(500), 25),
            TransferFee(BigInteger.valueOf(200), BigInteger.valueOf(900), 300),
        )

    @Test
    fun `Q-079-1 SOLANADEXA-13 AC 8 a cut TransferFeeConfig header gives a decode error, never no fee`() {
        // The type is complete, the length is cut: 168 and 169 bytes.
        assertDecodeError { MintDecoder.decode(TOKEN_2022, mint2022(tail = le16(1))) }
        assertDecodeError { MintDecoder.decode(TOKEN_2022, mint2022(tail = le16(1) + byteArrayOf(0x6C))) }
        // The header is complete, the value is cut at every length before its end.
        for (cut in 0 until feeBytes.size) {
            val mint = mint2022(tail = le16(1) + le16(feeBytes.size) + feeBytes.copyOf(cut))
            val error = assertFailsWith<TokenDecodeException>("fee value cut to $cut bytes must not decode") {
                MintDecoder.decode(TOKEN_2022, mint)
            }
            assertNotNull(error.message)
        }
        // The real PYUSD mint: its TransferFeeConfig entry starts at byte 238 and its 108-byte value ends at byte 350.
        // A cut at 238 or 239 leaves 0 or 1 tail byte, which the rule reads as the end of the list (padding), so the
        // whole entry is absent there, not cut. From the complete type bytes on (240), up to the end of the value, a
        // cut must be a decode error.
        val pyusd = fixture("pyusd-mint")
        // A cut at 238 ends at an entry boundary, and at 239 one byte is left: both are the end of the list.
        assertEquals(MintData(6, null, null), MintDecoder.decode(TOKEN_2022, pyusd.copyOf(238)))
        assertEquals(MintData(6, null, null), MintDecoder.decode(TOKEN_2022, pyusd.copyOf(239)))
        for (size in 240 until 350) {
            val error = assertFailsWith<TokenDecodeException>("PYUSD cut to $size bytes must not decode") {
                MintDecoder.decode(TOKEN_2022, pyusd.copyOf(size))
            }
            assertNotNull(error.message)
        }
        // With the whole value, the fee is read: this is what a cut must never look like.
        assertNotNull(MintDecoder.decode(TOKEN_2022, pyusd.copyOf(350)).transferFee)
    }

    @Test
    fun `Q-079-2 167 bytes with one tail byte of any value decode with no fee and no symbol`() {
        for (value in listOf(0x00, 0x01, 0x03, 0x13, 0x7F, 0x80, 0xFF)) {
            val data = MintDecoder.decode(TOKEN_2022, mint2022(decimals = 6, tail = byteArrayOf(value.toByte())))
            assertEquals(MintData(6, null, null), data, "tail byte $value")
        }
        // A real mint cut to 167 bytes: its first type byte (3) becomes the single padding byte.
        assertEquals(MintData(6, null, null), MintDecoder.decode(TOKEN_2022, fixture("pyusd-mint").copyOf(167)))
    }

    @Test
    fun `Q-079-3 168 and 169 bytes with tail type 0 decode with no fee and no symbol`() {
        val tails =
            listOf(
                byteArrayOf(0x00, 0x00), // 168 bytes
                byteArrayOf(0x00, 0x00, 0x00), // 169 bytes
                byteArrayOf(0x00, 0x00, 0xFF.toByte()), // 169 bytes, any byte after type 0
            )
        for (tail in tails) {
            assertEquals(MintData(9, null, null), MintDecoder.decode(TOKEN_2022, mint2022(9, tail)))
        }
    }

    @Test
    fun `Q-079-4 168 and 169 bytes with a tail type other than 0 give a decode error`() {
        for (type in listOf(1, 19, 0x0102, 0xFFFF)) {
            for (extra in 0..1) { // 2 bytes = 168, 3 bytes = 169
                val mint = mint2022(9, le16(type) + ByteArray(extra))
                val error = assertFailsWith<TokenDecodeException>("type $type with ${2 + extra} tail bytes must not decode") {
                    MintDecoder.decode(TOKEN_2022, mint)
                }
                assertNotNull(error.message)
            }
        }
    }

    @Test
    fun `Q-079-5 a valid list followed by type 0 padding decodes the entries before it`() {
        val list = entry(1, feeBytes) + entry(19, metadataValue("Test Token", "TST"))
        val tails =
            listOf(
                list + byteArrayOf(0x00, 0x00),
                list + byteArrayOf(0x00, 0x00, 0x00, 0x00),
                list + byteArrayOf(0x00, 0x00, 0x05, 0x00, 0xFF.toByte(), 0x01),
                list + byteArrayOf(0x00, 0x00, 0x6C, 0x00), // bytes that would look like a cut entry if they were read
            )
        for (tail in tails) {
            val data = MintDecoder.decode(TOKEN_2022, mint2022(6, tail))
            assertEquals(6, data.decimals)
            assertEquals(feeConfig, data.transferFee)
            assertEquals("TST", data.tokenMetadataSymbol)
        }
    }

    @Test
    fun `Q-079-6 a valid list followed by 1 to 3 bytes from a non-zero type - 1 byte decodes, 2 and 3 error`() {
        val list = entry(1, feeBytes)
        // 1 stray byte is padding, whatever its value: the entries before it are read.
        for (value in listOf(0x01, 0x13, 0xFF)) {
            val data = MintDecoder.decode(TOKEN_2022, mint2022(6, list + byteArrayOf(value.toByte())))
            assertEquals(feeConfig, data.transferFee, "stray byte $value")
        }
        // 2 and 3 bytes: the type is read and has no room for its length.
        val badTails =
            listOf(
                le16(1),
                le16(1) + byteArrayOf(0x00),
                le16(19),
                le16(19) + byteArrayOf(0xFF.toByte()),
                le16(0xFFFF),
                le16(0xFFFF) + byteArrayOf(0x00),
            )
        for (tail in badTails) {
            assertDecodeError { MintDecoder.decode(TOKEN_2022, mint2022(6, list + tail)) }
        }
    }

    @Test
    fun `Q-079-7 sizes 82 and 166 decode, sizes 83 to 165 give a decode error`() {
        val base82 = ByteArray(82).also { it[44] = 6; it[45] = 1 }
        assertEquals(MintData(6, null, null), MintDecoder.decode(SPL_TOKEN, base82))
        assertEquals(MintData(6, null, null), MintDecoder.decode(TOKEN_2022, base82))
        assertEquals(MintData(9, null, null), MintDecoder.decode(TOKEN_2022, mint2022(9)))
        for (size in 83..165) {
            val data = ByteArray(size).also { it[44] = 6; it[45] = 1 }
            assertDecodeError { MintDecoder.decode(TOKEN_2022, data) }
        }
    }

    @Test
    fun `Q-079-8 an extension length longer than the bytes left gives a decode error`() {
        for (declared in listOf(109, 200, 0xFFFF)) {
            val mint = mint2022(9, le16(1) + le16(declared) + feeBytes)
            assertDecodeError { MintDecoder.decode(TOKEN_2022, mint) }
        }
        val valid = entry(1, feeBytes)
        for (declared in listOf(109, 0xFFFF)) {
            val mint = mint2022(9, valid + le16(19) + le16(declared) + ByteArray(3))
            assertDecodeError { MintDecoder.decode(TOKEN_2022, mint) }
        }
    }

    @Test
    fun `Q-079-9 every cut and every stray tail gives MintData or a TokenDecodeException, never a crash`() {
        val full = mint2022(6, entry(1, feeBytes) + entry(19, metadataValue("N", "ABC")) + byteArrayOf(0x00, 0x00))
        for (size in 0..full.size) {
            try {
                MintDecoder.decode(TOKEN_2022, full.copyOf(size))
            } catch (e: TokenDecodeException) {
                assertNotNull(e.message)
            } catch (e: Throwable) {
                throw AssertionError("$size bytes of ${full.size} gave ${e::class.simpleName}: ${e.message}", e)
            }
        }
        for (tailSize in 0..6) {
            for (first in listOf(0x00, 0x01, 0x13, 0xFF)) {
                val tail = ByteArray(tailSize).also { if (it.isNotEmpty()) it[0] = first.toByte() }
                try {
                    MintDecoder.decode(TOKEN_2022, mint2022(6, tail))
                } catch (e: TokenDecodeException) {
                    assertNotNull(e.message)
                } catch (e: Throwable) {
                    throw AssertionError("tail $tailSize starting with $first gave ${e::class.simpleName}: ${e.message}", e)
                }
            }
        }
    }

    @Test
    fun `Q-079-10 a list that ends exactly at the end of the data decodes all its entries`() {
        val tails =
            listOf(
                entry(1, feeBytes),
                entry(1, feeBytes) + entry(19, metadataValue("N", "TST")),
            )
        for (tail in tails) {
            val data = MintDecoder.decode(TOKEN_2022, mint2022(6, tail))
            assertEquals(6, data.decimals)
            assertEquals(feeConfig, data.transferFee)
        }
        val withMetadata = MintDecoder.decode(TOKEN_2022, mint2022(6, tails[1]))
        assertEquals("TST", withMetadata.tokenMetadataSymbol)
        assertNull(MintDecoder.decode(TOKEN_2022, mint2022(6, tails[0])).tokenMetadataSymbol)
    }
}
