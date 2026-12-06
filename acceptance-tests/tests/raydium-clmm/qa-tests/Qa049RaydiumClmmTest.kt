package dexagg.solana.dex.raydium.clmm.qa049

// QA acceptance tests for SOLANADEXA-49: Raydium CLMM decode and live accounts (architecture.md 6.4, 6.5, 6.6;
// SOLANADEXA-11 AC 1). Written by QA from the criteria. Expected keys, start indexes, and the expected live account
// lists come from the headers of the saved real accounts (address, start index), not from the product code.
// The spec `solanadexa-49-raydium-clmm.spec.ts` copies this file into a clean clone of the commit under test.
// Every test name starts with its scenario ID.

import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.pool.SolanaAccount
import dexagg.solana.dex.raydium.clmm.ClmmDecoder
import dexagg.solana.dex.raydium.clmm.ClmmTickArrays
import dexagg.solana.dex.raydium.clmm.RaydiumClmmAdapter
import dexagg.solana.dex.raydium.clmm.RaydiumClmmStatic
import java.io.File
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail
import dexagg.solana.dex.keys.Network

private val PROGRAM = Pubkey.fromBase58("CAMMCzo5YL8w4VFF8KVHrK22GGUsp5VTaW7grrKgrWqK")
private val OTHER_OWNER = Pubkey.fromBase58("11111111111111111111111111111111")
private val TOKEN_PROGRAM = Pubkey.fromBase58("TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA")
private val WSOL = Pubkey.fromBase58("So11111111111111111111111111111111111111112")
private val USDC = Pubkey.fromBase58("EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v")

private class Pool(val prefix: String, val tickSpacing: Int, val address: String, val firstSlot: Long)

private val POOLS =
    listOf(
        Pool("raydium-clmm-sol-usdc-ts1", 1, "8sLbNZoA1cfnvMJLPfp98ZLAnFSYCFApfJKMbiXNLwxj", 464663360),
        Pool("raydium-clmm-sol-usdc-ts10", 10, "", 0),
    )

private fun file(name: String): String =
    object {}.javaClass.getResourceAsStream("/fixtures/$name.b64")?.bufferedReader()?.readText()
        ?: fail("fixture $name is missing")

private fun header(name: String): String = file(name).lines().first { it.startsWith("#") }

private fun bytes(name: String): ByteArray =
    Base64.getDecoder().decode(file(name).lines().filter { !it.startsWith("#") }.joinToString("").trim())

private fun headerAddress(name: String): Pubkey =
    Pubkey.fromBase58(Regex("address ([1-9A-HJ-NP-Za-km-z]+),").find(header(name))!!.groupValues[1])

private fun account(
    name: String,
    owner: Pubkey = PROGRAM,
) = SolanaAccount(owner, bytes(name))

private fun fixtureNames(prefix: String): List<String> {
    val dir = File(object {}.javaClass.getResource("/fixtures")!!.toURI())
    return dir.list()!!.filter { it.startsWith("$prefix-") && it.endsWith(".b64") }.map { it.removeSuffix(".b64") }.sorted()
}

private fun arrayNames(prefix: String) = fixtureNames(prefix).filter { it.contains("-tickarray") }

private fun startOf(name: String): Long = Regex("start (-?\\d+),").find(header(name))!!.groupValues[1].toLong()

private fun poolAddress(prefix: String) = headerAddress("$prefix-pool")

private val ADAPTER = RaydiumClmmAdapter(Network.MAINNET)

private fun staticOf(prefix: String): RaydiumClmmStatic {
    val decoded = ADAPTER.decodePool(poolAddress(prefix), account("$prefix-pool"))
    return assertNotNull(decoded) as RaydiumClmmStatic
}

/** Expected list: fixed accounts, the current array, the N nearest initialized above, then N below. */
private fun expectedLive(
    prefix: String,
    n: Int,
): List<Pubkey> {
    val pool = assertNotNull(ClmmDecoder.pool(account("$prefix-pool"), PROGRAM))
    val perArray = 60L * pool.tickSpacing
    val current = Math.floorDiv(pool.tickCurrent.toLong(), perArray) * perArray
    val starts = arrayNames(prefix).associate { startOf(it) to headerAddress(it) }
    val up = starts.keys.filter { it > current }.sorted().take(n)
    val down = starts.keys.filter { it < current }.sortedDescending().take(n)
    return listOf(headerAddress("$prefix-vault0"), headerAddress("$prefix-vault1"), headerAddress("$prefix-config"), headerAddress("$prefix-bitmap-extension")) +
        listOf(current).plus(up).plus(down).map { starts.getValue(it) }
}

class Qa049RaydiumClmmTest {
    private val prefixes = POOLS.map { it.prefix }

    @Test
    fun `Q-049-1 F-11 AC 1 real pools decode with mints, vaults, config, decimals and tick spacing`() {
        for (p in POOLS) {
            val s = staticOf(p.prefix)
            assertEquals(poolAddress(p.prefix), s.address)
            assertEquals(WSOL, s.mintA)
            assertEquals(USDC, s.mintB)
            assertEquals(headerAddress("${p.prefix}-vault0"), s.vaultA)
            assertEquals(headerAddress("${p.prefix}-vault1"), s.vaultB)
            assertEquals(headerAddress("${p.prefix}-config"), s.ammConfig)
            assertEquals(9, s.mintDecimalsA)
            assertEquals(6, s.mintDecimalsB)
            assertEquals(p.tickSpacing, s.tickSpacing)
            // the saved vault accounts say which mint they hold (SPL token account: mint at byte 0)
            assertEquals(s.mintA, Pubkey.fromBytes(bytes("${p.prefix}-vault0").copyOfRange(0, 32)))
            assertEquals(s.mintB, Pubkey.fromBytes(bytes("${p.prefix}-vault1").copyOfRange(0, 32)))
        }
    }

    @Test
    fun `Q-049-2 F-11 AC 1 pool state numbers are plausible for a live pool`() {
        for (p in POOLS) {
            val st = assertNotNull(ClmmDecoder.pool(account("${p.prefix}-pool"), PROGRAM))
            assertTrue(st.liquidity.signum() > 0, "liquidity")
            assertTrue(st.sqrtPriceX64.signum() > 0, "sqrt price")
            assertEquals(0, st.status and 16, "swap bit must be on for a live pool")
            assertTrue(st.openTime.toLong() in 0..1_800_000_000L, "open time is a past time in seconds (0 = open at once)")
            // price of SOL in USDC from the sqrt price, shown by the fixture: SOL is 50 to 500 USDC in the saved slot era
            val price = st.sqrtPriceX64.pow(2).multiply(java.math.BigInteger.valueOf(1_000_000_000)).shiftRight(128).toDouble() / 1_000_000.0
            assertTrue(price in 20.0..1000.0, "SOL price $price")
            // tick and sqrt price agree: price = 1.0001^tick (raw units, B per A)
            val rawPrice = st.sqrtPriceX64.toDouble().let { it * it } / Math.pow(2.0, 128.0)
            assertEquals(Math.log(rawPrice) / Math.log(1.0001), st.tickCurrent.toDouble(), 2.0)
            assertTrue(st.tickArrayBitmap.signum() > 0, "pool bitmap has bits")
        }
    }

    @Test
    fun `Q-049-3 F-11 AC 1 AmmConfig decodes to its tick spacing and valid fee rates`() {
        for (p in POOLS) {
            val c = assertNotNull(ClmmDecoder.config(account("${p.prefix}-config"), PROGRAM))
            assertEquals(p.tickSpacing, c.tickSpacing)
            assertTrue(c.tradeFeeRate in 1..1_000_000, "trade fee ${c.tradeFeeRate}")
            assertTrue(c.protocolFeeRate in 0..1_000_000)
            assertTrue(c.fundFeeRate in 0..1_000_000)
        }
    }

    @Test
    fun `Q-049-4 F-11 AC 1 tick arrays decode to their pool, start index and 60 ticks`() {
        for (p in POOLS) {
            val names = arrayNames(p.prefix)
            assertTrue(names.size >= 3, "enough tick array fixtures")
            for (n in names) {
                val ta = assertNotNull(ClmmDecoder.tickArray(account(n), PROGRAM), n)
                assertEquals(poolAddress(p.prefix), ta.poolId)
                assertEquals(startOf(n), ta.startTickIndex.toLong())
                assertEquals(60, ta.ticks.size)
                // the program stores the tick number only in initialized ticks; empty slots keep 0
                ta.ticks.forEachIndexed { i, t -> if (t.initialized) assertEquals(ta.startTickIndex + i * p.tickSpacing, t.tick) }
                assertEquals(ta.ticks.count { it.initialized }, ta.initializedTickCount)
                assertTrue(ta.initializedTickCount > 0, "a listed array holds liquidity")
                // an initialized tick holds a position edge, so its net liquidity is not zero
                ta.ticks.filter { it.initialized }.forEach { assertTrue(it.liquidityNet.signum() != 0, "tick ${it.tick}") }
                ta.ticks.filter { !it.initialized }.forEach { assertEquals(0, it.liquidityNet.signum()) }
            }
        }
    }

    @Test
    fun `Q-049-5 F-11 AC 1 bitmap extension decodes to its pool with 14 groups each side`() {
        for (p in POOLS) {
            val e = assertNotNull(ClmmDecoder.bitmapExtension(account("${p.prefix}-bitmap-extension"), PROGRAM))
            assertEquals(poolAddress(p.prefix), e.poolId)
            assertEquals(14, e.positive.size)
            assertEquals(14, e.negative.size)
            assertTrue(e.positive.all { it.bitLength() <= 512 } && e.negative.all { it.bitLength() <= 512 })
        }
    }

    @Test
    fun `Q-049-6 tech liveAccounts of the fixture pools gives exactly the expected addresses`() {
        for (p in POOLS) {
            val s = staticOf(p.prefix)
            val got = ADAPTER.liveAccounts(s, account("${p.prefix}-pool"), emptyMap())
            val expected = expectedLive(p.prefix, 3)
            assertEquals(expected.map { it.toBase58() }, got.map { it.toBase58() })
            assertEquals(got.size, got.toSet().size, "no address twice")
            // every address is a real saved account, every saved account is named
            val saved = fixtureNames(p.prefix).filter { !it.endsWith("-pool") }.map { headerAddress(it) }.toSet()
            assertEquals(saved, got.toSet())
        }
    }

    @Test
    fun `Q-049-7 tech next tick arrays count N is a constructor value`() {
        for (p in POOLS) {
            val s = staticOf(p.prefix)
            val pool = account("${p.prefix}-pool")
            for (n in 0..2) {
                val got = RaydiumClmmAdapter(Network.MAINNET, n).liveAccounts(s, pool, emptyMap())
                assertEquals(expectedLive(p.prefix, n), got, "N=$n")
            }
            assertEquals(3, RaydiumClmmAdapter.DEFAULT_NEXT_TICK_ARRAYS)
            assertEquals(ADAPTER.liveAccounts(s, pool, emptyMap()), RaydiumClmmAdapter(Network.MAINNET, 3).liveAccounts(s, pool, emptyMap()))
        }
    }

    @Test
    fun `Q-049-8 tech the overload with the saved bitmap extension gives the same list for pools inside the pool bitmap`() {
        for (p in POOLS) {
            val s = staticOf(p.prefix)
            val pool = account("${p.prefix}-pool")
            val ext = account("${p.prefix}-bitmap-extension")
            val extAddress = ClmmTickArrays.bitmapExtensionAddress(s.address, PROGRAM)
            assertEquals(ADAPTER.liveAccounts(s, pool, emptyMap()), ADAPTER.liveAccounts(s, pool, mapOf(extAddress to ext)))
            // a broken extension is ignored, not a crash
            assertEquals(
                ADAPTER.liveAccounts(s, pool, emptyMap()),
                ADAPTER.liveAccounts(s, pool, mapOf(extAddress to SolanaAccount(OTHER_OWNER, ByteArray(10)))),
            )
        }
    }

    @Test
    fun `Q-049-9 tech tick array address from findProgramAddress matches every real account`() {
        for (p in POOLS) {
            val pool = poolAddress(p.prefix)
            for (n in arrayNames(p.prefix)) {
                assertEquals(headerAddress(n), ClmmTickArrays.tickArrayAddress(pool, startOf(n), PROGRAM), n)
            }
            assertEquals(headerAddress("${p.prefix}-bitmap-extension"), ClmmTickArrays.bitmapExtensionAddress(pool, PROGRAM))
            // another start index gives another address
            val first = startOf(arrayNames(p.prefix).first())
            assertNotEquals(ClmmTickArrays.tickArrayAddress(pool, first, PROGRAM), ClmmTickArrays.tickArrayAddress(pool, first + 1, PROGRAM))
        }
    }

    @Test
    fun `Q-049-10 tech cut, wrong-owner, wrong-tag and empty data give null and never throw`() {
        val inputs =
            mapOf(
                "pool" to account("${prefixes[0]}-pool"),
                "config" to account("${prefixes[0]}-config"),
                "ext" to account("${prefixes[0]}-bitmap-extension"),
                "array" to account(arrayNames(prefixes[0]).first()),
            )
        val decoders: Map<String, (SolanaAccount) -> Any?> =
            mapOf(
                "pool" to { a -> ClmmDecoder.pool(a, PROGRAM) },
                "config" to { a -> ClmmDecoder.config(a, PROGRAM) },
                "ext" to { a -> ClmmDecoder.bitmapExtension(a, PROGRAM) },
                "array" to { a -> ClmmDecoder.tickArray(a, PROGRAM) },
            )
        for ((kind, good) in inputs) {
            val decode = decoders.getValue(kind)
            assertNotNull(decode(good), "$kind good")
            val data = good.data
            assertNull(decode(SolanaAccount(OTHER_OWNER, data)), "$kind wrong owner")
            assertNull(decode(SolanaAccount(PROGRAM, ByteArray(0))), "$kind empty")
            for (cut in listOf(1, 7, 8, 9, data.size / 2, data.size - 1)) {
                assertNull(decode(SolanaAccount(PROGRAM, data.copyOf(cut))), "$kind cut $cut")
            }
            val wrong = data.copyOf().also { it[0] = (it[0].toInt() xor 0x55).toByte() }
            assertNull(decode(SolanaAccount(PROGRAM, wrong)), "$kind wrong tag")
            // data of another account type is not accepted
            for ((otherKind, other) in inputs) {
                if (otherKind != kind) assertNull(decode(other), "$kind decoder given $otherKind")
            }
        }
    }

    @Test
    fun `Q-049-11 tech decodePool and liveAccounts never crash on broken pool accounts`() {
        val s = staticOf(prefixes[0])
        val good = account("${prefixes[0]}-pool")
        val broken =
            listOf(
                SolanaAccount(OTHER_OWNER, good.data),
                SolanaAccount(PROGRAM, ByteArray(0)),
                SolanaAccount(PROGRAM, good.data.copyOf(100)),
                SolanaAccount(PROGRAM, good.data.copyOf().also { it[3] = 9 }),
                account("${prefixes[0]}-config"),
            )
        for (b in broken) {
            assertNull(ADAPTER.decodePool(s.address, b))
            val live = ADAPTER.liveAccounts(s, b, emptyMap())
            assertTrue(live.size <= 4, "no tick arrays are named from a broken pool account")
        }
    }

    @Test
    fun `Q-049-12 6-4 decodeKeys on the discovery slice gives the same keys as decodePool`() {
        val d = ADAPTER.discovery
        assertEquals(1544, d.dataSize)
        assertNotNull(d.typeTag)
        assertEquals(8, d.typeTag.size)
        for (p in POOLS) {
            val pool = account("${p.prefix}-pool")
            assertTrue(pool.data.copyOfRange(0, 8).contentEquals(d.typeTag), "tag of a real pool")
            assertEquals(d.dataSize, pool.data.size)
            val slice = pool.data.copyOfRange(d.sliceOffset, d.sliceOffset + d.sliceLength)
            val keys = assertNotNull(ADAPTER.decodeKeys(poolAddress(p.prefix), slice))
            val s = staticOf(p.prefix)
            assertEquals("Raydium CLMM", keys.dex)
            assertEquals(listOf(s.mintA, s.mintB, s.vaultA, s.vaultB), listOf(keys.mintA, keys.mintB, keys.vaultA, keys.vaultB))
            assertNull(ADAPTER.decodeKeys(s.address, slice.copyOf(slice.size - 1)))
            assertNull(ADAPTER.decodeKeys(s.address, ByteArray(0)))
        }
    }

    @Test
    fun `Q-049-13 6-4 adapter name and program address`() {
        assertEquals("Raydium CLMM", ADAPTER.dexName)
        assertEquals(PROGRAM, ADAPTER.programId)
        assertEquals(PROGRAM.toBase58(), "CAMMCzo5YL8w4VFF8KVHrK22GGUsp5VTaW7grrKgrWqK")
    }

    @Test
    fun `Q-049-14 6-6 at least two real pools are saved and every fixture names its source and slot`() {
        val names = fixtureNames("raydium-clmm")
        assertTrue(prefixes.size >= 2)
        assertEquals(2, names.filter { it.endsWith("-pool") }.size)
        for (n in names) {
            val h = header(n)
            assertTrue(h.contains("Source:") && h.contains("mainnet"), n)
            assertTrue(Regex("slot \\d+").containsMatchIn(h), "slot in $n")
            assertTrue(h.contains("address "), n)
        }
        // the two pools are different pools
        assertNotEquals(poolAddress(prefixes[0]), poolAddress(prefixes[1]))
    }
}
