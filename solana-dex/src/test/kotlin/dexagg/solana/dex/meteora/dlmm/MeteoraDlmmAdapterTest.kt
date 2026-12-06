package dexagg.solana.dex.meteora.dlmm

import dexagg.solana.dex.keys.Network
import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.pool.SolanaAccount
import org.junit.jupiter.api.Test
import java.math.BigInteger
import java.util.Base64
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MeteoraDlmmAdapterTest {
    private val adapter = MeteoraDlmmAdapter(Network.MAINNET)
    private val owner = adapter.programId

    private val sol = "So11111111111111111111111111111111111111112"
    private val usdc = "EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v"

    /** A real pair with its live accounts: fixture prefix, pair address, and the expected live accounts. */
    private class Case(
        val prefix: String,
        val pair: String,
        val reserveX: String,
        val reserveY: String,
        val extension: String,
        /** Bin array index to address: the active one, then up, then down. */
        val arrays: List<Pair<Long, String>>,
    ) {
        fun expected(withArrays: Int = arrays.size) = listOf(reserveX, reserveY, extension) + arrays.take(withArrays).map { it.second }
    }

    private val pairA =
        Case(
            "sol-usdc-bs10",
            "BGm1tav58oGcsQJehL9WXBFXF7D27vZsKefj4xJKD5Y",
            "DwZz4S1Z1LBXomzmncQRVKCYhjCqSAMQ6RPKbUAadr7H",
            "4N22J4vW2juHocTntJNmXywSonYjkndCwahjZ2cYLDgb",
            "BzQsUBAbd21nrNDgc7D55EwnABC16uZJ41mgxxqYydHJ",
            listOf(
                -35L to "82YTu9oKBfNy7V6eWVNwa43zhJedDXF8wm8dSqsFCcrr",
                -34L to "5kxTWBcHFrrkpZd9VWCeJrPZsCrtBphPJFUGjeQDvW3V",
                -33L to "AppX7bm4hZ4o9QvNtuZFnbFyFtwBqWE1FYecDrrbP3C1",
                -32L to "A3SKQ8z881LAcgFJ1eWyGv8LGYKoEvkuPtguVkfvYU8T",
                -36L to "D6ervPBg2dK8U77vdj5ptpQx1Ti9MDLjkyTgxKFCH6pm",
                -37L to "9tQvQWsuFkd3AqqoEbkG3YF3aSG1Kt1rdPDrTCaxzuhn",
                -38L to "DKmQ4WQJm5Xkxwo9fcNmWknn18qUWyhLB5UDW4Vwmocv",
            ),
        )

    private val pairB =
        Case(
            "sol-usdc-bs4",
            "5rCf1DM8LjKTw4YqhnoLcngyZYeNnQqztScTogYHAS6",
            "EYj9xKw6ZszwpyNibHY7JD5o3QgTVrSdcBp1fMJhrR9o",
            "CoaxzEh8p5YyGLcj36Eo3cUThVJxeKCs7qvLAGDYwBcz",
            "DArpuuqJxNLRGQ8xq5ebZbobyjxSWWsPq8MqSZ2fUZLE",
            listOf(
                -86L to "8s5CEyAGMUkajowkTLKhJUvsQP12HWAPDKcjiy2acaDD",
                -85L to "ABox2k78YRLkTguhy8h8Hk7xkTxCzcgXXZSxKkxKyuCo",
                -84L to "GAn12mbdjPtG6PJV2z2sw7hm5wqTGvtkfHVeiCMub2bf",
                -83L to "2UN8LaNw8X9TLpTdrGxq3TQh8wKsTizY7XkQm3ouvZQD",
                -87L to "6obUVGjR1w7QBMHGtqopeRq1Q3K2SEL9sqd8Ux89La6S",
                -88L to "88CrJuawxX8QQETR5U8gMrjP6fftzUYwSYJyeXBXmU2g",
                -89L to "8CRkBdY5RkDRDBAZFKwRBpfe2JSWoPqM8jfr14KUXMpF",
            ),
        )

    /** A pair whose active bin array (645) and its neighbours are beyond the pair bitmap: only the extension names them. */
    private val pairC =
        Case(
            "extension-bs2",
            "HDhWhQCBrSh9xNWmNtsTi86eWj3yCoEiaRodjgNydo1b",
            "CJvLjLpEp7TcamsHU6QWQ96rfebsBjkDCMRZaazwkkTS",
            "3fSjMz2dmdMygF95gP1GYLN4ZZwqF61XcrpByPsUaVFy",
            "dKrpZY9BXTyo3iMTJWeRDFSm87EA229qpzT2482TBo4",
            listOf(
                645L to "Fqt5dpA4DZ4qLh1cUoXKxnEe22s6ybr8bxrVM6fpNZCf",
                646L to "39qNJixupp522h3cM85NnonwdqAUdqWi1RuxrRtBdxPd",
                647L to "E5wV9MA8Dupt71rkYRiwFuRy8JvBbNqazG8GRawkgbzF",
                648L to "9rtSnKFBTRLWytXpKZKS1X6Y4D48jeCBK1geHi58ENNL",
                644L to "2nX9agsFAsuZ5SzoqszDbgVvMCHxV2Srqtzj6t3SrVK4",
                643L to "UDeZ24N386iY58g4yRZ6unfvi8p1noNhj74W5WszTbL",
                642L to "EtnDDKMB5W8YMxqFTkWjYJDfrfAmcr1CLuwThn5dSiwp",
            ),
        )

    /** A real pair whose `collect_fee_mode` is 1, with an extension and the arrays around the active bin. */
    private val pairD =
        Case(
            "fee-mode-1-bs30",
            "8uwFMFCUDi61rgT1e6bUuDEfaUcN6roSoL7qHkp2NtHk",
            "56T9BSWZrJ9XJ7xYToa5MWiPw3qBAzsysCffFuSA8w5B",
            "83yXYwdnisVRUApS5UZ4yzzHsK6Pq5ZopcS2ZfjwTW1T",
            "8ZUZrWEpyNcYAtSKQkSycJzWjAzbr5fh7verpcoC98Da",
            listOf(
                -14L to "9UvjZ1BzURnzbGvvBYqQsnMb2EdQcbfS2R5WMagMWoQY",
                -13L to "78GQmhQjDbcLj6xbfKEDd2N57GaApTgEtuB9jUT11kme",
                -12L to "8NSpHQHMosKBXzRG8E7DZhUmSkUQP5h6cu2NjcH4sc7d",
                -11L to "9VjjBzMhDCW2EEox9NB3z16Amw6gp3YUaoZyrTv6rG5V",
                -15L to "B96jFvcEeqkEyczWHSe3r8HRoxyE1k5g9KdZxjPdp8Dq",
                -16L to "DdtnPnRdbe2KjMSQbDmx6NmsKXMeETMdR3Xp9Y6DnrMg",
                -17L to "EqpCJLksREHiPXr9QGJHL6bVMRzRCWz5eyr1ESGwvFm7",
            ),
        )

    private val cases = listOf(pairA, pairB, pairC, pairD)

    private fun key(text: String) = Pubkey.fromBase58(text)

    private fun lines(file: String): List<String> {
        val text =
            checkNotNull(javaClass.getResourceAsStream("/fixtures/meteora-dlmm-$file.b64")) { "Missing fixture $file" }
                .bufferedReader()
                .readLines()
        assertTrue(text.first().startsWith("# Source: Solana mainnet-beta") && "slot" in text.first())
        return text
    }

    /** The fixture files name their source and slot in a first comment line. */
    private fun account(file: String): SolanaAccount =
        SolanaAccount(owner, Base64.getDecoder().decode(lines(file).filterNot { it.startsWith("#") || it.isBlank() }.joinToString("")))

    /** The address named in the first comment line of the fixture. */
    private fun fixtureAddress(file: String): String =
        Regex("""([1-9A-HJ-NP-Za-km-z]{32,44}), owner""").find(lines(file).first())!!.groupValues[1]

    private fun pool(case: Case) = account("${case.prefix}-pair")

    private fun extension(case: Case) = account("${case.prefix}-extension")

    private fun arrayFile(
        case: Case,
        index: Long,
    ) = "${case.prefix}-binarray${if (index < 0) "m${-index}" else index.toString()}"

    private fun static(case: Case) = assertNotNull(adapter.decodePool(key(case.pair), pool(case)))

    private fun live(
        case: Case,
        last: Map<Pubkey, SolanaAccount?> = emptyMap(),
        a: MeteoraDlmmAdapter = adapter,
    ) = a.liveAccounts(static(case), pool(case), last).map { it.toString() }

    private fun lastWithExtension(case: Case) = mapOf(key(case.extension) to extension(case))

    // ---- decoding ----

    @Test
    fun `F-11 AC 1 LbPair of a real mainnet pair decodes to the expected values`() {
        val pair = assertNotNull(DlmmDecoder.pair(pool(pairA), owner))
        assertEquals(DlmmStaticParameters(10000, 30, 600, 5000, 40000, 350000, -43690, 43690, 1000, 0), pair.staticParameters)
        assertEquals(DlmmVariableParameters(10000, 0, -2390, 1793662263), pair.variableParameters)
        assertEquals(-2391, pair.activeId)
        assertEquals(10, pair.binStep)
        assertEquals(0, pair.status)
        assertEquals(0, pair.pairType)
        assertEquals(0, pair.activationType)
        assertEquals(BigInteger.ZERO, pair.activationPoint)
        assertEquals(0, pair.functionType)
        assertEquals(0, pair.collectFeeMode)
        assertEquals(listOf(DlmmPair.NO_REWARD_MINT, DlmmPair.NO_REWARD_MINT), pair.rewardMints)
        assertEquals(DlmmPairKind.LIMIT_ORDER, pair.kind)
        assertEquals(key(sol), pair.mintX)
        assertEquals(key(usdc), pair.mintY)
        assertEquals(key(pairA.reserveX), pair.reserveX)
        assertEquals(key(pairA.reserveY), pair.reserveY)
        val bitmap =
            BigInteger(
                "1c0000000000000018000fffffffc00000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000",
                16,
            )
        assertEquals(bitmap, pair.binArrayBitmap)
        assertTrue(pair.binArrayBitmap.testBit(-35 + 512))
    }

    @Test
    fun `F-11 AC 1 LbPair of a second real pair decodes`() {
        val pair = assertNotNull(DlmmDecoder.pair(pool(pairB), owner))
        assertEquals(DlmmStaticParameters(10000, 30, 600, 5000, 120000, 300000, -109192, 109192, 1000, 0), pair.staticParameters)
        assertEquals(DlmmVariableParameters(12500, 2500, -5976, 1793662368), pair.variableParameters)
        assertEquals(-5975, pair.activeId)
        assertEquals(4, pair.binStep)
        assertEquals(0, pair.status)
        assertEquals(key(sol), pair.mintX)
        assertEquals(key(usdc), pair.mintY)
        assertEquals(key(pairB.reserveY), pair.reserveY)
        assertTrue(pair.binArrayBitmap.testBit(-86 + 512))
        assertFalse(pair.binArrayBitmap.testBit(-120 + 512))
    }

    @Test
    fun `F-11 AC 1 LbPair with a pair type, an empty pair bitmap, and an old format timestamp decodes`() {
        val pair = assertNotNull(DlmmDecoder.pair(pool(pairC), owner))
        assertEquals(DlmmStaticParameters(15000, 10, 120, 5000, 500000, 250000, -175819, 175819, 1000, 0), pair.staticParameters)
        assertEquals(45164, pair.activeId)
        assertEquals(2, pair.binStep)
        assertEquals(3, pair.pairType)
        assertEquals(key("cbbtcf3aa214zXHbiAZQwf4122FBYbraNdFqgw4iMij"), pair.mintX)
        assertEquals(key(sol), pair.mintY)
        assertEquals(BigInteger.ZERO, pair.binArrayBitmap)
    }

    @Test
    fun `F-11 AC 1 LbPair of a fee mode 1 pair decodes`() {
        val pair = assertNotNull(DlmmDecoder.pair(pool(pairD), owner))
        assertEquals(-957, pair.activeId)
        assertEquals(30, pair.binStep)
        assertEquals(0, pair.status)
        assertEquals(2, pair.functionType)
        assertEquals(1, pair.collectFeeMode)
        assertEquals(DlmmPairKind.LIMIT_ORDER, pair.kind)
        assertEquals(key(pairD.reserveX), pair.reserveX)
        assertEquals(key(pairD.reserveY), pair.reserveY)
    }

    @Test
    fun `F-11 AC 1 the pair kind comes from bytes 35 and 36 and the reward mints`() {
        // A real mainnet pair with byte 35 = 0 and reward 0 mint set: a liquidity mining pair (architecture.md 6.5).
        val reward = assertNotNull(DlmmDecoder.pair(account("reward-pair"), owner))
        assertEquals(0, reward.functionType)
        assertEquals(0, reward.collectFeeMode)
        assertEquals(key("LFG1ezantSY2LPX8jRz2qa31pPEhpwN9msFDzZw4T9Q"), reward.rewardMints[0])
        assertEquals(DlmmPair.NO_REWARD_MINT, reward.rewardMints[1])
        assertEquals(DlmmPairKind.LIQUIDITY_MINING, reward.kind)
        // The three saved pairs have byte 35 = 0 and no reward mint: limit order pairs.
        for (case in cases) {
            assertEquals(DlmmPairKind.LIMIT_ORDER, assertNotNull(DlmmDecoder.pair(pool(case), owner)).kind, case.prefix)
        }
        // Byte 35 decides on its own too.
        assertEquals(DlmmPairKind.LIQUIDITY_MINING, changedPair(pairA) { it[DlmmLayout.PAIR_FUNCTION_TYPE] = 1 }.kind)
        assertEquals(DlmmPairKind.LIMIT_ORDER, changedPair(pairA) { it[DlmmLayout.PAIR_FUNCTION_TYPE] = 2 }.kind)
        assertNull(changedPair(pairA) { it[DlmmLayout.PAIR_FUNCTION_TYPE] = 3 }.kind)
    }

    private fun changedPair(
        case: Case,
        change: (ByteArray) -> Unit,
    ): DlmmPair {
        val data = pool(case).data.copyOf()
        change(data)
        return assertNotNull(DlmmDecoder.pair(SolanaAccount(owner, data), owner))
    }

    @Test
    fun `F-11 AC 1 BinArrayBitmapExtension of a real pair decodes to the expected bits`() {
        val extension = assertNotNull(DlmmDecoder.bitmapExtension(extension(pairC), owner))
        assertEquals(key(pairC.pair), extension.lbPair)
        val expected =
            BigInteger.ONE
                .shiftLeft(12)
                .subtract(BigInteger.ONE)
                .shiftLeft(116)
                .or(BigInteger.valueOf(0xffff).shiftLeft(128))
        assertEquals(expected, extension.positive[0])
        assertTrue(extension.positive.drop(1).all { it == BigInteger.ZERO })
        assertTrue(extension.negative.all { it == BigInteger.ZERO })
        assertEquals(12, extension.positive.size)
        assertEquals(12, extension.negative.size)
        val ofA = assertNotNull(DlmmDecoder.bitmapExtension(extension(pairA), owner))
        assertEquals(key(pairA.pair), ofA.lbPair)
    }

    @Test
    fun `F-11 AC 1 BinArray of a real pair decodes amounts and prices`() {
        val array = assertNotNull(DlmmDecoder.binArray(account(arrayFile(pairA, -35)), owner))
        assertEquals(-35L, array.index)
        assertEquals(-2450L, array.startBinId)
        assertEquals(key(pairA.pair), array.lbPair)
        assertEquals(70, array.bins.size)
        // Bin 59 of the array is the active bin -2391: it holds both tokens.
        assertEquals(BigInteger("28241222"), array.bins[59].amountX)
        assertEquals(BigInteger("14062110044"), array.bins[59].amountY)
        assertEquals(BigInteger("1690598461602475298"), array.bins[59].price)
        // Below the active bin there is only token Y, above it only token X.
        assertEquals(BigInteger.ZERO, array.bins[58].amountX)
        assertEquals(BigInteger("13110182588"), array.bins[58].amountY)
        assertEquals(BigInteger("154433513342"), array.bins[60].amountX)
        assertEquals(BigInteger.ZERO, array.bins[60].amountY)
        assertEquals(BigInteger("1692289060064077773"), array.bins[60].price)
    }

    @Test
    fun `F-11 AC 1 every bin array fixture decodes with its pair and index`() {
        for (case in cases) {
            for ((index, address) in case.arrays) {
                val array = assertNotNull(DlmmDecoder.binArray(account(arrayFile(case, index)), owner), arrayFile(case, index))
                assertEquals(index, array.index)
                assertEquals(key(case.pair), array.lbPair)
                assertEquals(address, fixtureAddress(arrayFile(case, index)))
            }
        }
    }

    // ---- addresses ----

    @Test
    fun `bin array and extension addresses of real pairs equal the addresses on chain`() {
        for (case in cases) {
            val pair = key(case.pair)
            assertEquals(case.extension, DlmmBinArrays.bitmapExtensionAddress(pair, owner).toString())
            assertEquals(case.extension, fixtureAddress("${case.prefix}-extension"))
            for ((index, address) in case.arrays) {
                assertEquals(address, DlmmBinArrays.binArrayAddress(pair, index, owner).toString(), "index $index")
            }
        }
    }

    @Test
    fun `bin array index of a bin id rounds down`() {
        assertEquals(0L, DlmmBinArrays.indexOfBin(0))
        assertEquals(0L, DlmmBinArrays.indexOfBin(69))
        assertEquals(1L, DlmmBinArrays.indexOfBin(70))
        assertEquals(-1L, DlmmBinArrays.indexOfBin(-1))
        assertEquals(-1L, DlmmBinArrays.indexOfBin(-70))
        assertEquals(-2L, DlmmBinArrays.indexOfBin(-71))
        assertEquals(-35L, DlmmBinArrays.indexOfBin(-2391))
        assertEquals(645L, DlmmBinArrays.indexOfBin(45164))
    }

    // ---- bitmaps ----

    @Test
    fun `bitmap search reads the pair bitmap and the extension at their borders`() {
        fun row(vararg bits: Int) = bits.fold(BigInteger.ZERO) { acc, bit -> acc.setBit(bit) }
        val zeros = List(12) { BigInteger.ZERO }
        val extension =
            DlmmBitmapExtension(
                key(pairA.pair),
                positive = listOf(row(0, 511)) + listOf(row(5)) + zeros.drop(2),
                negative = listOf(row(0, 511)) + listOf(row(7)) + zeros.drop(2),
            )
        val pairBitmap = row(0, 1023)
        val has = { index: Long -> DlmmBinArrays.hasLiquidity(index, pairBitmap, extension) }
        // The pair bitmap covers -512 to 511.
        assertTrue(has(-512))
        assertTrue(has(511))
        assertFalse(has(0))
        // The positive extension starts at 512; row 1 starts at 1024.
        assertTrue(has(512))
        assertTrue(has(1023))
        assertFalse(has(513))
        assertTrue(has(1024 + 5))
        // The negative extension starts at -513 and goes down; row 1 starts at -1025.
        assertTrue(has(-513))
        assertTrue(has(-1024))
        assertFalse(has(-514))
        assertTrue(has(-1025 - 7))
        // Beyond the extension, and without an extension, there is no known liquidity.
        assertFalse(has(6656))
        assertFalse(has(-6657))
        assertFalse(DlmmBinArrays.hasLiquidity(512, pairBitmap, null))
        assertFalse(DlmmBinArrays.hasLiquidity(-513, pairBitmap, null))
        assertTrue(DlmmBinArrays.hasLiquidity(511, pairBitmap, null))
        // The last bits of the last rows.
        val last = DlmmBitmapExtension(key(pairA.pair), List(12) { row(511) }, List(12) { row(511) })
        assertTrue(DlmmBinArrays.hasLiquidity(6655, BigInteger.ZERO, last))
        assertTrue(DlmmBinArrays.hasLiquidity(-6656, BigInteger.ZERO, last))
    }

    @Test
    fun `next bin arrays come nearest first, skip empty ones, and stop at the limit`() {
        val bitmap = listOf(-3, -1, 2, 4, 9).fold(BigInteger.ZERO) { acc, index -> acc.setBit(index + 512) }
        assertEquals(listOf(2L, 4L, 9L), DlmmBinArrays.nextWithLiquidity(0, true, 3, bitmap, null))
        assertEquals(listOf(4L), DlmmBinArrays.nextWithLiquidity(2, true, 1, bitmap, null))
        assertEquals(listOf(-1L, -3L), DlmmBinArrays.nextWithLiquidity(0, false, 3, bitmap, null))
        assertEquals(emptyList(), DlmmBinArrays.nextWithLiquidity(9, true, 3, bitmap, null))
        assertEquals(emptyList(), DlmmBinArrays.nextWithLiquidity(0, true, 0, bitmap, null))
    }

    // ---- live accounts ----

    @Test
    fun `liveAccounts gives exactly the expected addresses with the extension in lastAccounts`() {
        for (case in cases) {
            assertEquals(case.expected(), live(case, lastWithExtension(case)), case.prefix)
        }
    }

    @Test
    fun `liveAccounts without an extension in lastAccounts names the arrays of the pair bitmap`() {
        // The arrays of pairs A and B are inside -512 to 511, so the extension changes nothing.
        assertEquals(pairA.expected(), live(pairA))
        assertEquals(pairB.expected(), live(pairB))
        // Pair C is beyond the pair bitmap: without the extension only the active array is named.
        assertEquals(pairC.expected(1), live(pairC))
        assertEquals(pairC.expected(1), live(pairC, mapOf(key(pairC.extension) to null)))
    }

    @Test
    fun `liveAccounts ignores an extension of another pair and one that is not an extension`() {
        val other = mapOf(key(pairC.extension) to extension(pairA))
        assertEquals(pairC.expected(1), live(pairC, other))
        val notExtension = mapOf(key(pairC.extension) to pool(pairC))
        assertEquals(pairC.expected(1), live(pairC, notExtension))
    }

    @Test
    fun `liveAccounts names fewer arrays when the constructor value is smaller`() {
        val one = MeteoraDlmmAdapter(Network.MAINNET, 1)
        // Order: active, one up, one down.
        val expected = pairA.expected().take(3) + listOf(pairA.arrays[0].second, pairA.arrays[1].second, pairA.arrays[4].second)
        assertEquals(expected, live(pairA, lastWithExtension(pairA), one))
        assertEquals(pairA.expected().take(4), live(pairA, emptyMap(), MeteoraDlmmAdapter(Network.MAINNET, 0)))
        assertEquals(3, MeteoraDlmmAdapter.DEFAULT_NEXT_BIN_ARRAYS)
    }

    @Test
    fun `liveAccounts never throws for a cut pool account`() {
        val fixed = pairA.expected().take(3)
        val static = static(pairA)
        assertEquals(fixed, adapter.liveAccounts(static, SolanaAccount(owner, ByteArray(10)), emptyMap()).map { it.toString() })
        assertEquals(fixed, adapter.liveAccounts(static, SolanaAccount(key(sol), pool(pairA).data), emptyMap()).map { it.toString() })
    }

    // ---- pool keys ----

    @Test
    fun `decodePool gives the mints and the reserves as A and B`() {
        val static = static(pairC)
        assertEquals(key(pairC.pair), static.address)
        assertEquals(key("cbbtcf3aa214zXHbiAZQwf4122FBYbraNdFqgw4iMij"), static.mintA)
        assertEquals(key(sol), static.mintB)
        assertEquals(key(pairC.reserveX), static.vaultA)
        assertEquals(key(pairC.reserveY), static.vaultB)
        assertEquals(2, (static as MeteoraDlmmStatic).binStep)
        assertEquals("Meteora DLMM", adapter.dexName)
        assertEquals(key("LBUZKhRxPF3XUpBCjp4YzTKgLccjZhTSDM9YuVaPwxo"), adapter.programId)
    }

    @Test
    fun `decodeKeys on the discovery slice gives the same keys as decodePool`() {
        val discovery = adapter.discovery
        assertEquals(904, discovery.dataSize)
        assertEquals(8, discovery.typeTag!!.size)
        for (case in cases) {
            val data = pool(case).data
            val slice = data.copyOfRange(discovery.sliceOffset, discovery.sliceOffset + discovery.sliceLength)
            val keys = assertNotNull(adapter.decodeKeys(key(case.pair), slice))
            val static = static(case)
            assertEquals(static.mintA, keys.mintA)
            assertEquals(static.mintB, keys.mintB)
            assertEquals(static.vaultA, keys.vaultA)
            assertEquals(static.vaultB, keys.vaultB)
            assertEquals("Meteora DLMM", keys.dex)
            assertTrue(data.copyOfRange(0, 8).contentEquals(discovery.typeTag))
        }
        assertNull(adapter.decodeKeys(key(pairA.pair), ByteArray(discovery.sliceLength - 1)))
    }

    // ---- bad data ----

    @Test
    fun `wrong owner, cut data, and other account types give null and never throw`() {
        val pair = pool(pairA)
        val array = account(arrayFile(pairA, -35))
        val other = key(usdc)
        assertNull(adapter.decodePool(key(pairA.pair), SolanaAccount(other, pair.data)))
        assertNull(DlmmDecoder.pair(SolanaAccount(other, pair.data), owner))
        assertNull(DlmmDecoder.bitmapExtension(SolanaAccount(other, extension(pairA).data), owner))
        assertNull(DlmmDecoder.binArray(SolanaAccount(other, array.data), owner))
        for (size in listOf(0, 7, 8, 100, 903)) {
            assertNull(adapter.decodePool(key(pairA.pair), SolanaAccount(owner, pair.data.copyOf(size))), "pair size $size")
        }
        assertNull(adapter.decodePool(key(pairA.pair), SolanaAccount(owner, pair.data.copyOf(905))))
        assertNull(DlmmDecoder.bitmapExtension(SolanaAccount(owner, extension(pairA).data.copyOf(1575)), owner))
        assertNull(DlmmDecoder.binArray(SolanaAccount(owner, array.data.copyOf(10135)), owner))
        assertNull(DlmmDecoder.binArray(SolanaAccount(owner, array.data.copyOf(0)), owner))
        // The right size with the type tag of another account type.
        assertNull(DlmmDecoder.pair(SolanaAccount(owner, ByteArray(904)), owner))
        assertNull(DlmmDecoder.binArray(SolanaAccount(owner, ByteArray(10136)), owner))
        assertNull(DlmmDecoder.bitmapExtension(SolanaAccount(owner, ByteArray(1576)), owner))
        assertNull(DlmmDecoder.pair(extension(pairA), owner))
        assertNull(DlmmDecoder.binArray(pair, owner))
        assertNull(DlmmDecoder.bitmapExtension(array, owner))
        // A broken tag byte.
        val broken = pair.data.copyOf().also { it[3] = (it[3] + 1).toByte() }
        assertNull(adapter.decodePool(key(pairA.pair), SolanaAccount(owner, broken)))
    }
}
