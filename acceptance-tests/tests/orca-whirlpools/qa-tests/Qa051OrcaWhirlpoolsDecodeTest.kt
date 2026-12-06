package dexagg.solana.dex.orca.whirlpools.qa051

// QA acceptance tests for SOLANADEXA-51: Orca Whirlpools decode and live accounts (architecture.md 6.4, 6.5, 12).
// Written by QA from the criteria. Expected values come from QA's own reading of the raw bytes of the saved real
// mainnet accounts (offsets of the public Whirlpools program structs), and the expected addresses come from the
// account addresses written in the header line of each fixture file (read from the chain). The product is used only
// through its public API. Every test name starts with its scenario ID. The spec `solanadexa-51-orca-whirlpools.spec.ts`
// copies this file into a clean clone of the commit under test.

import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.orca.whirlpools.OrcaWhirlpoolsAdapter
import dexagg.solana.dex.orca.whirlpools.OrcaWhirlpoolsStatic
import dexagg.solana.dex.orca.whirlpools.WhirlpoolDecoder
import dexagg.solana.dex.pool.SolanaAccount
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail
import dexagg.solana.dex.keys.Network

private val PROGRAM = Pubkey.fromBase58("whirLbMiicVdio4qvUfM5KAg6Ct8VwpYzGff3uctyCc")
private val OTHER_OWNER = Pubkey.fromBase58("TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA")

private class Fx(
    val name: String,
    val address: String,
    val slot: Long,
    val arrays: List<Long>,
    val adaptive: Boolean,
)

private val NORMAL =
    Fx(
        "sol-usdc-ts4",
        "Czfq3xZZDmsdGdUyrNLtRhGc47cXcZtLG4crryfu44zE",
        464672788,
        listOf(-22528L, -22880L, -23232L, -23584L, -23936L, -24288L, -24640L, -24992L, -25344L),
        false,
    )
private val ADAPTIVE =
    Fx(
        "adaptive-ts1",
        "6oFJ2FnsQ89gH2eXgBFEjnKh6YjgwDyvZyxEsRAHWByB",
        464672796,
        listOf(-13288L, -13376L, -13464L),
        true,
    )
private val ALL = listOf(NORMAL, ADAPTIVE)

private class Saved(val header: String, val bytes: ByteArray) {
    /** The account address that the header line names: "... <what> account <address>, owner ..." */
    val address: Pubkey =
        Pubkey.fromBase58(Regex(" account ([1-9A-HJ-NP-Za-km-z]{32,44}), owner ").find(header)?.groupValues?.get(1) ?: fail("no address in: $header"))
}

private fun saved(file: String): Saved {
    val lines =
        object {}.javaClass.getResourceAsStream("/fixtures/orca-whirlpools-$file.b64")?.bufferedReader()?.readLines()
            ?: fail("fixture $file is missing")
    val header = lines.first()
    return Saved(header, Base64.getDecoder().decode(lines.filterNot { it.startsWith("#") || it.isBlank() }.joinToString("")))
}

private fun arrayFile(
    f: Fx,
    start: Long,
) = "${f.name}-tickarray${if (start < 0) "m" else "p"}${Math.abs(start)}"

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

private fun adapter(n: Int? = null) = if (n == null) OrcaWhirlpoolsAdapter(Network.MAINNET) else OrcaWhirlpoolsAdapter(Network.MAINNET, n)

private fun poolOf(f: Fx) = saved("${f.name}-pool")

private fun currentTick(d: ByteArray) = leSigned(d, 81, 4).toInt()

/** QA's own start index list: the array of the current tick, then n up, then n down; spacing 88 ticks per array. */
private fun expectedStarts(
    tick: Int,
    spacing: Int,
    n: Int,
): List<Long> {
    val span = 88L * spacing
    val cur = Math.floorDiv(tick.toLong(), span) * span
    return listOf(cur) + (1..n).map { cur + it * span } + (1..n).map { cur - it * span }
}

private fun arrayAddress(
    f: Fx,
    start: Long,
): Pubkey? = runCatching { saved(arrayFile(f, start)).address }.getOrNull()

class Qa051OrcaWhirlpoolsDecodeTest {
    @Test
    fun `Q-051-1 F-11 AC 1 a real normal pool decodes to the values in its raw bytes`() {
        val s = poolOf(NORMAL)
        val d = s.bytes
        assertEquals(653, d.size)
        val pool = assertNotNull(WhirlpoolDecoder.pool(acc(s), PROGRAM))
        assertEquals(key(d, 8), pool.config)
        assertEquals(le(d, 41, 2).toInt(), pool.tickSpacing)
        assertEquals(4, pool.tickSpacing)
        assertEquals(le(d, 45, 2).toInt(), pool.feeRate)
        assertEquals(le(d, 47, 2).toInt(), pool.protocolFeeRate)
        assertEquals(le(d, 49, 16), pool.liquidity)
        assertEquals(le(d, 65, 16), pool.sqrtPrice)
        assertEquals(currentTick(d), pool.tickCurrentIndex)
        assertEquals(key(d, 101), pool.mintA)
        assertEquals(key(d, 133), pool.vaultA)
        assertEquals(key(d, 181), pool.mintB)
        assertEquals(key(d, 213), pool.vaultB)
        assertTrue(pool.liquidity.signum() > 0 && pool.sqrtPrice.signum() > 0)
        assertFalse(pool.usesAdaptiveFee)
        val st = assertNotNull(adapter().decodePool(s.address, acc(s))) as OrcaWhirlpoolsStatic
        assertEquals(s.address, Pubkey.fromBase58(NORMAL.address))
        assertEquals(s.address, st.address)
        assertEquals(pool.mintA, st.mintA)
        assertEquals(pool.mintB, st.mintB)
        assertEquals(pool.vaultA, st.vaultA)
        assertEquals(pool.vaultB, st.vaultB)
        assertEquals(4, st.tickSpacing)
        assertFalse(st.usesAdaptiveFee)
        // SOL / USDC: mint A is wrapped SOL, mint B is USDC
        assertEquals("So11111111111111111111111111111111111111112", st.mintA.toBase58())
        assertEquals("EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v", st.mintB.toBase58())
    }

    @Test
    fun `Q-051-2 F-11 AC 1 a real adaptive fee pool decodes and is marked adaptive`() {
        val s = poolOf(ADAPTIVE)
        val d = s.bytes
        val pool = assertNotNull(WhirlpoolDecoder.pool(acc(s), PROGRAM))
        assertEquals(1, pool.tickSpacing)
        assertEquals(le(d, 43, 2).toInt(), pool.feeTierIndex)
        assertTrue(pool.feeTierIndex != pool.tickSpacing)
        assertTrue(pool.usesAdaptiveFee)
        assertEquals(le(d, 45, 2).toInt(), pool.feeRate)
        assertEquals(le(d, 49, 16), pool.liquidity)
        assertEquals(le(d, 65, 16), pool.sqrtPrice)
        assertEquals(currentTick(d), pool.tickCurrentIndex)
        assertEquals(key(d, 101), pool.mintA)
        assertEquals(key(d, 213), pool.vaultB)
        val st = assertNotNull(adapter().decodePool(s.address, acc(s))) as OrcaWhirlpoolsStatic
        assertTrue(st.usesAdaptiveFee)
        assertEquals(1, st.tickSpacing)
        assertEquals(pool.feeTierIndex, st.feeTierIndex)
    }

    /** QA's own reading of an array: start index, pool, and for each of 88 ticks (initialized, liquidity net). */
    private fun rawArray(d: ByteArray): Triple<Int, Pubkey, List<Pair<Boolean, BigInteger>>> {
        val tag = d.copyOfRange(0, 8).joinToString("") { "%02x".format(it) }
        val start = leSigned(d, 8, 4).toInt()
        val ticks = ArrayList<Pair<Boolean, BigInteger>>()
        return if (d.size == 9988) {
            for (i in 0 until 88) {
                val b = 12 + i * 113
                ticks += (d[b].toInt() != 0) to leSigned(d, b + 1, 16)
            }
            Triple(start, key(d, 9956), ticks)
        } else {
            // dynamic: 60 byte header, then per tick a flag byte; 1 means 112 more bytes follow
            var p = 60
            for (i in 0 until 88) {
                if (d[p].toInt() == 0) {
                    ticks += false to BigInteger.ZERO
                    p += 1
                } else {
                    ticks += true to leSigned(d, p + 1, 16)
                    p += 113
                }
            }
            assertEquals(d.size, p, "dynamic array $tag size")
            Triple(start, key(d, 12), ticks)
        }
    }

    @Test
    fun `Q-051-3 F-11 AC 1 every real tick array of both formats decodes to the values in its raw bytes`() {
        var fixed = 0
        var dynamic = 0
        var initializedTotal = 0
        for (f in ALL) {
            for (start in f.arrays) {
                val s = saved(arrayFile(f, start))
                val array = assertNotNull(WhirlpoolDecoder.tickArray(acc(s), PROGRAM), "array $start of ${f.name}")
                val (rawStart, rawPool, rawTicks) = rawArray(s.bytes)
                assertEquals(start.toInt(), rawStart)
                assertEquals(rawStart, array.startTickIndex)
                assertEquals(rawPool, array.whirlpool)
                assertEquals(Pubkey.fromBase58(f.address), array.whirlpool)
                assertEquals(88, array.ticks.size)
                assertEquals(s.bytes.size == 9988, !array.dynamic, "format flag of ${f.name} $start")
                if (array.dynamic) dynamic++ else fixed++
                for (i in 0 until 88) {
                    assertEquals(rawTicks[i].first, array.ticks[i].initialized, "initialized $start/$i")
                    if (rawTicks[i].first) assertEquals(rawTicks[i].second, array.ticks[i].liquidityNet, "net $start/$i")
                }
                initializedTotal += array.ticks.count { it.initialized }
            }
        }
        assertTrue(fixed > 0, "no fixed format array in the fixtures")
        assertTrue(dynamic > 0, "no dynamic format array in the fixtures")
        assertTrue(initializedTotal > 0, "no initialized tick in any fixture")
    }

    @Test
    fun `Q-051-4 F-11 AC 1 the real oracle decodes to the values in its raw bytes`() {
        val s = saved("${ADAPTIVE.name}-oracle")
        val d = s.bytes
        assertEquals(254, d.size)
        val o = assertNotNull(WhirlpoolDecoder.oracle(acc(s), PROGRAM))
        assertEquals(Pubkey.fromBase58(ADAPTIVE.address), o.whirlpool)
        assertEquals(key(d, 8), o.whirlpool)
        assertEquals(le(d, 40, 8), o.tradeEnableTimestamp)
        assertEquals(le(d, 48, 2).toInt(), o.constants.filterPeriod)
        assertEquals(le(d, 50, 2).toInt(), o.constants.decayPeriod)
        assertEquals(le(d, 52, 2).toInt(), o.constants.reductionFactor)
        assertEquals(le(d, 54, 4).toLong(), o.constants.adaptiveFeeControlFactor)
        assertEquals(le(d, 58, 4).toLong(), o.constants.maxVolatilityAccumulator)
        assertEquals(le(d, 62, 2).toInt(), o.constants.tickGroupSize)
        assertEquals(le(d, 64, 2).toInt(), o.constants.majorSwapThresholdTicks)
        assertEquals(leSigned(d, 82, 8).toLong(), o.variables.lastReferenceUpdateTimestamp)
        assertEquals(leSigned(d, 90, 8).toLong(), o.variables.lastMajorSwapTimestamp)
        assertEquals(le(d, 98, 4).toLong(), o.variables.volatilityReference)
        assertEquals(leSigned(d, 102, 4).toInt(), o.variables.tickGroupIndexReference)
        assertEquals(le(d, 106, 4).toLong(), o.variables.volatilityAccumulator)
        assertTrue(o.constants.tickGroupSize > 0 && o.constants.adaptiveFeeControlFactor > 0)
    }

    private fun expectedLive(
        f: Fx,
        n: Int,
    ): List<Pubkey> {
        val d = poolOf(f).bytes
        val spacing = le(d, 41, 2).toInt()
        val starts = expectedStarts(currentTick(d), spacing, n)
        val arrays =
            starts.map {
                arrayAddress(f, it) ?: fail("fixture for ${f.name} start $it is missing; the fixtures should cover N = $n")
            }
        val oracle = if (f.adaptive) listOf(saved("${f.name}-oracle").address) else emptyList()
        return listOf(key(d, 133), key(d, 213)) + arrays + oracle
    }

    @Test
    fun `Q-051-5 tech liveAccounts of the normal pool names exactly the expected addresses`() {
        val s = poolOf(NORMAL)
        val a = adapter()
        val st = assertNotNull(a.decodePool(s.address, acc(s)))
        val live = a.liveAccounts(st, acc(s), emptyMap())
        val tick = currentTick(s.bytes)
        val starts = expectedStarts(tick, 4, 3)
        assertTrue(starts.all { it in NORMAL.arrays }, "fixture covers the 7 start indexes $starts")
        // exact set and count: 2 vaults + 7 arrays, no oracle
        assertEquals(9, live.size)
        assertEquals(live.toSet().size, live.size)
        assertEquals(key(s.bytes, 133), live[0])
        assertEquals(key(s.bytes, 213), live[1])
        assertEquals(starts.map { arrayAddress(NORMAL, it)!! }.toSet(), live.drop(2).toSet())
        // the first array is the one of the current tick
        assertEquals(arrayAddress(NORMAL, starts[0]), live[2])
    }

    @Test
    fun `Q-051-6 tech liveAccounts of the adaptive pool names the arrays and the oracle`() {
        val s = poolOf(ADAPTIVE)
        val oracle = saved("${ADAPTIVE.name}-oracle").address
        val one = adapter(1)
        val st = assertNotNull(one.decodePool(s.address, acc(s)))
        val live1 = one.liveAccounts(st, acc(s), emptyMap())
        assertEquals(expectedLive(ADAPTIVE, 1).toSet(), live1.toSet())
        assertEquals(6, live1.size)
        assertEquals(oracle, live1.last())
        val three = adapter()
        val live3 = three.liveAccounts(three.decodePool(s.address, acc(s))!!, acc(s), emptyMap())
        assertEquals(2 + 7 + 1, live3.size)
        assertEquals(live3.size, live3.toSet().size)
        assertTrue(live3.containsAll(live1), "the N = 3 list holds the N = 1 list")
        assertEquals(1, live3.count { it == oracle })
        val starts = expectedStarts(currentTick(s.bytes), 1, 1)
        assertEquals(setOf(-13376L, -13288L, -13464L), starts.toSet())
    }

    @Test
    fun `Q-051-7 tech N is a constructor value with default 3 and changes the number of arrays`() {
        val s = poolOf(NORMAL)
        val count = { a: OrcaWhirlpoolsAdapter -> a.liveAccounts(a.decodePool(s.address, acc(s))!!, acc(s), emptyMap()).size }
        assertEquals(2 + 7, count(adapter()))
        assertEquals(count(adapter()), count(adapter(3)))
        assertEquals(2 + 1, count(adapter(0)))
        assertEquals(2 + 3, count(adapter(1)))
        assertEquals(2 + 5, count(adapter(2)))
        assertEquals(2 + 9, count(adapter(4)))
        val live0 = adapter(0).liveAccounts(adapter().decodePool(s.address, acc(s))!!, acc(s), emptyMap())
        assertEquals(key(s.bytes, 133), live0[0])
        assertEquals(key(s.bytes, 213), live0[1])
        // all of N = 0 is inside N = 1 inside N = 3 (same current array)
        assertTrue(adapter(3).liveAccounts(adapter().decodePool(s.address, acc(s))!!, acc(s), emptyMap()).containsAll(live0))
    }

    @Test
    fun `Q-051-8 tech wrong owner data gives null from every decoder and from decodePool`() {
        val a = adapter()
        for (f in ALL) {
            val p = poolOf(f)
            assertNull(WhirlpoolDecoder.pool(acc(p, OTHER_OWNER), PROGRAM))
            assertNull(a.decodePool(p.address, acc(p, OTHER_OWNER)))
            assertNull(a.decodePool(p.address, acc(p, Pubkey.fromBase58("11111111111111111111111111111111"))))
            for (start in f.arrays) assertNull(WhirlpoolDecoder.tickArray(acc(saved(arrayFile(f, start)), OTHER_OWNER), PROGRAM))
        }
        assertNull(WhirlpoolDecoder.oracle(acc(saved("${ADAPTIVE.name}-oracle"), OTHER_OWNER), PROGRAM))
        // a vault (token account) is not a pool, whoever owns it
        val vault = saved("${NORMAL.name}-vaulta")
        assertNull(a.decodePool(vault.address, acc(vault)))
        assertNull(a.decodePool(vault.address, acc(vault, OTHER_OWNER)))
    }

    private fun mutations(bytes: ByteArray): List<Pair<String, ByteArray>> {
        val out = ArrayList<Pair<String, ByteArray>>()
        out += "empty" to ByteArray(0)
        for (cut in listOf(1, 7, 8, 9, 40, 100, bytes.size / 2, bytes.size - 2, bytes.size - 1)) {
            if (cut in 0 until bytes.size) out += "cut to $cut" to bytes.copyOf(cut)
        }
        out += "one byte more" to bytes + byteArrayOf(0)
        out += "wrong tag" to bytes.copyOf().also { it[0] = (it[0] + 1).toByte() }
        out += "wrong tag last" to bytes.copyOf().also { it[7] = (it[7] + 1).toByte() }
        out += "zeros" to ByteArray(bytes.size)
        return out
    }

    @Test
    fun `Q-051-9 tech cut, longer, or wrong-tag data gives null and never a crash`() {
        val a = adapter()
        for (f in ALL) {
            val p = poolOf(f)
            for ((label, data) in mutations(p.bytes)) {
                val account = SolanaAccount(PROGRAM, data)
                assertNull(WhirlpoolDecoder.pool(account, PROGRAM), "pool $label")
                assertNull(a.decodePool(p.address, account), "decodePool $label")
            }
            for (start in f.arrays) {
                val s = saved(arrayFile(f, start))
                // fixed format has an exact size; every cut of any array must not crash
                for ((label, data) in mutations(s.bytes)) {
                    val r = runCatching { WhirlpoolDecoder.tickArray(SolanaAccount(PROGRAM, data), PROGRAM) }
                    assertTrue(r.isSuccess, "tick array ${f.name} $start $label threw ${r.exceptionOrNull()}")
                    if (label.startsWith("cut") || label == "empty" || label.startsWith("wrong tag") || label == "zeros") {
                        assertNull(r.getOrNull(), "tick array ${f.name} $start $label")
                    }
                }
            }
        }
        for ((label, data) in mutations(saved("${ADAPTIVE.name}-oracle").bytes)) {
            val r = runCatching { WhirlpoolDecoder.oracle(SolanaAccount(PROGRAM, data), PROGRAM) }
            assertTrue(r.isSuccess, "oracle $label threw ${r.exceptionOrNull()}")
            assertNull(r.getOrNull(), "oracle $label")
        }
        // a pool is not a tick array or oracle and the other way round
        assertNull(WhirlpoolDecoder.tickArray(acc(poolOf(NORMAL)), PROGRAM))
        assertNull(WhirlpoolDecoder.oracle(acc(poolOf(NORMAL)), PROGRAM))
        assertNull(WhirlpoolDecoder.pool(acc(saved(arrayFile(NORMAL, NORMAL.arrays[0]))), PROGRAM))
        assertNull(WhirlpoolDecoder.oracle(acc(saved(arrayFile(NORMAL, NORMAL.arrays[0]))), PROGRAM))
        assertNull(WhirlpoolDecoder.pool(acc(saved("${ADAPTIVE.name}-oracle")), PROGRAM))
        assertNull(WhirlpoolDecoder.tickArray(acc(saved("${ADAPTIVE.name}-oracle")), PROGRAM))
    }

    @Test
    fun `Q-051-10 tech a cut dynamic tick array at every length gives null or a result, never a crash`() {
        val dynamicFile =
            ALL.flatMap { f -> f.arrays.map { f to it } }
                .map { (f, s) -> saved(arrayFile(f, s)) }
                .firstOrNull { it.bytes.size != 9988 } ?: fail("no dynamic array fixture")
        val d = dynamicFile.bytes
        for (cut in 0 until d.size step 7) {
            val r = runCatching { WhirlpoolDecoder.tickArray(SolanaAccount(PROGRAM, d.copyOf(cut)), PROGRAM) }
            assertTrue(r.isSuccess, "cut $cut threw ${r.exceptionOrNull()}")
            assertNull(r.getOrNull(), "cut $cut gave an array")
        }
        // a bad tick flag in a dynamic array
        val bad = d.copyOf().also { it[60] = 7 }
        assertTrue(runCatching { WhirlpoolDecoder.tickArray(SolanaAccount(PROGRAM, bad), PROGRAM) }.isSuccess)
    }

    @Test
    fun `Q-051-11 tech liveAccounts, decodeKeys, spotPrice and buildPool never throw on broken pool data`() {
        val a = adapter()
        val p = poolOf(ADAPTIVE)
        val st = assertNotNull(a.decodePool(p.address, acc(p)))
        for ((label, data) in mutations(p.bytes)) {
            val broken = SolanaAccount(PROGRAM, data)
            val r = runCatching { a.liveAccounts(st, broken, emptyMap()) }
            assertTrue(r.isSuccess, "liveAccounts $label threw ${r.exceptionOrNull()}")
            val live = r.getOrThrow()
            assertTrue(live.size >= 2 && live[0] == st.vaultA && live[1] == st.vaultB, "liveAccounts $label")
        }
        assertTrue(runCatching { a.liveAccounts(st, SolanaAccount(OTHER_OWNER, p.bytes), emptyMap()) }.isSuccess)
        // spacing 0 in the pool account must not divide by zero
        val zero = p.bytes.copyOf().also { it[41] = 0; it[42] = 0 }
        assertTrue(runCatching { a.liveAccounts(st, SolanaAccount(PROGRAM, zero), emptyMap()) }.isSuccess)
        for (len in listOf(0, 1, 31, 32, 100, 1000)) {
            assertTrue(runCatching { a.decodeKeys(p.address, ByteArray(len)) }.isSuccess, "decodeKeys $len")
        }
    }

    @Test
    fun `Q-051-12 tech decodeKeys on the discovery slice gives the keys of decodePool, a short slice gives null`() {
        val a = adapter()
        assertEquals(PROGRAM, a.programId)
        assertEquals("Orca Whirlpools", a.dexName)
        assertEquals(653, a.discovery.dataSize)
        val tag = assertNotNull(a.discovery.typeTag)
        for (f in ALL) {
            val p = poolOf(f)
            assertTrue(p.bytes.copyOf(8).contentEquals(tag), "discovery tag matches the real pool")
            assertEquals(p.bytes.size, a.discovery.dataSize)
            val slice = p.bytes.copyOfRange(a.discovery.sliceOffset, a.discovery.sliceOffset + a.discovery.sliceLength)
            val keys = assertNotNull(a.decodeKeys(p.address, slice))
            val st = assertNotNull(a.decodePool(p.address, acc(p)))
            assertEquals(st.address, keys.address)
            assertEquals(st.mintA, keys.mintA)
            assertEquals(st.mintB, keys.mintB)
            assertEquals(st.vaultA, keys.vaultA)
            assertEquals(st.vaultB, keys.vaultB)
            assertEquals(a.dexName, keys.dex)
            assertNull(a.decodeKeys(p.address, slice.copyOf(slice.size - 1)))
            assertNull(a.decodeKeys(p.address, ByteArray(0)))
        }
    }

    @Test
    fun `Q-051-13 tech the fixtures hold two real pools, one adaptive, each with live accounts, source and slot`() {
        assertEquals(2, ALL.size)
        for (f in ALL) {
            val files = mutableListOf("${f.name}-pool", "${f.name}-vaulta", "${f.name}-vaultb")
            files += f.arrays.map { arrayFile(f, it) }
            if (f.adaptive) files += "${f.name}-oracle"
            for (file in files) {
                val s = saved(file)
                assertTrue(s.header.startsWith("# Source: Solana mainnet-beta"), "source in $file")
                val slot = Regex("slot (\\d+)").find(s.header)?.groupValues?.get(1)?.toLong()
                assertEquals(f.slot, slot, "slot in $file")
                assertTrue(s.bytes.isNotEmpty())
            }
            // the vaults are the vault keys of the pool
            val p = poolOf(f)
            assertEquals(key(p.bytes, 133), saved("${f.name}-vaulta").address)
            assertEquals(key(p.bytes, 213), saved("${f.name}-vaultb").address)
            assertEquals(Pubkey.fromBase58(f.address), p.address)
        }
        // one pool with an adaptive fee exists on mainnet and is saved
        val adaptivePool = assertNotNull(WhirlpoolDecoder.pool(acc(poolOf(ADAPTIVE)), PROGRAM))
        assertTrue(adaptivePool.usesAdaptiveFee)
    }

    @Test
    fun `Q-051-14 tech a pool at the edge of the tick range names only arrays of the program and never crashes`() {
        val a = adapter()
        val p = poolOf(NORMAL)
        val st = assertNotNull(a.decodePool(p.address, acc(p)))
        for (tick in listOf(-443636, 443636, 0, -1, 1)) {
            val bytes = p.bytes.copyOf()
            ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).putInt(81, tick)
            val live = a.liveAccounts(st, SolanaAccount(PROGRAM, bytes), emptyMap())
            assertTrue(live.size in 4..9, "tick $tick gave ${live.size} accounts")
            assertEquals(live.size, live.toSet().size)
            assertTrue(live.take(2) == listOf(st.vaultA, st.vaultB))
        }
    }
}
