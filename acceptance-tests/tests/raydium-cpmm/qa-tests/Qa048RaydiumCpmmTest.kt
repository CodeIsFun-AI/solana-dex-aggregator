package dexagg.solana.dex.raydium.cpmm.qa048

// QA acceptance tests for SOLANADEXA-48: Raydium CPMM adapter (architecture.md 6.4, 6.5, 6.6; SOLANADEXA-11 AC 1,
// SOLANADEXA-13 AC 1 and AC 8). Written by QA from the criteria. They use only the public API of `solana-dex`
// (RaydiumCpmmAdapter as a DexAdapter, SolanaPool, BuildContext). Expected numbers come from QA's own BigInteger
// formula of "swap base input", not from the product code. Expected keys come from the saved vault accounts and the
// fixture headers, not from the pool layout. The spec `solanadexa-48-raydium-cpmm.spec.ts` copies this file into a
// clean clone of the commit under test and runs it there. Every test name starts with its scenario ID.

import dexagg.core.market.QuoteResult
import dexagg.solana.dex.keys.ProgramIds
import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.pool.BuildContext
import dexagg.solana.dex.pool.BuildResult
import dexagg.solana.dex.pool.DexAdapter
import dexagg.solana.dex.pool.SolanaAccount
import dexagg.solana.dex.pool.SolanaPool
import dexagg.solana.dex.token.MintData
import dexagg.solana.dex.token.TransferFee
import dexagg.solana.dex.token.TransferFeeConfig
import java.io.File
import java.math.BigInteger
import java.time.Instant
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail
import dexagg.solana.dex.keys.Network

private val ADAPTER: DexAdapter = dexagg.solana.dex.raydium.cpmm.RaydiumCpmmAdapter(Network.MAINNET)
private val PROGRAM = Pubkey.fromBase58("CPMMoo8L3F4NbTegBCKVNunggL7H1ZpdTHKxQB5qKP1C")
private val OTHER_OWNER = Pubkey.fromBase58("11111111111111111111111111111111")
private val NOW = Instant.parse("2026-11-02T10:00:00Z")
private val U64_MAX = BigInteger("18446744073709551615")
private val MILLION = BigInteger.valueOf(1_000_000)

// Offsets of the PoolState and AmmConfig of raydium-cp-swap, written by QA from the program source.
private const val P_STATUS = 329
private const val P_PROTOCOL_0 = 341
private const val P_PROTOCOL_1 = 349
private const val P_FUND_0 = 357
private const val P_FUND_1 = 365
private const val P_OPEN_TIME = 373
private const val P_CREATOR_FEE_ON = 389
private const val P_ENABLE_CREATOR_FEE = 390
private const val P_CREATOR_0 = 397
private const val P_CREATOR_1 = 405
private const val C_TRADE_RATE = 12
private const val C_CREATOR_RATE = 108

private val FIXTURES = listOf("sol-useless", "sol-ego")

private fun resource(name: String): String =
    object {}.javaClass.getResourceAsStream("/fixtures/$name.b64")?.bufferedReader()?.readText()
        ?: fail("fixture $name is missing")

private fun fixture(name: String): ByteArray =
    Base64.getDecoder().decode(resource(name).lines().filter { !it.startsWith("#") }.joinToString("").trim())

private fun headerAddress(name: String): Pubkey =
    Pubkey.fromBase58(Regex("address (\\w+)").find(resource(name).lines().first())!!.groupValues[1])

private fun u64At(data: ByteArray, offset: Int): BigInteger = BigInteger(1, ByteArray(8) { data[offset + 7 - it] })

private fun putU64(data: ByteArray, offset: Int, value: BigInteger) {
    for (i in 0 until 8) data[offset + i] = value.shiftRight(8 * i).toInt().and(0xff).toByte()
}

private fun putU64(data: ByteArray, offset: Int, value: Long) = putU64(data, offset, BigInteger.valueOf(value))

private class Fx(val name: String) {
    val address = headerAddress("raydium-cpmm-$name-pool")
    val pool = fixture("raydium-cpmm-$name-pool")
    val config = fixture("raydium-cpmm-$name-config")
    val configAddress = headerAddress("raydium-cpmm-$name-config")
    val vault0Address = headerAddress("raydium-cpmm-$name-vault0")
    val vault1Address = headerAddress("raydium-cpmm-$name-vault1")
    val vault0 = fixture("raydium-cpmm-$name-vault0")
    val vault1 = fixture("raydium-cpmm-$name-vault1")
    val mint0 = Pubkey.fromBytes(vault0.copyOfRange(0, 32))
    val mint1 = Pubkey.fromBytes(vault1.copyOfRange(0, 32))
}

private fun noFee() = MintData(6, null, null)

private fun context(a: MintData = noFee(), b: MintData = noFee(), chainTime: Instant = NOW) =
    BuildContext(epoch = 700, chainTime = chainTime, dataTime = NOW, mintDataA = a, mintDataB = b)

private fun acc(data: ByteArray, owner: Pubkey = PROGRAM) = SolanaAccount(owner, data)

/** QA's own "swap base input" of raydium-cp-swap. Rates are per 1,000,000. Fees are rounded up, output down. */
private fun oracle(
    reserveIn: BigInteger,
    reserveOut: BigInteger,
    amountIn: BigInteger,
    tradeRate: BigInteger,
    creatorRate: BigInteger,
    creatorOnInput: Boolean,
): BigInteger {
    fun ceil(x: BigInteger, rate: BigInteger) = (x * rate + MILLION - BigInteger.ONE) / MILLION
    val inLess = if (creatorOnInput) amountIn - ceil(amountIn, tradeRate + creatorRate) else amountIn - ceil(amountIn, tradeRate)
    val gross = inLess * reserveOut / (reserveIn + inLess)
    return if (creatorOnInput) gross else gross - ceil(gross, creatorRate)
}

/** What QA expects, from the bytes of the accounts (not from the product). */
private class Built(
    val pool: SolanaPool,
    val reserve0: BigInteger,
    val reserve1: BigInteger,
    val tradeRate: BigInteger,
    val creatorRate: BigInteger,
    val mode: Int,
)

private fun Built.expected(zeroToOne: Boolean, amount: BigInteger): BigInteger {
    val onInput = when (mode) {
        0 -> true
        1 -> zeroToOne
        else -> !zeroToOne
    }
    return if (zeroToOne) oracle(reserve0, reserve1, amount, tradeRate, creatorRate, onInput) else oracle(reserve1, reserve0, amount, tradeRate, creatorRate, onInput)
}

private fun Built.quoteOut(zeroToOne: Boolean, amount: BigInteger): BigInteger {
    val result = pool.quote(if (zeroToOne) pool.tokenA else pool.tokenB, amount)
    return (result as? QuoteResult.Filled ?: fail("expected Filled, got $result")).amountOut
}

private fun buildResult(
    fx: Fx,
    pool: ByteArray = fx.pool,
    config: ByteArray = fx.config,
    ctx: BuildContext = context(),
    vault0: ByteArray = fx.vault0,
    vault1: ByteArray = fx.vault1,
): BuildResult {
    val account = acc(pool)
    val static = assertNotNull(ADAPTER.decodePool(fx.address, account), "pool ${fx.name} must decode")
    val accounts =
        mapOf(
            static.vaultA to acc(vault0, ProgramIds.SPL_TOKEN),
            static.vaultB to acc(vault1, ProgramIds.SPL_TOKEN),
            fx.configAddress to acc(config),
        )
    return ADAPTER.buildPool(static, account, accounts, ctx)
}

private fun build(fx: Fx, pool: ByteArray = fx.pool, config: ByteArray = fx.config, ctx: BuildContext = context()): Built {
    val result = buildResult(fx, pool, config, ctx)
    val built = result as? BuildResult.Built ?: fail("build failed: $result")
    fun owed(p: Int, f: Int, c: Int) = u64At(pool, p) + u64At(pool, f) + u64At(pool, c)
    val enabled = pool[P_ENABLE_CREATOR_FEE].toInt() == 1
    return Built(
        built.pool,
        u64At(fx.vault0, 64) - owed(P_PROTOCOL_0, P_FUND_0, P_CREATOR_0),
        u64At(fx.vault1, 64) - owed(P_PROTOCOL_1, P_FUND_1, P_CREATOR_1),
        u64At(config, C_TRADE_RATE),
        if (enabled) u64At(config, C_CREATOR_RATE) else BigInteger.ZERO,
        pool[P_CREATOR_FEE_ON].toInt(),
    )
}

private val AMOUNTS: List<BigInteger> =
    listOf(1L, 2L, 3L, 7L, 10L, 99L, 100L, 399L, 400L, 401L, 1_000L, 12_345L, 1_000_000L, 999_999_999L, 1_000_000_000_000L)
        .map { BigInteger.valueOf(it) } + listOf(BigInteger.TEN.pow(15), BigInteger.TEN.pow(18), U64_MAX)

private fun transferFeeMint() =
    MintData(
        6,
        TransferFeeConfig(
            TransferFee(BigInteger.ZERO, BigInteger("1000000000000"), 100),
            TransferFee(BigInteger.ZERO, BigInteger("1000000000000"), 100),
        ),
        null,
    )

class Qa048RaydiumCpmmTest {
    @Test
    fun `Q-048-1 F-11 AC 1 real pools decode with their mints, vaults and AmmConfig`() {
        for (name in FIXTURES) {
            val fx = Fx(name)
            val static = assertNotNull(ADAPTER.decodePool(fx.address, acc(fx.pool)), name)
            assertEquals(fx.address, static.address, name)
            assertEquals(fx.mint0, static.mintA, name)
            assertEquals(fx.mint1, static.mintB, name)
            assertEquals(fx.vault0Address, static.vaultA, name)
            assertEquals(fx.vault1Address, static.vaultB, name)
            val live = ADAPTER.liveAccounts(static, acc(fx.pool), emptyMap())
            assertEquals(setOf(fx.vault0Address, fx.vault1Address, fx.configAddress), live.toSet(), name)
            assertEquals(3, live.size, name)
        }
    }

    @Test
    fun `Q-048-2 F-11 AC 1 a pool is built from the real accounts`() {
        for (name in FIXTURES) {
            val fx = Fx(name)
            val built = build(fx)
            assertEquals("Raydium CPMM", built.pool.dex)
            assertEquals(fx.address.toBase58(), built.pool.id.address)
            assertEquals(fx.mint0.toBase58(), built.pool.tokenA.address)
            assertEquals(fx.mint1.toBase58(), built.pool.tokenB.address)
            assertTrue(built.reserve0.signum() > 0 && built.reserve1.signum() > 0)
        }
    }

    @Test
    fun `Q-048-3 6-4 adapter facts and discovery filter`() {
        assertEquals("Raydium CPMM", ADAPTER.dexName)
        assertEquals(PROGRAM, ADAPTER.programId)
        assertEquals(637, ADAPTER.discovery.dataSize)
        val tag = assertNotNull(ADAPTER.discovery.typeTag)
        assertEquals(8, tag.size)
        for (name in FIXTURES) assertTrue(tag.contentEquals(fixture("raydium-cpmm-$name-pool").copyOf(8)), name)
        assertTrue(ADAPTER.discovery.sliceOffset + ADAPTER.discovery.sliceLength <= 637)
    }

    @Test
    fun `Q-048-4 6-4 decodeKeys on the discovery slice gives the same keys as decodePool`() {
        for (name in FIXTURES) {
            val fx = Fx(name)
            val d = ADAPTER.discovery
            val slice = fx.pool.copyOfRange(d.sliceOffset, d.sliceOffset + d.sliceLength)
            val keys = assertNotNull(ADAPTER.decodeKeys(fx.address, slice), name)
            val static = assertNotNull(ADAPTER.decodePool(fx.address, acc(fx.pool)), name)
            assertEquals(static.mintA, keys.mintA)
            assertEquals(static.mintB, keys.mintB)
            assertEquals(static.vaultA, keys.vaultA)
            assertEquals(static.vaultB, keys.vaultB)
            assertEquals(fx.address, keys.address)
            assertEquals("Raydium CPMM", keys.dex)
            assertNull(ADAPTER.decodeKeys(fx.address, slice.copyOf(slice.size - 1)))
            assertNull(ADAPTER.decodeKeys(fx.address, ByteArray(0)))
        }
    }

    @Test
    fun `Q-048-5 F-13 AC 1 quotes of real pools in both directions equal the QA formula`() {
        for (name in FIXTURES) {
            val built = build(Fx(name))
            for (amount in AMOUNTS) for (z in listOf(true, false)) {
                assertEquals(built.expected(z, amount), built.quoteOut(z, amount), "$name zeroToOne=$z in=$amount")
            }
        }
    }

    @Test
    fun `Q-048-6 F-13 AC 1 trade fee is rounded up and output down with other fee rates`() {
        for (rate in listOf(0L, 1L, 3L, 333L, 2500L, 10000L, 30000L, 999_999L)) {
            val fx = Fx("sol-useless")
            val config = fx.config.copyOf()
            putU64(config, C_TRADE_RATE, rate)
            val built = build(fx, config = config)
            for (amount in AMOUNTS) for (z in listOf(true, false)) {
                assertEquals(built.expected(z, amount), built.quoteOut(z, amount), "rate $rate zeroToOne=$z in=$amount")
            }
        }
    }

    @Test
    fun `Q-048-7 6-5 reserves are the vault amounts minus protocol, fund and creator fees owed`() {
        for (name in FIXTURES) {
            val fx = Fx(name)
            val pool = fx.pool.copyOf()
            val v0 = u64At(fx.vault0, 64)
            val v1 = u64At(fx.vault1, 64)
            putU64(pool, P_PROTOCOL_0, v0 / BigInteger.TEN)
            putU64(pool, P_FUND_0, v0 / BigInteger.valueOf(7))
            putU64(pool, P_CREATOR_0, v0 / BigInteger.valueOf(5))
            putU64(pool, P_PROTOCOL_1, v1 / BigInteger.valueOf(9))
            putU64(pool, P_FUND_1, v1 / BigInteger.valueOf(11))
            putU64(pool, P_CREATOR_1, v1 / BigInteger.valueOf(13))
            val built = build(fx, pool)
            assertTrue(built.reserve0 < v0 && built.reserve1 < v1)
            for (amount in AMOUNTS) for (z in listOf(true, false)) {
                assertEquals(built.expected(z, amount), built.quoteOut(z, amount), "$name zeroToOne=$z in=$amount")
            }
        }
    }

    @Test
    fun `Q-048-8 6-5 creator fee modes follow the program in both directions`() {
        for (mode in 0..2) for (rate in listOf(500L, 5000L)) {
            val fx = Fx("sol-ego")
            val pool = fx.pool.copyOf()
            pool[P_CREATOR_FEE_ON] = mode.toByte()
            pool[P_ENABLE_CREATOR_FEE] = 1
            val config = fx.config.copyOf()
            putU64(config, C_CREATOR_RATE, rate)
            val built = build(fx, pool, config)
            assertEquals(BigInteger.valueOf(rate), built.creatorRate)
            for (amount in AMOUNTS) for (z in listOf(true, false)) {
                assertEquals(built.expected(z, amount), built.quoteOut(z, amount), "mode $mode rate $rate zeroToOne=$z in=$amount")
            }
        }
    }

    @Test
    fun `Q-048-9 6-5 creator fee switched off gives no creator fee even with a rate in the config`() {
        val fx = Fx("sol-ego")
        val config = fx.config.copyOf()
        putU64(config, C_CREATOR_RATE, 5000)
        val pool = fx.pool.copyOf()
        pool[P_ENABLE_CREATOR_FEE] = 0
        pool[P_CREATOR_FEE_ON] = 1
        val built = build(fx, pool, config)
        assertEquals(BigInteger.ZERO, built.creatorRate)
        for (amount in AMOUNTS) for (z in listOf(true, false)) {
            assertEquals(built.expected(z, amount), built.quoteOut(z, amount), "zeroToOne=$z in=$amount")
        }
    }

    @Test
    fun `Q-048-10 6-5 any amount can be taken, no NotEnoughLiquidity`() {
        for (name in FIXTURES) {
            val built = build(Fx(name))
            for (z in listOf(true, false)) {
                val out = built.pool.quote(if (z) built.pool.tokenA else built.pool.tokenB, U64_MAX)
                assertTrue(out is QuoteResult.Filled, "got $out")
            }
        }
    }

    @Test
    fun `Q-048-11 F-13 AC 8 a transfer fee mint on the output is taken after the pool math`() {
        val fx = Fx("sol-useless")
        val plain = build(fx)
        val withFee = build(fx, ctx = context(b = transferFeeMint()))
        for (amount in listOf(1_000_000L, 5_000_000_000L, 1_000_000_000_000L).map { BigInteger.valueOf(it) }) {
            val gross = plain.expected(true, amount)
            val fee = ((gross * BigInteger.valueOf(100) + BigInteger.valueOf(9999)) / BigInteger.valueOf(10000)).min(BigInteger("1000000000000"))
            assertEquals(gross - fee, withFee.quoteOut(true, amount), "in=$amount")
        }
    }

    @Test
    fun `Q-048-12 F-13 AC 8 a transfer fee mint on the input is taken before the pool math`() {
        val fx = Fx("sol-useless")
        val plain = build(fx)
        val withFee = build(fx, ctx = context(a = transferFeeMint()))
        val amount = BigInteger.valueOf(2_000_000_000L)
        val fee = (amount * BigInteger.valueOf(100) + BigInteger.valueOf(9999)) / BigInteger.valueOf(10000)
        assertEquals(plain.expected(true, amount - fee), withFee.quoteOut(true, amount))
    }

    @Test
    fun `Q-048-13 technical a pool not open yet by chain time is a build failure`() {
        val fx = Fx("sol-useless")
        val pool = fx.pool.copyOf()
        val open = NOW.epochSecond
        putU64(pool, P_OPEN_TIME, open + 1)
        val failed = buildResult(fx, pool)
        assertTrue(failed is BuildResult.Failed, "got $failed")
        putU64(pool, P_OPEN_TIME, open + 86_400)
        assertTrue(buildResult(fx, pool) is BuildResult.Failed)
        putU64(pool, P_OPEN_TIME, U64_MAX)
        assertTrue(buildResult(fx, pool) is BuildResult.Failed)
        // The pool is open when the chain time is the open time or later (the program fails only when time < open_time).
        putU64(pool, P_OPEN_TIME, open)
        assertTrue(buildResult(fx, pool) is BuildResult.Built)
        // The decision uses the chain time of the context, not the wall clock.
        putU64(pool, P_OPEN_TIME, open + 1)
        assertTrue(buildResult(fx, pool, ctx = context(chainTime = NOW.plusSeconds(1))) is BuildResult.Built)
        assertTrue(buildResult(fx, pool, ctx = context(chainTime = NOW.minusSeconds(100_000))) is BuildResult.Failed)
    }

    @Test
    fun `Q-048-14 6-4 a pool with the swap status bit off is a build failure`() {
        val fx = Fx("sol-useless")
        assertTrue(buildResult(fx) is BuildResult.Built, "the fixture pool can swap")
        // Status bits of the program: 1 deposit off, 2 withdraw off, 4 swap off.
        for (status in listOf(4, 5, 6, 7, 12, 255)) {
            val pool = fx.pool.copyOf()
            pool[P_STATUS] = status.toByte()
            assertTrue(buildResult(fx, pool) is BuildResult.Failed, "status $status")
        }
        for (status in listOf(0, 1, 2, 3)) {
            val pool = fx.pool.copyOf()
            pool[P_STATUS] = status.toByte()
            assertTrue(buildResult(fx, pool) is BuildResult.Built, "status $status")
        }
    }

    @Test
    fun `Q-048-15 technical wrong owner, wrong tag and cut data never crash`() {
        val fx = Fx("sol-useless")
        val good = assertNotNull(ADAPTER.decodePool(fx.address, acc(fx.pool)))
        val accounts =
            mapOf(
                good.vaultA to acc(fx.vault0, ProgramIds.SPL_TOKEN),
                good.vaultB to acc(fx.vault1, ProgramIds.SPL_TOKEN),
                fx.configAddress to acc(fx.config),
            )
        assertNull(ADAPTER.decodePool(fx.address, acc(fx.pool, OTHER_OWNER)))
        assertNull(ADAPTER.decodePool(fx.address, acc(fx.pool, ProgramIds.SPL_TOKEN)))
        assertTrue(ADAPTER.buildPool(good, acc(fx.pool, OTHER_OWNER), accounts, context()) is BuildResult.Failed)
        val badTag = fx.pool.copyOf()
        badTag[0] = (badTag[0] + 1).toByte()
        assertNull(ADAPTER.decodePool(fx.address, acc(badTag)))
        assertTrue(ADAPTER.buildPool(good, acc(badTag), accounts, context()) is BuildResult.Failed)
        // The AmmConfig account (236 bytes, other tag) of the same program is not a pool.
        assertNull(ADAPTER.decodePool(fx.configAddress, acc(fx.config)))
        for (size in listOf(0, 1, 7, 8, 100, 329, 330, 400, 636, 638, 700, 1500)) {
            val changed = fx.pool.copyOf(size)
            assertNull(ADAPTER.decodePool(fx.address, acc(changed)), "size $size")
            assertTrue(ADAPTER.buildPool(good, acc(changed), accounts, context()) is BuildResult.Failed, "size $size")
            ADAPTER.liveAccounts(good, acc(changed), emptyMap())
        }
    }

    @Test
    fun `Q-048-16 technical a missing, wrong or cut AmmConfig is a build failure`() {
        val fx = Fx("sol-useless")
        val account = acc(fx.pool)
        val good = assertNotNull(ADAPTER.decodePool(fx.address, account))
        val v0 = acc(fx.vault0, ProgramIds.SPL_TOKEN)
        val v1 = acc(fx.vault1, ProgramIds.SPL_TOKEN)
        val badTag = fx.config.copyOf().also { it[0] = (it[0] + 1).toByte() }
        val configs =
            mapOf(
                "missing key" to emptyMap<Pubkey, SolanaAccount?>(),
                "null account" to mapOf(fx.configAddress to null),
                "wrong owner" to mapOf(fx.configAddress to acc(fx.config, OTHER_OWNER)),
                "wrong tag" to mapOf(fx.configAddress to acc(badTag)),
                "empty" to mapOf(fx.configAddress to acc(ByteArray(0))),
                "cut" to mapOf(fx.configAddress to acc(fx.config.copyOf(100))),
                "cut 235" to mapOf(fx.configAddress to acc(fx.config.copyOf(235))),
            )
        for ((name, extra) in configs) {
            val accounts = mapOf<Pubkey, SolanaAccount?>(good.vaultA to v0, good.vaultB to v1) + extra
            val result = ADAPTER.buildPool(good, account, accounts, context())
            assertTrue(result is BuildResult.Failed, "$name: $result")
        }
    }

    @Test
    fun `Q-048-17 technical bad vaults give a build failure and no crash`() {
        val fx = Fx("sol-useless")
        val account = acc(fx.pool)
        val good = assertNotNull(ADAPTER.decodePool(fx.address, account))
        val v0 = acc(fx.vault0, ProgramIds.SPL_TOKEN)
        val v1 = acc(fx.vault1, ProgramIds.SPL_TOKEN)
        val config = acc(fx.config)
        val cases =
            mapOf(
                "missing vault 0" to mapOf(good.vaultA to null, good.vaultB to v1),
                "missing vault 1" to mapOf(good.vaultA to v0, good.vaultB to null),
                "no vaults" to emptyMap(),
                "empty data" to mapOf(good.vaultA to acc(ByteArray(0), ProgramIds.SPL_TOKEN), good.vaultB to v1),
                "cut data" to mapOf(good.vaultA to acc(fx.vault0.copyOf(70), ProgramIds.SPL_TOKEN), good.vaultB to v1),
                "wrong owner" to mapOf(good.vaultA to acc(fx.vault0, OTHER_OWNER), good.vaultB to v1),
                "swapped vaults" to mapOf(good.vaultA to v1, good.vaultB to v0),
            )
        for ((name, vaults) in cases) {
            val accounts = vaults + (fx.configAddress to config)
            val result = ADAPTER.buildPool(good, account, accounts, context())
            assertTrue(result is BuildResult.Failed, "$name: $result")
        }
    }

    @Test
    fun `Q-048-18 6-5 a vault owned by the Token-2022 program builds a pool`() {
        val fx = Fx("sol-useless")
        val account = acc(fx.pool)
        val good = assertNotNull(ADAPTER.decodePool(fx.address, account))
        val accounts =
            mapOf(
                good.vaultA to acc(fx.vault0, ProgramIds.TOKEN_2022),
                good.vaultB to acc(fx.vault1, ProgramIds.SPL_TOKEN),
                fx.configAddress to acc(fx.config),
            )
        assertTrue(ADAPTER.buildPool(good, account, accounts, context()) is BuildResult.Built)
    }

    @Test
    fun `Q-048-19 technical a pool with no reserves left after the fees owed is a failure, not a crash`() {
        val fx = Fx("sol-useless")
        val pool = fx.pool.copyOf()
        putU64(pool, P_PROTOCOL_0, u64At(fx.vault0, 64))
        assertTrue(buildResult(fx, pool) is BuildResult.Failed)
        val over = fx.pool.copyOf()
        putU64(over, P_CREATOR_1, u64At(fx.vault1, 64) + BigInteger.ONE)
        assertTrue(buildResult(fx, over) is BuildResult.Failed)
        val huge = fx.pool.copyOf()
        putU64(huge, P_FUND_0, U64_MAX)
        putU64(huge, P_PROTOCOL_0, U64_MAX)
        assertTrue(buildResult(fx, huge) is BuildResult.Failed)
    }

    @Test
    fun `Q-048-20 6-4 spotPrice is reserve B over reserve A, after the fees owed`() {
        for (name in FIXTURES) {
            val fx = Fx(name)
            val static = assertNotNull(ADAPTER.decodePool(fx.address, acc(fx.pool)))
            val pool = fx.pool.copyOf()
            putU64(pool, P_PROTOCOL_0, u64At(fx.vault0, 64) / BigInteger.TEN)
            putU64(pool, P_FUND_1, u64At(fx.vault1, 64) / BigInteger.valueOf(3))
            val a = u64At(fx.vault0, 64) - u64At(pool, P_PROTOCOL_0) - u64At(pool, P_FUND_0) - u64At(pool, P_CREATOR_0)
            val b = u64At(fx.vault1, 64) - u64At(pool, P_PROTOCOL_1) - u64At(pool, P_FUND_1) - u64At(pool, P_CREATOR_1)
            val price = assertNotNull(ADAPTER.spotPrice(static, acc(pool), Pair(u64At(fx.vault0, 64), u64At(fx.vault1, 64))), name)
            assertEquals(b * price.denominator, a * price.numerator, name)
            // An empty pool has no price.
            assertNull(ADAPTER.spotPrice(static, acc(pool), Pair(BigInteger.ZERO, BigInteger.ZERO)), name)
        }
    }

    @Test
    fun `Q-048-21 technical the committed vectors are at least 10 and equal the QA formula`() {
        val lines =
            object {}.javaClass.getResourceAsStream("/vectors/raydium-cpmm.csv")!!.bufferedReader().readLines()
                .filter { it.isNotBlank() && !it.startsWith("#") }
        val header = lines.first().split(",")
        val rows = lines.drop(1).map { header.zip(it.split(",")).toMap() }
        assertTrue(rows.size >= 10, "only ${rows.size} vectors")
        assertEquals(2, rows.map { it.getValue("direction") }.toSet().size, "both directions")
        for (row in rows) {
            val zeroToOne = row.getValue("direction") == "zero_to_one"
            val r0 = BigInteger(row.getValue("reserve0"))
            val r1 = BigInteger(row.getValue("reserve1"))
            val trade = BigInteger(row.getValue("tradeFeeRate"))
            val enabled = row.getValue("enableCreatorFee") == "1"
            val creator = if (enabled) BigInteger(row.getValue("creatorFeeRate")) else BigInteger.ZERO
            val mode = row.getValue("creatorFeeOn").toInt()
            val onInput = when (mode) {
                0 -> true
                1 -> zeroToOne
                else -> !zeroToOne
            }
            val amount = BigInteger(row.getValue("amountIn"))
            val expected = if (zeroToOne) oracle(r0, r1, amount, trade, creator, onInput) else oracle(r1, r0, amount, trade, creator, onInput)
            assertEquals(expected, BigInteger(row.getValue("amountOut")), "vector $row")
        }
        val dir = listOf("test-vectors/raydium-cpmm", "solana-dex/test-vectors/raydium-cpmm").map { File(it) }.firstOrNull { it.isDirectory }
        assertNotNull(dir, "the vector script folder is committed")
        assertTrue(File(dir, "README.md").isFile && File(dir, "make_vectors.py").isFile)
        assertTrue(File(dir, "README.md").readText().contains("raydium-cp-swap"), "README names the source")
    }

    @Test
    fun `Q-048-22 6-6 fixtures name their source and slot`() {
        assertTrue(FIXTURES.size >= 2)
        for (name in FIXTURES) for (part in listOf("pool", "config", "vault0", "vault1")) {
            val header = resource("raydium-cpmm-$name-$part").lines().first()
            assertTrue(header.startsWith("#") && header.contains("Source") && Regex("slot \\d+").containsMatchIn(header), "$name-$part: $header")
        }
        assertTrue(Fx("sol-useless").address != Fx("sol-ego").address)
    }
}
