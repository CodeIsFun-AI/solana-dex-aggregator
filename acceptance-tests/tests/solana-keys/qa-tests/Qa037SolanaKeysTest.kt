package dexagg.solana.dex.keys.qa037

// QA acceptance tests for SOLANADEXA-37: Solana keys, base58, program addresses, and chain rules
// (architecture.md 5.1, 6.1). Written by QA from the task's criteria. They use only the public API of
// `solana-dex` (Pubkey, Base58, findProgramAddress, ProgramIds, SolanaChainRules) and the core `ChainRules`.
// The spec `acceptance-tests/tests/solana-keys/solanadexa-37-solana-keys.spec.ts` copies this file into a
// clean clone of the commit under test and runs it there. Every test name starts with its scenario ID.
//
// Sources of the expected program addresses (PDAs):
// * QA computed every PDA below with its own small Python code (pure Python: SHA-256 from hashlib, and its
//   own Ed25519 point check by the curve formula), on 2026-11-02, with no Solana library and no network.
// * The USDC metadata address `5x38Kp4hvdomTCnCrAny4UtMUt5rQBdB6px2K1Ui45Wq` is the well-known Metaplex
//   metadata account of USDC on mainnet (seen in Solana explorers).
// * `helloWorld` with the System Program: the Solana documentation, "Program Derived Address" page
//   (`46GZzzetjCURsdFPb7rcnspbEMnCBXe9kpjrsZAkKb6X`, bump 254).
// The test does not call the network (technical-standards.md 8).

import dexagg.core.market.ChainRules
import dexagg.solana.dex.keys.Base58
import dexagg.solana.dex.keys.ProgramIds
import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.keys.SolanaChainRules
import dexagg.solana.dex.keys.findProgramAddress
import java.math.BigInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

private const val USDC_MINT = "EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v"
private const val WSOL_MINT = "So11111111111111111111111111111111111111112"
private const val SYSTEM_PROGRAM = "11111111111111111111111111111111"
private const val ATA_PROGRAM = "ATokenGPvbdGVxr1b2hvZbsiqW5xWH25efTNsLJA8knL"
private const val RAYDIUM_AMM_AUTHORITY = "5Q544fKrFoe6tsEbD7S8EmxGTJYAKtTVhAW5Q5pge4j1"
private const val ALPHABET = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"

/** QA's own base58 encoder (BigInteger), so the tests do not trust the product's encoder for inputs. */
private fun qaEncode(bytes: ByteArray): String {
    var number = BigInteger(1, bytes)
    val text = StringBuilder()
    val base = BigInteger.valueOf(58)
    while (number.signum() > 0) {
        val parts = number.divideAndRemainder(base)
        text.append(ALPHABET[parts[1].toInt()])
        number = parts[0]
    }
    val zeros = bytes.takeWhile { it == 0.toByte() }.size
    return "1".repeat(zeros) + text.reverse().toString()
}

/** QA's own base58 decoder. */
private fun qaDecode(text: String): ByteArray {
    var number = BigInteger.ZERO
    for (sign in text) number = number.multiply(BigInteger.valueOf(58)).add(BigInteger.valueOf(ALPHABET.indexOf(sign).toLong()))
    val body = if (number.signum() == 0) ByteArray(0) else number.toByteArray().dropWhile { it == 0.toByte() }.toByteArray()
    val zeros = text.takeWhile { it == '1' }.length
    return ByteArray(zeros) + body
}

private fun bytesOf(
    size: Int,
    leadingZeros: Int = 0,
): ByteArray = ByteArray(size) { index -> if (index < leadingZeros) 0 else (index * 37 + 11).toByte() }

private fun expectError(action: () -> Unit): Throwable {
    try {
        action()
    } catch (error: Throwable) {
        return error
    }
    fail("No error was thrown")
}

class Qa037SolanaKeysTest {
    private val rules = SolanaChainRules()

    // ---- SolanaChainRules ----

    @Test
    fun `Q-037-1 SOLANADEXA-12 AC 3 and AC 4 - the USDC mint looks like an address, the symbol USDC does not`() {
        assertTrue(rules.looksLikeAddress(USDC_MINT))
        assertFalse(rules.looksLikeAddress("USDC"))
        assertFalse(rules.looksLikeAddress("usdc"))
        assertFalse(rules.looksLikeAddress("SOL"))
    }

    @Test
    fun `Q-037-2 32-byte texts look like an address, also with leading 1 signs`() {
        for (text in listOf(WSOL_MINT, SYSTEM_PROGRAM, ATA_PROGRAM, "SysvarC1ock11111111111111111111111111111111")) {
            assertTrue(rules.looksLikeAddress(text), text)
        }
        for (zeros in listOf(0, 1, 2, 5)) {
            val text = qaEncode(bytesOf(32, zeros))
            assertTrue(rules.looksLikeAddress(text), "$zeros leading zero bytes: $text")
        }
    }

    @Test
    fun `Q-037-3 31-byte and 33-byte texts do not look like an address`() {
        for (size in listOf(31, 33)) {
            for (zeros in listOf(0, 1)) {
                val text = qaEncode(bytesOf(size, zeros))
                assertFalse(rules.looksLikeAddress(text), "$size bytes, $zeros leading zeros: $text")
            }
        }
        // One more and one less leading `1` sign than a valid key.
        assertFalse(rules.looksLikeAddress("1$USDC_MINT"))
        assertFalse(rules.looksLikeAddress(SYSTEM_PROGRAM.drop(1)))
        assertFalse(rules.looksLikeAddress(SYSTEM_PROGRAM + "1"))
    }

    @Test
    fun `Q-037-4 text with 0, O, I, or l does not look like an address`() {
        for (sign in listOf('0', 'O', 'I', 'l')) {
            for (position in listOf(0, 10, USDC_MINT.length - 1)) {
                val text = USDC_MINT.substring(0, position) + sign + USDC_MINT.substring(position + 1)
                assertFalse(rules.looksLikeAddress(text), text)
            }
        }
    }

    @Test
    fun `Q-037-5 empty text, blank text, and text with spaces do not look like an address`() {
        assertFalse(rules.looksLikeAddress(""))
        assertFalse(rules.looksLikeAddress(" "))
        assertFalse(rules.looksLikeAddress(" $USDC_MINT"))
        assertFalse(rules.looksLikeAddress("$USDC_MINT "))
        assertFalse(rules.looksLikeAddress("1".repeat(1000)))
        assertFalse(rules.looksLikeAddress("z".repeat(1000)))
    }

    @Test
    fun `Q-037-6 SOLANADEXA-13 AC 6 - chain solana and largest amount 18,446,744,073,709,551,615`() {
        val chainRules: ChainRules = rules
        assertEquals("solana", chainRules.chain)
        assertEquals(BigInteger("18446744073709551615"), chainRules.maxTokenAmount)
        assertEquals(BigInteger.TWO.pow(64).subtract(BigInteger.ONE), chainRules.maxTokenAmount)
    }

    // ---- Base58 and Pubkey ----

    @Test
    fun `Q-037-7 base58 round trip of known keys`() {
        val keys = listOf(USDC_MINT, WSOL_MINT, SYSTEM_PROGRAM, ATA_PROGRAM, "SysvarC1ock11111111111111111111111111111111")
        for (text in keys) {
            val key = Pubkey.fromBase58(text)
            assertEquals(text, key.toBase58())
            assertContentEquals(qaDecode(text), key.toBytes(), text)
            assertEquals(text, Base58.encode(qaDecode(text)))
            assertContentEquals(qaDecode(text), Base58.decodeOrNull(text), text)
        }
        assertContentEquals(ByteArray(32), Pubkey.fromBase58(SYSTEM_PROGRAM).toBytes())
    }

    @Test
    fun `Q-037-8 base58 round trip with leading zero bytes gives leading 1 signs`() {
        for (zeros in listOf(1, 2, 3, 31, 32)) {
            val bytes = bytesOf(32, zeros)
            val text = Pubkey.fromBytes(bytes).toBase58()
            assertEquals(qaEncode(bytes), text)
            assertTrue(text.startsWith("1".repeat(zeros)), text)
            assertFalse(text.startsWith("1".repeat(zeros + 1)), text)
            assertContentEquals(bytes, Pubkey.fromBase58(text).toBytes())
        }
        for (size in listOf(0, 1, 5, 64)) {
            for (zeros in listOf(0, 1, 2)) {
                if (zeros > size) continue
                val bytes = bytesOf(size, zeros)
                val text = Base58.encode(bytes)
                assertEquals(qaEncode(bytes), text)
                assertContentEquals(bytes, Base58.decodeOrNull(text), "size $size, zeros $zeros")
            }
        }
    }

    @Test
    fun `Q-037-9 base58 decode refuses signs outside the alphabet`() {
        for (text in listOf("0", "O", "I", "l", "abc+", "ab c", "é")) {
            assertNull(Base58.decodeOrNull(text), text)
        }
    }

    @Test
    fun `Q-037-10 pubkeys are equal by bytes`() {
        val fromText = Pubkey.fromBase58(USDC_MINT)
        val again = Pubkey.fromBase58(USDC_MINT)
        val fromBytes = Pubkey.fromBytes(qaDecode(USDC_MINT))
        assertEquals(fromText, again)
        assertEquals(fromText, fromBytes)
        assertEquals(fromText.hashCode(), fromBytes.hashCode())
        assertEquals(setOf(fromText), setOf(again, fromBytes))
        assertNotEquals(fromText, Pubkey.fromBase58(WSOL_MINT))
        // A change to the given or returned bytes does not change the key.
        val input = qaDecode(USDC_MINT)
        val key = Pubkey.fromBytes(input)
        input[0] = (input[0] + 1).toByte()
        key.toBytes()[1] = 0
        assertEquals(USDC_MINT, key.toBase58())
    }

    @Test
    fun `Q-037-11 bad text gives a clear error`() {
        val badTexts =
            listOf(
                "",
                "USDC",
                USDC_MINT.replaceFirst('E', '0'),
                USDC_MINT.dropLast(2),
                qaEncode(bytesOf(33)),
                qaEncode(bytesOf(31)),
                "1$USDC_MINT",
                "z".repeat(5000),
            )
        for (text in badTexts) {
            val error = expectError { Pubkey.fromBase58(text) }
            val message = error.message
            assertTrue(!message.isNullOrBlank(), "no message for '$text': $error")
            assertFalse(message.contains("\tat "), "stack trace in the message: $message")
            assertTrue(error !is NullPointerException && error !is IndexOutOfBoundsException, "not a clear error: $error")
            assertNull(Pubkey.fromBase58OrNull(text), text)
        }
    }

    @Test
    fun `Q-037-12 bytes that are not 32 long give a clear error`() {
        for (size in listOf(0, 31, 33)) {
            val error = expectError { Pubkey.fromBytes(ByteArray(size)) }
            assertTrue(!error.message.isNullOrBlank(), "no message for $size bytes: $error")
        }
    }

    @Test
    fun `Q-037-13 program address constants match the 6-1 table`() {
        assertEquals("TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA", ProgramIds.SPL_TOKEN.toBase58())
        assertEquals("TokenzQdBNbLqP5VEhdkAS6EPFLC1PHnBqCXEpPxuEb", ProgramIds.TOKEN_2022.toBase58())
        assertEquals("metaqbxxUerdq28cj1RbAWkYQm3ybzjb6a8bt518x1s", ProgramIds.METAPLEX_TOKEN_METADATA.toBase58())
        assertEquals("SysvarC1ock11111111111111111111111111111111", ProgramIds.CLOCK_SYSVAR.toBase58())
    }

    // ---- findProgramAddress ----

    @Test
    fun `Q-037-14 Metaplex metadata address and bump of the USDC mint`() {
        // Source: well-known USDC metadata account; QA's own Python computation gives the same, bump 255.
        val meta = ProgramIds.METAPLEX_TOKEN_METADATA
        val found =
            findProgramAddress(
                listOf("metadata".toByteArray(), meta.toBytes(), Pubkey.fromBase58(USDC_MINT).toBytes()),
                meta,
            )
        assertEquals("5x38Kp4hvdomTCnCrAny4UtMUt5rQBdB6px2K1Ui45Wq", found.address.toBase58())
        assertEquals(255, found.bump)
    }

    @Test
    fun `Q-037-15 Metaplex metadata address of wrapped SOL`() {
        // Source: QA's own Python computation (see the top of this file).
        val meta = ProgramIds.METAPLEX_TOKEN_METADATA
        val found =
            findProgramAddress(
                listOf("metadata".toByteArray(), meta.toBytes(), Pubkey.fromBase58(WSOL_MINT).toBytes()),
                meta,
            )
        assertEquals("6dM4TqWyWJsbx7obrdLcviBkTafD5E8av61zfU6jq57X", found.address.toBase58())
        assertEquals(255, found.bump)
    }

    @Test
    fun `Q-037-16 associated token account of the Raydium AMM authority for wrapped SOL`() {
        // Source: QA's own Python computation. Seeds: owner, SPL Token program, mint.
        val found =
            findProgramAddress(
                listOf(
                    Pubkey.fromBase58(RAYDIUM_AMM_AUTHORITY).toBytes(),
                    ProgramIds.SPL_TOKEN.toBytes(),
                    Pubkey.fromBase58(WSOL_MINT).toBytes(),
                ),
                Pubkey.fromBase58(ATA_PROGRAM),
            )
        assertEquals("qx84tiXFKS93Md34ENxNBNu33vPsEJ4BU1o7KYHm6pV", found.address.toBase58())
        assertEquals(255, found.bump)
    }

    @Test
    fun `Q-037-17 helloWorld PDA from the Solana docs takes bump 254`() {
        // Source: Solana documentation, "Program Derived Address" page; QA's Python gives the same.
        val found = findProgramAddress(listOf("helloWorld".toByteArray()), Pubkey.fromBase58(SYSTEM_PROGRAM))
        assertEquals("46GZzzetjCURsdFPb7rcnspbEMnCBXe9kpjrsZAkKb6X", found.address.toBase58())
        assertEquals(254, found.bump)
    }

    @Test
    fun `Q-037-18 address where bumps 255 and 254 are on the curve takes bump 253`() {
        // Source: QA's own Python computation. Seeds: owner USDC mint, Token-2022 program, mint USDC, with the
        // associated token account program. Bumps 255 and 254 give points on the curve.
        val usdc = Pubkey.fromBase58(USDC_MINT).toBytes()
        val found =
            findProgramAddress(
                listOf(usdc, ProgramIds.TOKEN_2022.toBytes(), usdc),
                Pubkey.fromBase58(ATA_PROGRAM),
            )
        assertEquals("5dvPs86JWghwZHpKbVzEFeaKRwFZF9ZyJidvb1r6GNuf", found.address.toBase58())
        assertEquals(253, found.bump)
    }

    @Test
    fun `Q-037-19 the same seeds and program always give the same address`() {
        val seeds = listOf("metadata".toByteArray(), ProgramIds.METAPLEX_TOKEN_METADATA.toBytes(), qaDecode(USDC_MINT))
        val first = findProgramAddress(seeds, ProgramIds.METAPLEX_TOKEN_METADATA)
        val second = findProgramAddress(seeds.map { it.copyOf() }, ProgramIds.METAPLEX_TOKEN_METADATA)
        assertEquals(first, second)
        assertEquals(first.address, second.address)
    }
}
