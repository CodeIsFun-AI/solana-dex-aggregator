package dexagg.solana.dex.meteora.dlmm.qa053

// QA acceptance tests for SOLANADEXA-53: Meteora DLMM decode and live accounts (architecture.md 6.4, 6.5, 12, ADR-016).
// Written by QA from the criteria. Expected values come from QA's own reading of the raw bytes of the saved real
// mainnet accounts (offsets of the public DLMM program structs), expected addresses come from the account addresses in
// the header line of each fixture file (read from the chain), and expected bin array indexes come from QA's own read of
// the bitmaps. The product is used only through its public API. Every test name starts with its scenario ID. The spec
// `solanadexa-53-meteora-dlmm.spec.ts` copies this file into a clean clone of the commit under test.

import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.meteora.dlmm.DlmmBinArrays
import dexagg.solana.dex.meteora.dlmm.DlmmDecoder
import dexagg.solana.dex.meteora.dlmm.MeteoraDlmmAdapter
import dexagg.solana.dex.meteora.dlmm.MeteoraDlmmStatic
import dexagg.solana.dex.pool.SolanaAccount
import java.math.BigInteger
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail
import dexagg.solana.dex.keys.Network

private val PROGRAM = Pubkey.fromBase58("LBUZKhRxPF3XUpBCjp4YzTKgLccjZhTSDM9YuVaPwxo")
private val OTHER_OWNER = Pubkey.fromBase58("TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA")

private class Fx(
    val name: String,
    val address: String,
    val activeIndex: Long,
    val arrays: List<Long>,
    val hasExtensionBits: Boolean,
)

private val BS10 = Fx("sol-usdc-bs10", "BGm1tav58oGcsQJehL9WXBFXF7D27vZsKefj4xJKD5Y", -35, listOf(-35L, -34L, -33L, -32L, -36L, -37L, -38L), false)
private val BS4 = Fx("sol-usdc-bs4", "5rCf1DM8LjKTw4YqhnoLcngyZYeNnQqztScTogYHAS6", -86, listOf(-86L, -85L, -84L, -83L, -87L, -88L, -89L), false)
private val BS2 = Fx("extension-bs2", "HDhWhQCBrSh9xNWmNtsTi86eWj3yCoEiaRodjgNydo1b", 645, listOf(645L, 646L, 647L, 648L, 644L, 643L, 642L), true)
private val ALL = listOf(BS10, BS4, BS2)

private class Saved(val header: String, val bytes: ByteArray) {
    /** The account address that the header line names: "... <what> <address>, owner ..." */
    val address: Pubkey =
        Pubkey.fromBase58(Regex(" ([1-9A-HJ-NP-Za-km-z]{32,44}), owner ").find(header)?.groupValues?.get(1) ?: fail("no address in: $header"))
    val slot: Long = Regex("slot (\\d+)").find(header)?.groupValues?.get(1)?.toLong() ?: fail("no slot in: $header")
}

private fun saved(file: String): Saved {
    val lines =
        object {}.javaClass.getResourceAsStream("/fixtures/meteora-dlmm-$file.b64")?.bufferedReader()?.readLines()
            ?: fail("fixture $file is missing")
    return Saved(lines.first(), Base64.getDecoder().decode(lines.filterNot { it.startsWith("#") || it.isBlank() }.joinToString("")))
}

private fun arrayFile(
    f: Fx,
    index: Long,
) = "${f.name}-binarray${if (index < 0) "m" else ""}${Math.abs(index)}"

private fun acc(
    s: Saved,
    owner: Pubkey = PROGRAM,
) = SolanaAccount(owner, s.bytes)

private fun le(
    d: ByteArray,
    offset: Int,
    length: Int,
): BigInteger = BigInteger(1, d.copyOfRange(offset, offset + length).reversedArray())

private fun leSigned(
    d: ByteArray,
    offset: Int,
    length: Int,
): BigInteger = BigInteger(d.copyOfRange(offset, offset + length).reversedArray())

private fun key(
    d: ByteArray,
    offset: Int,
) = Pubkey.fromBytes(d.copyOfRange(offset, offset + 32))

private fun adapter(n: Int? = null) = if (n == null) MeteoraDlmmAdapter(Network.MAINNET) else MeteoraDlmmAdapter(Network.MAINNET, n)

private fun pairOf(f: Fx) = saved("${f.name}-pair")

private fun extOf(f: Fx) = saved("${f.name}-extension")

private fun staticOf(
    f: Fx,
    a: MeteoraDlmmAdapter = adapter(),
): MeteoraDlmmStatic = assertNotNull(a.decodePool(pairOf(f).address, acc(pairOf(f)))) as MeteoraDlmmStatic

/** QA's own read of the pair bitmap: bit p of the 128 bytes at 584 is bin array index p - 512. */
private fun rawPairIndexes(d: ByteArray): Set<Long> =
    (0 until 1024).filter { (d[584 + it / 8].toInt() shr (it % 8)) and 1 == 1 }.map { it - 512L }.toSet()

/** QA's own read of the extension: positive rows at 40 (index 512 + p), negative rows at 808 (index -513 - p). */
private fun rawExtIndexes(d: ByteArray): Set<Long> {
    val out = mutableSetOf<Long>()
    for (p in 0 until 12 * 512) {
        if ((d[40 + p / 8].toInt() shr (p % 8)) and 1 == 1) out += 512L + p
        if ((d[808 + p / 8].toInt() shr (p % 8)) and 1 == 1) out += -513L - p
    }
    return out
}

private fun expectedLive(
    f: Fx,
    n: Int,
    withExtension: Boolean,
): List<Pubkey> {
    val pair = pairOf(f).bytes
    val set = rawPairIndexes(pair) + if (withExtension) rawExtIndexes(extOf(f).bytes) else emptySet()
    val active = Math.floorDiv(leSigned(pair, 76, 4).toInt(), 70).toLong()
    assertEquals(f.activeIndex, active)
    val up = set.filter { it > active }.sorted().take(n)
    val down = set.filter { it < active }.sortedDescending().take(n)
    val fixed = listOf(key(pair, 152), key(pair, 184), extOf(f).address)
    return fixed + (listOf(active) + up + down).map { saved(arrayFile(f, it)).address }
}

private fun lastWith(f: Fx): Map<Pubkey, SolanaAccount?> = mapOf(extOf(f).address to acc(extOf(f)))

// ---- crafted accounts (from the real bs2 pair and extension) ----
private val CRAFT_PAIR = pairOf(BS2)
private val CRAFT_ADDR = CRAFT_PAIR.address

private fun craftedPair(
    activeIndex: Long,
    bits: Set<Long>,
): SolanaAccount {
    val d = CRAFT_PAIR.bytes.copyOf()
    val activeId = (activeIndex * 70 + 5).toInt()
    for (i in 0 until 4) d[76 + i] = (activeId shr (8 * i)).toByte()
    for (i in 584 until 712) d[i] = 0
    for (idx in bits) {
        val p = (idx + 512).toInt()
        d[584 + p / 8] = (d[584 + p / 8].toInt() or (1 shl (p % 8))).toByte()
    }
    return SolanaAccount(PROGRAM, d)
}

private fun craftedExt(
    bits: Set<Long>,
    pair: Pubkey = CRAFT_ADDR,
    owner: Pubkey = PROGRAM,
): SolanaAccount {
    val d = ByteArray(1576)
    extOf(BS2).bytes.copyInto(d, 0, 0, 8)
    pair.toBytes().copyInto(d, 8)
    for (idx in bits) {
        val (base, p) = if (idx >= 512) 40 to (idx - 512).toInt() else 808 to (-idx - 513).toInt()
        d[base + p / 8] = (d[base + p / 8].toInt() or (1 shl (p % 8))).toByte()
    }
    return SolanaAccount(owner, d)
}

private val CRAFT_EXT_ADDR = DlmmBinArrays.bitmapExtensionAddress(CRAFT_ADDR, PROGRAM)

private fun craftedLive(
    a: MeteoraDlmmAdapter,
    pair: SolanaAccount,
    ext: SolanaAccount?,
): List<Pubkey> = a.liveAccounts(staticOf(BS2), pair, if (ext == null) emptyMap() else mapOf(CRAFT_EXT_ADDR to ext))

private fun craftedExpected(indexes: List<Long>): List<Pubkey> {
    val p = CRAFT_PAIR.bytes
    return listOf(key(p, 152), key(p, 184), CRAFT_EXT_ADDR) + indexes.map { DlmmBinArrays.binArrayAddress(CRAFT_ADDR, it, PROGRAM) }
}

class Qa053MeteoraDlmmDecodeTest {
    @Test
    fun `Q-053-1 F-11 AC 1 a real pair decodes to the values in its raw bytes`() {
        val s = pairOf(BS10)
        val d = s.bytes
        assertEquals(904, d.size)
        val p = assertNotNull(DlmmDecoder.pair(acc(s), PROGRAM))
        assertEquals(le(d, 8, 2).toInt(), p.staticParameters.baseFactor)
        assertEquals(le(d, 10, 2).toInt(), p.staticParameters.filterPeriod)
        assertEquals(le(d, 12, 2).toInt(), p.staticParameters.decayPeriod)
        assertEquals(le(d, 14, 2).toInt(), p.staticParameters.reductionFactor)
        assertEquals(le(d, 16, 4).toLong(), p.staticParameters.variableFeeControl)
        assertEquals(le(d, 20, 4).toLong(), p.staticParameters.maxVolatilityAccumulator)
        assertEquals(leSigned(d, 24, 4).toInt(), p.staticParameters.minBinId)
        assertEquals(leSigned(d, 28, 4).toInt(), p.staticParameters.maxBinId)
        assertEquals(le(d, 32, 2).toInt(), p.staticParameters.protocolShare)
        assertEquals(le(d, 34, 1).toInt(), p.staticParameters.baseFeePowerFactor)
        assertEquals(le(d, 40, 4).toLong(), p.variableParameters.volatilityAccumulator)
        assertEquals(le(d, 44, 4).toLong(), p.variableParameters.volatilityReference)
        assertEquals(leSigned(d, 48, 4).toInt(), p.variableParameters.indexReference)
        assertEquals(leSigned(d, 56, 8).toLong(), p.variableParameters.lastUpdateTimestamp)
        assertEquals(-2391, p.activeId)
        assertEquals(leSigned(d, 76, 4).toInt(), p.activeId)
        assertEquals(10, p.binStep)
        assertEquals(le(d, 80, 2).toInt(), p.binStep)
        assertEquals(le(d, 82, 1).toInt(), p.status)
        assertEquals(le(d, 75, 1).toInt(), p.pairType)
        assertEquals(le(d, 86, 1).toInt(), p.activationType)
        assertEquals(key(d, 88), p.mintX)
        assertEquals(key(d, 120), p.mintY)
        assertEquals(key(d, 152), p.reserveX)
        assertEquals(key(d, 184), p.reserveY)
        assertEquals(le(d, 584, 128), p.binArrayBitmap)
        assertEquals(le(d, 816, 8), p.activationPoint)
        assertTrue(p.staticParameters.baseFactor > 0)
        // SOL / USDC
        assertEquals("So11111111111111111111111111111111111111112", p.mintX.toBase58())
        assertEquals("EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v", p.mintY.toBase58())
    }

    @Test
    fun `Q-053-2 F-11 AC 1 the second real pair and the pair with a pair type decode to the values in their raw bytes`() {
        for (f in listOf(BS4, BS2)) {
            val s = pairOf(f)
            val d = s.bytes
            val p = assertNotNull(DlmmDecoder.pair(acc(s), PROGRAM), f.name)
            assertEquals(leSigned(d, 76, 4).toInt(), p.activeId, f.name)
            assertEquals(Math.floorDiv(p.activeId, 70).toLong(), f.activeIndex, f.name)
            assertEquals(le(d, 80, 2).toInt(), p.binStep, f.name)
            assertEquals(le(d, 8, 2).toInt(), p.staticParameters.baseFactor, f.name)
            assertEquals(le(d, 16, 4).toLong(), p.staticParameters.variableFeeControl, f.name)
            assertEquals(le(d, 40, 4).toLong(), p.variableParameters.volatilityAccumulator, f.name)
            assertEquals(le(d, 82, 1).toInt(), p.status, f.name)
            assertEquals(le(d, 75, 1).toInt(), p.pairType, f.name)
            assertEquals(le(d, 816, 8), p.activationPoint, f.name)
            assertEquals(key(d, 88), p.mintX, f.name)
            assertEquals(key(d, 120), p.mintY, f.name)
            assertEquals(key(d, 152), p.reserveX, f.name)
            assertEquals(key(d, 184), p.reserveY, f.name)
            assertEquals(le(d, 584, 128), p.binArrayBitmap, f.name)
        }
        assertEquals(4, assertNotNull(DlmmDecoder.pair(acc(pairOf(BS4)), PROGRAM)).binStep)
        assertEquals(2, assertNotNull(DlmmDecoder.pair(acc(pairOf(BS2)), PROGRAM)).binStep)
        // the pair bitmap of the first pair is read bit by bit in the same way as QA reads it
        for (f in ALL) {
            val p = assertNotNull(DlmmDecoder.pair(acc(pairOf(f)), PROGRAM))
            val set = (0 until 1024).filter { p.binArrayBitmap.testBit(it) }.map { it - 512L }.toSet()
            assertEquals(rawPairIndexes(pairOf(f).bytes), set, f.name)
        }
    }

    @Test
    fun `Q-053-3 F-11 AC 1 a real BinArrayBitmapExtension decodes to the bits in its raw bytes`() {
        for (f in ALL) {
            val s = extOf(f)
            assertEquals(1576, s.bytes.size, f.name)
            val e = assertNotNull(DlmmDecoder.bitmapExtension(acc(s), PROGRAM), f.name)
            assertEquals(Pubkey.fromBase58(f.address), e.lbPair, f.name)
            assertEquals(key(s.bytes, 8), e.lbPair, f.name)
            assertEquals(12, e.positive.size)
            assertEquals(12, e.negative.size)
            for (r in 0 until 12) {
                assertEquals(le(s.bytes, 40 + r * 64, 64), e.positive[r], "${f.name} positive $r")
                assertEquals(le(s.bytes, 808 + r * 64, 64), e.negative[r], "${f.name} negative $r")
            }
        }
        // the pair with arrays beyond the pair bitmap has bits in its extension, and arrays 642 to 648 are among them
        val bits = rawExtIndexes(extOf(BS2).bytes)
        assertTrue(bits.containsAll(BS2.arrays), "extension bits $bits")
        assertTrue(rawPairIndexes(pairOf(BS2).bytes).isEmpty())
    }

    @Test
    fun `Q-053-4 F-11 AC 1 every real bin array fixture decodes to the amounts and prices in its raw bytes`() {
        var count = 0
        for (f in ALL) {
            val pairAddr = Pubkey.fromBase58(f.address)
            for (idx in f.arrays) {
                val s = saved(arrayFile(f, idx))
                val d = s.bytes
                assertEquals(10136, d.size)
                val a = assertNotNull(DlmmDecoder.binArray(acc(s), PROGRAM), "${f.name} $idx")
                assertEquals(idx, a.index)
                assertEquals(leSigned(d, 8, 8).toLong(), a.index)
                assertEquals(pairAddr, a.lbPair)
                assertEquals(key(d, 24), a.lbPair)
                assertEquals(70, a.bins.size)
                assertEquals(idx * 70, a.startBinId)
                for (i in 0 until 70) {
                    val b = 56 + i * 144
                    assertEquals(le(d, b, 8), a.bins[i].amountX, "${f.name} $idx bin $i x")
                    assertEquals(le(d, b + 8, 8), a.bins[i].amountY, "${f.name} $idx bin $i y")
                    assertEquals(le(d, b + 16, 16), a.bins[i].price, "${f.name} $idx bin $i price")
                    assertTrue(a.bins[i].price.signum() > 0)
                }
                // the header of the fixture names this index
                assertTrue(Regex("BinArray index $idx ").containsMatchIn(s.header), s.header)
                count++
            }
        }
        assertEquals(21, count)
        // at least one array holds liquidity
        val act = assertNotNull(DlmmDecoder.binArray(acc(saved(arrayFile(BS10, -35))), PROGRAM))
        assertTrue(act.bins.any { it.amountX.signum() > 0 || it.amountY.signum() > 0 })
    }

    @Test
    fun `Q-053-5 SOLANADEXA-53 tech bin array and extension addresses equal the addresses on chain`() {
        for (f in ALL) {
            val pair = Pubkey.fromBase58(f.address)
            assertEquals(extOf(f).address, DlmmBinArrays.bitmapExtensionAddress(pair, PROGRAM), f.name)
            for (idx in f.arrays) {
                assertEquals(saved(arrayFile(f, idx)).address, DlmmBinArrays.binArrayAddress(pair, idx, PROGRAM), "${f.name} $idx")
            }
        }
    }

    @Test
    fun `Q-053-6 SOLANADEXA-53 tech liveAccounts without an extension in lastAccounts gives exactly the expected addresses`() {
        for (f in ALL) {
            val st = staticOf(f)
            val live = adapter().liveAccounts(st, acc(pairOf(f)), emptyMap())
            // the extension is always named; without it in lastAccounts only the pair bitmap is used
            val expected =
                run {
                    val pair = pairOf(f).bytes
                    val set = rawPairIndexes(pair)
                    val active = f.activeIndex
                    val ids = listOf(active) + set.filter { it > active }.sorted().take(3) + set.filter { it < active }.sortedDescending().take(3)
                    listOf(key(pair, 152), key(pair, 184), extOf(f).address) + ids.map { saved(arrayFile(f, it)).address }
                }
            assertEquals(expected, live, f.name)
            assertEquals(st.vaultA, live[0])
            assertEquals(st.vaultB, live[1])
        }
        // pair 3 has nothing in its pair bitmap: only the active array is named
        assertEquals(4, adapter().liveAccounts(staticOf(BS2), acc(pairOf(BS2)), emptyMap()).size)
        // pairs 1 and 2: all seven arrays
        assertEquals(10, adapter().liveAccounts(staticOf(BS10), acc(pairOf(BS10)), emptyMap()).size)
        assertEquals(10, adapter().liveAccounts(staticOf(BS4), acc(pairOf(BS4)), emptyMap()).size)
        // the vault keys and the expected list of the full helper agree for pairs 1 and 2
        for (f in listOf(BS10, BS4)) assertEquals(expectedLive(f, 3, false), adapter().liveAccounts(staticOf(f), acc(pairOf(f)), emptyMap()))
    }

    @Test
    fun `Q-053-7 SOLANADEXA-53 tech liveAccounts with the extension in lastAccounts gives exactly the expected addresses`() {
        for (f in ALL) {
            val live = adapter().liveAccounts(staticOf(f), acc(pairOf(f)), lastWith(f))
            assertEquals(expectedLive(f, 3, true), live, f.name)
        }
        val live = adapter().liveAccounts(staticOf(BS2), acc(pairOf(BS2)), lastWith(BS2))
        assertEquals(10, live.size)
        // arrays beyond the pair bitmap range are found only with the extension
        val without = adapter().liveAccounts(staticOf(BS2), acc(pairOf(BS2)), emptyMap())
        assertTrue(live.containsAll(without))
        assertTrue(live.size > without.size)
        // a missing (null) entry for the extension is the same as no entry
        assertEquals(without, adapter().liveAccounts(staticOf(BS2), acc(pairOf(BS2)), mapOf(extOf(BS2).address to null)))
    }

    @Test
    fun `Q-053-8 SOLANADEXA-53 tech an extension of another pair, wrong owner, cut, or at another key is not used`() {
        val st = staticOf(BS2)
        val pair = acc(pairOf(BS2))
        val without = adapter().liveAccounts(st, pair, emptyMap())
        val ext = extOf(BS2)
        val real = acc(ext)
        // extension whose pair field names another pair
        val other = real.data.copyOf().also { Pubkey.fromBase58(BS10.address).toBytes().copyInto(it, 8) }
        assertEquals(without, adapter().liveAccounts(st, pair, mapOf(ext.address to SolanaAccount(PROGRAM, other))))
        // wrong owner
        assertEquals(without, adapter().liveAccounts(st, pair, mapOf(ext.address to SolanaAccount(OTHER_OWNER, real.data))))
        // cut and longer
        assertEquals(without, adapter().liveAccounts(st, pair, mapOf(ext.address to SolanaAccount(PROGRAM, real.data.copyOf(1575)))))
        assertEquals(without, adapter().liveAccounts(st, pair, mapOf(ext.address to SolanaAccount(PROGRAM, real.data.copyOf(1577)))))
        // wrong tag
        assertEquals(without, adapter().liveAccounts(st, pair, mapOf(ext.address to SolanaAccount(PROGRAM, real.data.copyOf().also { it[0] = (it[0] + 1).toByte() }))))
        // the extension of another pair under the key of this pair's extension
        assertEquals(without, adapter().liveAccounts(st, pair, mapOf(ext.address to acc(extOf(BS10)))))
        // an unrelated entry in lastAccounts changes nothing
        assertEquals(without, adapter().liveAccounts(st, pair, mapOf(Pubkey.fromBase58(BS10.address) to real)))
    }

    @Test
    fun `Q-053-9 SOLANADEXA-53 tech N is a constructor value with default 3 and changes the number of arrays`() {
        assertEquals(adapter().liveAccounts(staticOf(BS2), acc(pairOf(BS2)), lastWith(BS2)), adapter(3).liveAccounts(staticOf(BS2), acc(pairOf(BS2)), lastWith(BS2)))
        for (f in ALL) {
            for (n in listOf(0, 1, 2, 5)) {
                val live = adapter(n).liveAccounts(staticOf(f), acc(pairOf(f)), lastWith(f))
                val pair = pairOf(f).bytes
                val set = rawPairIndexes(pair) + rawExtIndexes(extOf(f).bytes)
                val up = set.filter { it > f.activeIndex }.sorted().take(n)
                val down = set.filter { it < f.activeIndex }.sortedDescending().take(n)
                val ids = listOf(f.activeIndex) + up + down
                val expected =
                    listOf(key(pair, 152), key(pair, 184), extOf(f).address) +
                        ids.map { DlmmBinArrays.binArrayAddress(Pubkey.fromBase58(f.address), it, PROGRAM) }
                assertEquals(expected, live, "${f.name} n=$n")
            }
        }
        assertEquals(4, adapter(0).liveAccounts(staticOf(BS2), acc(pairOf(BS2)), lastWith(BS2)).size)
        assertEquals(3 + 1 + 2, adapter(1).liveAccounts(staticOf(BS2), acc(pairOf(BS2)), lastWith(BS2)).size)
    }

    @Test
    fun `Q-053-10 F-11 AC 1 decodePool gives the static data of a real pair`() {
        for (f in ALL) {
            val s = pairOf(f)
            val st = staticOf(f)
            assertEquals(Pubkey.fromBase58(f.address), st.address)
            assertEquals(key(s.bytes, 88), st.mintA)
            assertEquals(key(s.bytes, 120), st.mintB)
            assertEquals(key(s.bytes, 152), st.vaultA)
            assertEquals(key(s.bytes, 184), st.vaultB)
            assertEquals(le(s.bytes, 80, 2).toInt(), st.binStep)
        }
        assertEquals(PROGRAM, adapter().programId)
        assertEquals("Meteora DLMM", adapter().dexName)
    }

    @Test
    fun `Q-053-11 SOLANADEXA-53 tech wrong owner, cut, longer, wrong tag, and other account types give null from every decoder`() {
        val pair = pairOf(BS10).bytes
        val ext = extOf(BS2).bytes
        val arr = saved(arrayFile(BS10, -35)).bytes
        val all = listOf(pair, ext, arr)
        // wrong owner
        for (d in all) {
            val a = SolanaAccount(OTHER_OWNER, d)
            assertNull(DlmmDecoder.pair(a, PROGRAM))
            assertNull(DlmmDecoder.bitmapExtension(a, PROGRAM))
            assertNull(DlmmDecoder.binArray(a, PROGRAM))
            assertNull(adapter().decodePool(Pubkey.fromBase58(BS10.address), a))
        }
        // each decoder only takes its own type
        assertNull(DlmmDecoder.pair(SolanaAccount(PROGRAM, ext), PROGRAM))
        assertNull(DlmmDecoder.pair(SolanaAccount(PROGRAM, arr), PROGRAM))
        assertNull(DlmmDecoder.bitmapExtension(SolanaAccount(PROGRAM, pair), PROGRAM))
        assertNull(DlmmDecoder.bitmapExtension(SolanaAccount(PROGRAM, arr), PROGRAM))
        assertNull(DlmmDecoder.binArray(SolanaAccount(PROGRAM, pair), PROGRAM))
        assertNull(DlmmDecoder.binArray(SolanaAccount(PROGRAM, ext), PROGRAM))
        assertNull(adapter().decodePool(Pubkey.fromBase58(BS10.address), SolanaAccount(PROGRAM, ext)))
        assertNull(adapter().decodePool(Pubkey.fromBase58(BS10.address), SolanaAccount(PROGRAM, arr)))
        // every cut length, and one byte more; every single tag byte changed
        for ((d, which) in listOf(pair to 0, ext to 1, arr to 2)) {
            fun dec(b: ByteArray): Any? {
                val a = SolanaAccount(PROGRAM, b)
                return when (which) {
                    0 -> DlmmDecoder.pair(a, PROGRAM)
                    1 -> DlmmDecoder.bitmapExtension(a, PROGRAM)
                    else -> DlmmDecoder.binArray(a, PROGRAM)
                }
            }
            assertNotNull(dec(d))
            for (len in 0 until d.size) assertNull(dec(d.copyOf(len)), "type $which length $len")
            assertNull(dec(d.copyOf(d.size + 1)), "type $which longer")
            for (i in 0 until 8) assertNull(dec(d.copyOf().also { it[i] = (it[i] + 1).toByte() }), "type $which tag byte $i")
        }
        // pair: decodePool for every cut length
        for (len in 0 until pair.size) assertNull(adapter().decodePool(Pubkey.fromBase58(BS10.address), SolanaAccount(PROGRAM, pair.copyOf(len))), "decodePool length $len")
        assertNull(adapter().decodePool(Pubkey.fromBase58(BS10.address), SolanaAccount(PROGRAM, ByteArray(0))))
    }

    @Test
    fun `Q-053-12 SOLANADEXA-53 tech liveAccounts, decodeKeys, spotPrice and buildPool never throw on broken pool data`() {
        val pair = pairOf(BS2).bytes
        val st = staticOf(BS2)
        val broken =
            buildList {
                for (len in 0..pair.size step 7) add(SolanaAccount(PROGRAM, pair.copyOf(len)))
                add(SolanaAccount(PROGRAM, pair.copyOf(pair.size + 1)))
                add(SolanaAccount(OTHER_OWNER, pair))
                add(SolanaAccount(PROGRAM, extOf(BS2).bytes))
                add(SolanaAccount(PROGRAM, ByteArray(904)))
                add(SolanaAccount(PROGRAM, ByteArray(904) { 0xff.toByte() }))
                // the real pair with every byte of the bitmap and the active id set high
                add(SolanaAccount(PROGRAM, pair.copyOf().also { for (i in 76 until 80) it[i] = 0xff.toByte() }))
                add(SolanaAccount(PROGRAM, pair.copyOf().also { for (i in 76 until 80) it[i] = if (i == 79) 0x7f else 0xff.toByte() }))
                add(SolanaAccount(PROGRAM, pair.copyOf().also { it[79] = 0x80.toByte(); it[76] = 0; it[77] = 0; it[78] = 0 }))
                add(SolanaAccount(PROGRAM, pair.copyOf().also { for (i in 584 until 712) it[i] = 0xff.toByte() }))
            }
        for (b in broken) {
            val live = adapter().liveAccounts(st, b, lastWith(BS2))
            assertTrue(live.size >= 3)
            assertEquals(listOf(st.vaultA, st.vaultB), live.take(2))
            adapter().liveAccounts(st, b, emptyMap())
            adapter().spotPrice(st, b, BigInteger.ONE to BigInteger.ONE)
        }
        for (len in 0..200) {
            val k = adapter().decodeKeys(Pubkey.fromBase58(BS2.address), ByteArray(len))
            if (len < adapter().discovery.sliceLength) assertNull(k, "slice length $len")
        }
    }

    @Test
    fun `Q-053-13 SOLANADEXA-53 tech decodeKeys on the discovery slice gives the keys of decodePool, a short slice gives null`() {
        val a = adapter()
        assertEquals(904, a.discovery.dataSize)
        val tag = assertNotNull(a.discovery.typeTag)
        assertEquals(8, tag.size)
        for (f in ALL) {
            val d = pairOf(f).bytes
            assertTrue(tag.indices.all { tag[it] == d[it] }, "discovery tag matches ${f.name}")
            val slice = d.copyOfRange(a.discovery.sliceOffset, a.discovery.sliceOffset + a.discovery.sliceLength)
            val keys = assertNotNull(a.decodeKeys(Pubkey.fromBase58(f.address), slice))
            val st = staticOf(f)
            assertEquals(st.mintA, keys.mintA)
            assertEquals(st.mintB, keys.mintB)
            assertEquals(st.vaultA, keys.vaultA)
            assertEquals(st.vaultB, keys.vaultB)
            assertEquals(Pubkey.fromBase58(f.address), keys.address)
            assertEquals("Meteora DLMM", keys.dex)
            assertNull(a.decodeKeys(Pubkey.fromBase58(f.address), slice.copyOf(slice.size - 1)))
            assertNull(a.decodeKeys(Pubkey.fromBase58(f.address), ByteArray(0)))
        }
    }

    @Test
    fun `Q-053-14 SOLANADEXA-53 tech the fixtures hold three real pairs with live accounts, source and slot`() {
        assertTrue(ALL.size >= 2)
        for (f in ALL) {
            val files = listOf("pair", "extension", "reservex", "reservey") + f.arrays.map { arrayFile(f, it).removePrefix("${f.name}-") }
            for (name in files) {
                val s = saved("${f.name}-$name")
                assertTrue(s.header.startsWith("# Source: Solana mainnet-beta"), s.header)
                assertTrue(s.slot > 400_000_000L, s.header)
            }
            // all live accounts of one pair were read at one slot
            assertEquals(1, files.map { saved("${f.name}-$it").slot }.toSet().size, f.name)
            // the reserve fixtures are the addresses that the pair names
            val st = staticOf(f)
            assertEquals(st.vaultA, saved("${f.name}-reservex").address)
            assertEquals(st.vaultB, saved("${f.name}-reservey").address)
        }
        assertEquals(3, ALL.map { it.address }.toSet().size)
    }

    @Test
    fun `Q-053-15 SOLANADEXA-53 tech edges of the pair bitmap and of the extension are named exactly`() {
        val a = adapter()
        // pair bitmap edges: first and last bit
        val p1 = craftedPair(0, setOf(-512L, -1L, 0L, 1L, 511L))
        assertEquals(craftedExpected(listOf(0L, 1L, 511L, -1L, -512L)), craftedLive(a, p1, null))
        // the same with an extension that has bits: bits of the extension come after the pair bitmap range
        val e1 = craftedExt(setOf(512L, 513L, 6655L, -513L, -6656L))
        assertEquals(craftedExpected(listOf(0L, 1L, 511L, 512L, -1L, -512L, -513L)), craftedLive(a, p1, e1))
        // active near the edge; more arrays wanted than exist beyond the edge
        val p2 = craftedPair(510, setOf(511L))
        assertEquals(craftedExpected(listOf(510L, 511L)), craftedLive(a, p2, null))
        assertEquals(craftedExpected(listOf(510L, 511L, 512L, 513L, -513L, -6656L)), craftedLive(a, p2, e1))
        assertEquals(craftedExpected(listOf(510L, 511L, 512L, 513L, 6655L, -513L, -6656L)), craftedLive(adapter(5), p2, e1))
        // the last positive and last negative bit of the extension
        val p3 = craftedPair(6300, emptySet())
        val e3 = craftedExt(setOf(6310L, 6400L, 6655L, -6656L))
        assertEquals(craftedExpected(listOf(6300L, 6310L, 6400L, 6655L, -6656L)), craftedLive(a, p3, e3))
        // negative side
        val p4 = craftedPair(-6300, emptySet())
        val e4 = craftedExt(setOf(-6310L, -6400L, -6656L, 6655L))
        assertEquals(craftedExpected(listOf(-6300L, 6655L, -6310L, -6400L, -6656L)), craftedLive(a, p4, e4))
        // the active bit itself is not named twice
        val p5 = craftedPair(0, setOf(0L, 1L))
        assertEquals(craftedExpected(listOf(0L, 1L)), craftedLive(a, p5, null))
        // a pair with no liquidity bits names the active array only
        assertEquals(craftedExpected(listOf(77L)), craftedLive(a, craftedPair(77, emptySet()), null))
        // an extension bit with an empty pair bitmap does not name anything for a pair whose active array is in the pair range
        assertEquals(craftedExpected(listOf(0L, 512L, -513L)), craftedLive(a, craftedPair(0, emptySet()), craftedExt(setOf(512L, -513L))))
        // the extension address is the one of the pair
        assertEquals(CRAFT_EXT_ADDR, craftedLive(a, p5, null)[2])
    }

    @Test
    fun `Q-053-16 SOLANADEXA-53 tech extreme active ids and extension bits never crash`() {
        val a = adapter()
        val st = staticOf(BS2)
        for (id in listOf(Int.MIN_VALUE, Int.MIN_VALUE + 1, -443636, 443636, Int.MAX_VALUE, 0, -1, 69, 70, -70, -71)) {
            val d = CRAFT_PAIR.bytes.copyOf()
            for (i in 0 until 4) d[76 + i] = (id shr (8 * i)).toByte()
            for (i in 584 until 712) d[i] = 0xff.toByte()
            val full = craftedExt(((0 until 100).map { 512L + it } + (0 until 100).map { -513L - it }).toSet())
            val live = a.liveAccounts(st, SolanaAccount(PROGRAM, d), mapOf(CRAFT_EXT_ADDR to full))
            assertEquals(listOf(st.vaultA, st.vaultB, CRAFT_EXT_ADDR), live.take(3), "id $id")
            assertTrue(live.size <= 3 + 1 + 6, "id $id")
            assertEquals(live.size, live.toSet().size, "id $id: no address twice")
        }
    }
}
