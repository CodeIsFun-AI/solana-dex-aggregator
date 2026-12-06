package dexagg.solana.dex.raydium.clmm

import dexagg.solana.dex.keys.Network
import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.pool.BuildContext
import dexagg.solana.dex.pool.BuildResult
import dexagg.solana.dex.pool.SolanaAccount
import dexagg.solana.dex.token.MintData
import org.junit.jupiter.api.Test
import java.math.BigInteger
import java.time.Instant
import java.util.Base64
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RaydiumClmmAdapterTest {
    private val adapter = RaydiumClmmAdapter(Network.MAINNET)
    private val owner = adapter.programId

    private class Fixture(
        val name: String,
        val address: String,
        val expectedLive: List<String>,
        val tickArrayStarts: List<Long>,
    )

    private val ts1 =
        Fixture(
            "sol-usdc-ts1",
            "8sLbNZoA1cfnvMJLPfp98ZLAnFSYCFApfJKMbiXNLwxj",
            listOf(
                "6P4tvbzRY6Bh3MiWDHuLqyHywovsRwRpfskPvyeSoHsz",
                "6mK4Pxs6GhwnessH7CvPivqDYauiHZmAdbEFDpXFk9zt",
                "9iFER3bpjf1PTTCQCfTRu17EJgvsxo9pVyA9QWwEuX4x",
                "DoPuiZfJu7sypqwR4eiU7C5TMcmmiFoU4HaF5SoD8mRy",
                "7kNANJGNzv29Y4FJvG6FnqFBGnAGh59Aha6CAQ4k1PPe",
                "D99RojFa2CsJu3Re7zsKmwHD7etz71eFMZaJmb5xKdic",
                "44m5ub3WcELuEGuBpRaDMjMEr3o5FAouc7Qx9NZ6zFGq",
                "C1km2c5VWK3uMKX1MXLT8YqD9mGNjt972fn5SmtqQVUx",
                "C5iqRHWNb61nd5on5HeGZUwkqdi8csQ9o7swSTfVNdDL",
                "2pnhV8MxFaVqXifACiWpr2Vck1Cyty1c3BQMmoktPW6p",
                "BATxzQ9Gn1tjVHBysnPHHK7qW2LJumUeZCSXfk3idscF",
            ),
            listOf(-23940, -23760, -23700, -23640, -24000, -24060, -24120),
        )

    private val ts10 =
        Fixture(
            "sol-usdc-ts10",
            "2QdhepnKRTLjjSqPL1PtKNwqrUkoLee5Gqs8bvZhRdMv",
            listOf(
                "E2BcoCeJLTa27mAXDA4xwEq3pBUcyH6XXEHYk4KvKYTv",
                "4d35yC7C8zhCDec7JbPptL9SEb4NUddKHxURgmvD8hfo",
                "HfERMT5DRA6C1TAqecrJQFpmkf3wsWTMncqnj3RDg5aw",
                "9z9VTNvaTpJuwjn4LSnjHwZgUR9iGuy59BwXTNbxRF6s",
                "97giGJL3tSXFXZA7JLJ4pvNFQ6PZUVL7awxWq3yZzBh9",
                "G9UKaUTEi1bacCCnMDSCyA3eqbBDrrQbNWC3nmSuMTFr",
                "8Zo3x55Q81YL8Bev6EPULCNmoGNtwCT58d1KswzRTvbQ",
                "FWWN4jYTotWCFxZQftLUGnpXujz4MFH8Lc6BBGPFDVkT",
                "BkDyvNc8m4JWFVkwAEq15u8Vv1N8QZZMERv8baM9JdhT",
                "8SWykhGjCPkXYCZV2yAG39QuLowaJqw44sJ4umc47MgB",
                "HT2vgarfbmjsEJBqnDmaj5M14VJFhpUfxPdGD6AV4QRj",
            ),
            listOf(-24000, -23400, -22800, -22200, -24600, -25200, -25800),
        )

    /** The fixture files name their source and slot in a first comment line. */
    private fun raw(file: String): String =
        checkNotNull(javaClass.getResourceAsStream("/fixtures/raydium-clmm-$file.b64")) { "Missing fixture $file" }
            .bufferedReader()
            .readLines()
            .joinToString("\n")

    private fun fixture(file: String): ByteArray =
        Base64.getDecoder().decode(raw(file).lines().filterNot { it.startsWith("#") || it.isBlank() }.joinToString(""))

    private fun key(text: String) = Pubkey.fromBase58(text)

    private fun account(file: String) = SolanaAccount(owner, fixture(file))

    private fun pool(f: Fixture) = account("${f.name}-pool")

    private fun tickArrayFile(
        f: Fixture,
        start: Long,
    ) = "${f.name}-tickarray${if (start < 0) "m" else "p"}${Math.abs(start)}"

    /** The map of the live accounts of the last read, holding only the bitmap extension of the pool [poolAddress]. */
    private fun lastWithExtension(
        poolAddress: String,
        extension: SolanaAccount,
    ): Map<Pubkey, SolanaAccount?> = mapOf(ClmmTickArrays.bitmapExtensionAddress(key(poolAddress), owner) to extension)

    private fun staticOf(f: Fixture) = assertNotNull(adapter.decodePool(key(f.address), pool(f))) as RaydiumClmmStatic

    // ---- decoding ----

    @Test
    fun `F-11 AC 1 CLMM pool state of a real mainnet pool decodes to the expected values`() {
        val state = assertNotNull(ClmmDecoder.pool(pool(ts1), owner))
        assertEquals(key("So11111111111111111111111111111111111111112"), state.mintA)
        assertEquals(key("EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v"), state.mintB)
        assertEquals(key("6P4tvbzRY6Bh3MiWDHuLqyHywovsRwRpfskPvyeSoHsz"), state.vaultA)
        assertEquals(key("6mK4Pxs6GhwnessH7CvPivqDYauiHZmAdbEFDpXFk9zt"), state.vaultB)
        assertEquals(key("9iFER3bpjf1PTTCQCfTRu17EJgvsxo9pVyA9QWwEuX4x"), state.ammConfig)
        assertEquals(9, state.mintDecimalsA)
        assertEquals(6, state.mintDecimalsB)
        assertEquals(1, state.tickSpacing)
        assertEquals(-23892, state.tickCurrent)
        assertEquals(BigInteger("447277349804"), state.liquidity)
        assertEquals(BigInteger("5586650426620430255"), state.sqrtPriceX64)
        assertEquals(0, state.status)
        assertEquals(BigInteger.ZERO, state.openTime)
        assertEquals(264, state.tickArrayBitmap.bitCount())
        val second = assertNotNull(ClmmDecoder.pool(pool(ts10), owner))
        assertEquals(10, second.tickSpacing)
        assertEquals(-23890, second.tickCurrent)
        assertEquals(BigInteger("1308638460408"), second.liquidity)
        assertEquals(BigInteger("5587171055683007290"), second.sqrtPriceX64)
        assertEquals(84, second.tickArrayBitmap.bitCount())
    }

    @Test
    fun `F-11 AC 1 CLMM config of real pools decodes to the expected fee rates`() {
        val first = assertNotNull(ClmmDecoder.config(account("sol-usdc-ts1-config"), owner))
        assertEquals(ClmmAmmConfig(4, 120000, 100, 1, 40000), first)
        val second = assertNotNull(ClmmDecoder.config(account("sol-usdc-ts10-config"), owner))
        assertEquals(ClmmAmmConfig(2, 120000, 500, 10, 40000), second)
    }

    @Test
    fun `F-11 AC 1 CLMM bitmap extension of a real pool decodes and belongs to the pool`() {
        val extension = assertNotNull(ClmmDecoder.bitmapExtension(account("sol-usdc-ts1-bitmap-extension"), owner))
        assertEquals(key(ts1.address), extension.poolId)
        assertEquals(14, extension.positive.size)
        assertEquals(14, extension.negative.size)
        assertTrue((extension.positive + extension.negative).any { it.signum() != 0 })
        val empty = assertNotNull(ClmmDecoder.bitmapExtension(account("sol-usdc-ts10-bitmap-extension"), owner))
        assertTrue((empty.positive + empty.negative).all { it.signum() == 0 })
    }

    @Test
    fun `F-11 AC 1 CLMM tick array of a real pool decodes to the expected ticks`() {
        val array = assertNotNull(ClmmDecoder.tickArray(account(tickArrayFile(ts1, -23940)), owner))
        assertEquals(key(ts1.address), array.poolId)
        assertEquals(-23940, array.startTickIndex)
        assertEquals(60, array.ticks.size)
        assertEquals(1, array.initializedTickCount)
        val initialized = array.ticks.withIndex().filter { it.value.initialized }
        assertEquals(listOf(37), initialized.map { it.index })
        assertEquals(ClmmTick(-23903, BigInteger("23476012"), true), array.ticks[37])

        val wide = assertNotNull(ClmmDecoder.tickArray(account(tickArrayFile(ts10, -24000)), owner))
        assertEquals(-24000, wide.startTickIndex)
        assertEquals(34, wide.initializedTickCount)
        assertEquals(34, wide.ticks.count { it.initialized })
        assertEquals(ClmmTick(-24000, BigInteger("-73772124"), true), wide.ticks[0])
        assertEquals(ClmmTick(-23970, BigInteger("3031481457"), true), wide.ticks[3])
        assertEquals(ClmmTick(-23420, BigInteger("-1110938240"), true), wide.ticks[58])
        assertTrue(!wide.ticks[1].initialized)
    }

    @Test
    fun `decodePool gives the fixed data and decodeKeys gives the same keys from the scan slice`() {
        for (f in listOf(ts1, ts10)) {
            val static = staticOf(f)
            val data = pool(f).data
            assertEquals(key(f.expectedLive[0]), static.vaultA)
            assertEquals(key(f.expectedLive[1]), static.vaultB)
            assertEquals(key(f.expectedLive[2]), static.ammConfig)
            val slice = data.copyOfRange(adapter.discovery.sliceOffset, adapter.discovery.sliceOffset + adapter.discovery.sliceLength)
            val keys = assertNotNull(adapter.decodeKeys(key(f.address), slice))
            assertEquals(static.mintA, keys.mintA)
            assertEquals(static.mintB, keys.mintB)
            assertEquals(static.vaultA, keys.vaultA)
            assertEquals(static.vaultB, keys.vaultB)
            assertEquals("Raydium CLMM", keys.dex)
            assertEquals(9, static.mintDecimalsA)
            assertEquals(6, static.mintDecimalsB)
        }
        assertNull(adapter.decodeKeys(key(ts1.address), ByteArray(127)))
        assertEquals(1544, adapter.discovery.dataSize)
    }

    // ---- bad data ----

    @Test
    fun `cut, wrong-owner, wrong-tag and empty data give null and never throw`() {
        val good = pool(ts1)
        val address = key(ts1.address)
        val bad =
            listOf(
                SolanaAccount(owner, good.data.copyOf(1543)),
                SolanaAccount(owner, good.data.copyOf(1545)),
                SolanaAccount(owner, ByteArray(0)),
                SolanaAccount(owner, ByteArray(1544)),
                SolanaAccount(key("TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA"), good.data),
                SolanaAccount(owner, good.data.copyOf().also { it[0] = (it[0] + 1).toByte() }),
            )
        for (account in bad) {
            assertNull(adapter.decodePool(address, account))
            assertNull(ClmmDecoder.pool(account, owner))
            assertNull(ClmmDecoder.config(account, owner))
            assertNull(ClmmDecoder.tickArray(account, owner))
            assertNull(ClmmDecoder.bitmapExtension(account, owner))
        }
        for (name in listOf("sol-usdc-ts1-config", "sol-usdc-ts1-bitmap-extension", tickArrayFile(ts1, -23940))) {
            val data = fixture(name)
            val wrongOwner = SolanaAccount(key("TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA"), data)
            val cut = SolanaAccount(owner, data.copyOf(data.size - 1))
            for (account in listOf(wrongOwner, cut)) {
                assertNull(ClmmDecoder.config(account, owner))
                assertNull(ClmmDecoder.tickArray(account, owner))
                assertNull(ClmmDecoder.bitmapExtension(account, owner))
            }
        }
        // a config is not a pool, a pool is not a tick array
        assertNull(ClmmDecoder.pool(account("sol-usdc-ts1-config"), owner))
        assertNull(ClmmDecoder.tickArray(pool(ts1), owner))
    }

    @Test
    fun `liveAccounts of a broken pool account still names the vaults, config and extension and does not throw`() {
        val static = staticOf(ts1)
        val broken = SolanaAccount(owner, ByteArray(10))
        val live = adapter.liveAccounts(static, broken, emptyMap())
        assertEquals(ts1.expectedLive.take(4).map(::key), live)
    }

    // ---- live accounts ----

    @Test
    fun `liveAccounts of fixture pools gives exactly the expected addresses`() {
        for (f in listOf(ts1, ts10)) {
            val live = adapter.liveAccounts(staticOf(f), pool(f), emptyMap())
            assertEquals(f.expectedLive.map(::key), live, f.name)
            // with the real extension the result is the same: both pools stay inside the pool bitmap
            assertEquals(
                live,
                adapter.liveAccounts(staticOf(f), pool(f), lastWithExtension(f.address, account("${f.name}-bitmap-extension"))),
            )
        }
    }

    @Test
    fun `tick array addresses from findProgramAddress match real accounts`() {
        for (f in listOf(ts1, ts10)) {
            val addresses = f.expectedLive.drop(4).map(::key)
            f.tickArrayStarts.forEachIndexed { index, start ->
                val derived = ClmmTickArrays.tickArrayAddress(key(f.address), start, owner)
                assertEquals(addresses[index], derived)
                val file = tickArrayFile(f, start)
                assertTrue(raw(file).contains("address $derived,"), "The fixture $file is the account at $derived")
                val array = assertNotNull(ClmmDecoder.tickArray(account(file), owner))
                assertEquals(start, array.startTickIndex.toLong())
                assertEquals(key(f.address), array.poolId)
            }
        }
        assertEquals(
            key(ts1.expectedLive[3]),
            ClmmTickArrays.bitmapExtensionAddress(key(ts1.address), owner),
        )
        assertEquals(
            key(ts10.expectedLive[3]),
            ClmmTickArrays.bitmapExtensionAddress(key(ts10.address), owner),
        )
    }

    @Test
    fun `next tick arrays count is a constructor value`() {
        val static = staticOf(ts1)
        assertEquals(DEFAULT, RaydiumClmmAdapter.DEFAULT_NEXT_TICK_ARRAYS)
        assertEquals(4 + 1, RaydiumClmmAdapter(Network.MAINNET, 0).liveAccounts(static, pool(ts1), emptyMap()).size)
        val one = RaydiumClmmAdapter(Network.MAINNET, 1).liveAccounts(static, pool(ts1), emptyMap())
        assertEquals(listOf(0, 1, 2, 3, 4, 5, 8).map { ts1.expectedLive[it] }.map(::key), one)
        assertEquals(4 + 1 + 2 * 5, RaydiumClmmAdapter(Network.MAINNET, 5).liveAccounts(static, pool(ts1), emptyMap()).size)
    }

    // ---- bitmaps (hand-made data, rules of the program) ----

    private fun bit(vararg positions: Int): BigInteger = positions.fold(BigInteger.ZERO) { acc, p -> acc.setBit(p) }

    @Test
    fun `start index rounds down also for negative ticks`() {
        assertEquals(0, ClmmTickArrays.startIndex(0, 1))
        assertEquals(0, ClmmTickArrays.startIndex(59, 1))
        assertEquals(60, ClmmTickArrays.startIndex(60, 1))
        assertEquals(-60, ClmmTickArrays.startIndex(-1, 1))
        assertEquals(-60, ClmmTickArrays.startIndex(-60, 1))
        assertEquals(-120, ClmmTickArrays.startIndex(-61, 1))
        assertEquals(-600, ClmmTickArrays.startIndex(-1, 10))
    }

    @Test
    fun `pool bitmap bit 512 is start index zero`() {
        val bitmap = bit(512, 513, 511, 0, 1023)
        for ((start, expected) in listOf(0L to true, 60L to true, -60L to true, 120L to false, -30720L to true, 30660L to true)) {
            assertEquals(expected, ClmmTickArrays.isInitialized(start, 1, bitmap, null), "start $start")
        }
    }

    @Test
    fun `extension bitmap covers start indexes outside the pool bitmap`() {
        // tick spacing 1: 60 ticks per array, 30,720 ticks per bitmap group
        val positive = MutableList(14) { BigInteger.ZERO }
        val negative = MutableList(14) { BigInteger.ZERO }
        positive[0] = bit(0, 5) // 30,720 and 31,020
        positive[1] = bit(511) // 61,440 + 511 * 60 = 92,100
        negative[0] = bit(512 - 1, 512 - 3, 0) // -30,780, -30,900, and -61,440 (an exact multiple, same group)
        val extension = ClmmBitmapExtension(key(ts1.address), positive, negative)

        fun at(start: Long) = ClmmTickArrays.isInitialized(start, 1, BigInteger.ZERO, extension)
        assertTrue(at(30_720))
        assertTrue(at(31_020))
        assertTrue(!at(30_780))
        assertTrue(at(92_100))
        assertTrue(at(-30_780))
        assertTrue(at(-30_900))
        assertTrue(!at(-30_840))
        assertTrue(at(-61_440))
        assertTrue(!at(-61_380))
        // without the extension, or beyond its 14 groups, nothing is initialized
        assertTrue(!ClmmTickArrays.isInitialized(30_720, 1, BigInteger.ZERO, null))
        assertTrue(!ClmmTickArrays.isInitialized(15L * 30_720, 1, BigInteger.ZERO, extension))
    }

    @Test
    fun `nextInitialized walks both directions and finds arrays in the extension`() {
        val positive = MutableList(14) { BigInteger.ZERO }
        positive[0] = bit(0, 5)
        val extension = ClmmBitmapExtension(key(ts1.address), positive, MutableList(14) { BigInteger.ZERO })
        val pool = bit(512 + 1, 512 + 2, 512 - 1) // starts 60, 120 and -60
        assertEquals(listOf(60L, 120L, 30_720L), ClmmTickArrays.nextInitialized(0, true, 3, 1, pool, extension))
        assertEquals(listOf(60L, 120L), ClmmTickArrays.nextInitialized(0, true, 2, 1, pool, extension))
        assertEquals(listOf(60L, 120L), ClmmTickArrays.nextInitialized(0, true, 2, 1, pool, null))
        assertEquals(listOf(-60L), ClmmTickArrays.nextInitialized(0, false, 3, 1, pool, extension))
        assertEquals(emptyList(), ClmmTickArrays.nextInitialized(0, true, 0, 1, pool, extension))
    }

    @Test
    fun `liveAccounts with an extension names arrays outside the pool bitmap`() {
        val static = staticOf(ts1)
        val data = pool(ts1).data.copyOf()
        // move the price far above the pool bitmap range (tick 40,000 of spacing 1) and clear the pool bitmap
        for (i in 0 until 4) data[269 + i] = ((40_000 shr (8 * i)) and 0xff).toByte()
        for (i in 904 until 1032) data[i] = 0
        val moved = SolanaAccount(owner, data)
        val extensionData = fixture("sol-usdc-ts1-bitmap-extension").copyOf()
        // positive group 0 bit 5 -> start 30,720 + 5 * 60 = 31,020; positive group 0 bit 20 -> 31,920
        for (i in 40 until extensionData.size) extensionData[i] = 0
        extensionData[40] = 0x20
        extensionData[42] = 0x10
        val extension = SolanaAccount(owner, extensionData)
        val pool = key(ts1.address)
        val live = adapter.liveAccounts(static, moved, lastWithExtension(ts1.address, extension))
        // current array start: floor(40,000 / 60) * 60 = 39,960; no array above; arrays below at 31,920 then 31,020
        val expectedStarts = listOf(39_960L, 31_920L, 31_020L)
        assertEquals(
            ts1.expectedLive.take(4).map(::key) + expectedStarts.map { ClmmTickArrays.tickArrayAddress(pool, it, owner) },
            live,
        )
        // without the extension only the current array is named
        assertEquals(5, adapter.liveAccounts(static, moved, emptyMap()).size)
    }

    private companion object {
        const val DEFAULT = 3
    }
}
