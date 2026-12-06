package dexagg.solana.dex.pool.qa063

// QA acceptance tests for SOLANADEXA-63: spot price of the five DEX adapters (architecture.md 6.4, 6.6; SOLANADEXA-11 AC 2, AC 7 price part).
// Written by QA from the criteria and 6.4. The expected prices are computed here from the raw bytes of the saved mainnet pool fixtures,
// with QA's own byte offsets and BigDecimal math (not the product code, not the Developer's price files). They use only the public API
// of `solana-dex` (DexAdapter.decodePool, spotPrice). The spec `solanadexa-63-spot-price.spec.ts` copies this file into a clean clone
// of the commit under test and runs it there. Every test name starts with its scenario ID.

import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.meteora.dlmm.MeteoraDlmmAdapter
import dexagg.solana.dex.orca.whirlpools.OrcaWhirlpoolsAdapter
import dexagg.solana.dex.pool.DexAdapter
import dexagg.solana.dex.pool.PriceFraction
import dexagg.solana.dex.pool.SolanaAccount
import dexagg.solana.dex.raydium.amm.RaydiumAmmAdapter
import dexagg.solana.dex.raydium.clmm.RaydiumClmmAdapter
import dexagg.solana.dex.raydium.cpmm.RaydiumCpmmAdapter
import java.math.BigDecimal
import java.math.BigInteger
import java.math.MathContext
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail
import dexagg.solana.dex.keys.Network

private val MC = MathContext(60)
private val ZERO_VAULTS = BigInteger.ZERO to BigInteger.ZERO

private fun fixtureText(name: String): String =
    object {}.javaClass.getResourceAsStream("/fixtures/$name.b64")?.bufferedReader()?.readText() ?: fail("fixture $name is missing")

private fun fixture(name: String): ByteArray =
    Base64.getDecoder().decode(fixtureText(name).lines().filter { !it.startsWith("#") }.joinToString("").trim())

private fun fixtureAddress(name: String): Pubkey =
    Pubkey.fromBase58(Regex("(?:address|pool account|LbPair) (\\w+)").find(fixtureText(name).lines().first())!!.groupValues[1])

private fun uLe(data: ByteArray, at: Int, len: Int): BigInteger =
    BigInteger(1, data.copyOfRange(at, at + len).reversedArray())

private fun i32(data: ByteArray, at: Int): Int =
    java.nio.ByteBuffer.wrap(data, at, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).int

private fun put128(data: ByteArray, at: Int, value: BigInteger) {
    val le = value.toByteArray().reversedArray().copyOf(16)
    for (i in 0 until 16) data[at + i] = le[i]
}

private fun putI32(data: ByteArray, at: Int, value: Int) {
    for (i in 0 until 4) data[at + i] = (value shr (8 * i)).toByte()
}

private fun value(p: PriceFraction): BigDecimal = BigDecimal(p.numerator).divide(BigDecimal(p.denominator), MC)

private fun power(base: BigDecimal, exp: Int): BigDecimal =
    if (exp >= 0) base.pow(exp, MC) else BigDecimal.ONE.divide(base.pow(-exp, MC), MC)

private fun assertWithin01Percent(expected: BigDecimal, actual: BigDecimal, what: String) {
    val diff = expected.subtract(actual).abs().divide(expected, MC)
    assertTrue(diff <= BigDecimal("0.001"), "$what: expected $expected, got $actual, difference $diff")
}

private class Pool(val adapter: DexAdapter, val name: String) {
    val data: ByteArray = fixture(name)
    val address: Pubkey = fixtureAddress(name)

    fun account(bytes: ByteArray = data, owner: Pubkey = adapter.programId) = SolanaAccount(owner, bytes)

    fun price(bytes: ByteArray = data, owner: Pubkey = adapter.programId, vaults: Pair<BigInteger, BigInteger> = ZERO_VAULTS): PriceFraction? {
        val static = assertNotNull(adapter.decodePool(address, SolanaAccount(adapter.programId, data)), name)
        return adapter.spotPrice(static, account(bytes, owner), vaults)
    }
}

// Layouts typed by QA from the programs: Raydium CLMM PoolState sqrt_price_x64 u128 at 253, tick_current i32 at 269;
// Orca Whirlpool sqrt_price u128 at 65, tick_current_index i32 at 81; Meteora LbPair active_id i32 at 76, bin_step u16 at 80, status u8 at 82.
private val CLMM_POOLS = listOf("raydium-clmm-sol-usdc-ts1-pool", "raydium-clmm-sol-usdc-ts10-pool")
private val WHIRLPOOL_POOLS = listOf("orca-whirlpools-sol-usdc-ts4-pool", "orca-whirlpools-adaptive-ts1-pool")
private val DLMM_POOLS = listOf("meteora-dlmm-sol-usdc-bs10-pair", "meteora-dlmm-sol-usdc-bs4-pair", "meteora-dlmm-extension-bs2-pair")
private const val CLMM_SQRT = 253
private const val CLMM_TICK = 269
private const val WP_SQRT = 65
private const val WP_TICK = 81
private const val DLMM_ACTIVE = 76
private const val DLMM_STEP = 80
private const val DLMM_STATUS = 82
private val Q128 = BigInteger.ONE.shiftLeft(128)

class Qa063SpotPriceTest {
    private val clmm = RaydiumClmmAdapter(Network.MAINNET)
    private val whirlpools = OrcaWhirlpoolsAdapter(Network.MAINNET)
    private val dlmm = MeteoraDlmmAdapter(Network.MAINNET)

    @Test
    fun `Q-063-1 F-11 AC 2 CLMM price is sqrtPrice squared over 2 to the 128 from the pool account`() {
        for (name in CLMM_POOLS) {
            val pool = Pool(clmm, name)
            val sqrt = uLe(pool.data, CLMM_SQRT, 16)
            val price = assertNotNull(pool.price(), name)
            assertWithin01Percent(BigDecimal(sqrt.multiply(sqrt)).divide(BigDecimal(Q128), MC), value(price), name)
        }
    }

    @Test
    fun `Q-063-2 F-11 AC 2 CLMM price agrees with the current tick of the same pool`() {
        for (name in CLMM_POOLS) {
            val pool = Pool(clmm, name)
            val tick = i32(pool.data, CLMM_TICK)
            val actual = value(assertNotNull(pool.price(), name))
            val low = power(BigDecimal("1.0001"), tick)
            val high = power(BigDecimal("1.0001"), tick + 1)
            assertTrue(actual >= low.multiply(BigDecimal("0.9999999")) && actual <= high.multiply(BigDecimal("1.0000001")), "$name tick $tick price $actual not in [$low, $high]")
        }
    }

    @Test
    fun `Q-063-3 F-11 AC 2 Whirlpool price is sqrtPrice squared over 2 to the 128 from the pool account`() {
        for (name in WHIRLPOOL_POOLS) {
            val pool = Pool(whirlpools, name)
            val sqrt = uLe(pool.data, WP_SQRT, 16)
            val price = assertNotNull(pool.price(), name)
            assertWithin01Percent(BigDecimal(sqrt.multiply(sqrt)).divide(BigDecimal(Q128), MC), value(price), name)
        }
    }

    @Test
    fun `Q-063-4 F-11 AC 2 Whirlpool price agrees with the current tick of the same pool`() {
        for (name in WHIRLPOOL_POOLS) {
            val pool = Pool(whirlpools, name)
            val tick = i32(pool.data, WP_TICK)
            val actual = value(assertNotNull(pool.price(), name))
            val low = power(BigDecimal("1.0001"), tick)
            val high = power(BigDecimal("1.0001"), tick + 1)
            assertTrue(actual >= low.multiply(BigDecimal("0.9999999")) && actual <= high.multiply(BigDecimal("1.0000001")), "$name tick $tick price $actual not in [$low, $high]")
        }
    }

    @Test
    fun `Q-063-5 F-11 AC 2 DLMM price is one plus binStep over 10000 to the activeId, within 0_1 percent`() {
        for (name in DLMM_POOLS) {
            val pool = Pool(dlmm, name)
            val active = i32(pool.data, DLMM_ACTIVE)
            val step = uLe(pool.data, DLMM_STEP, 2).toInt()
            val expected = power(BigDecimal.ONE.add(BigDecimal(step).divide(BigDecimal(10000), MC)), active)
            assertWithin01Percent(expected, value(assertNotNull(pool.price(), name)), "$name active $active step $step")
        }
    }

    @Test
    fun `Q-063-6 F-11 AC 2 DLMM price for a changed active id and bin step follows the rule`() {
        val pool = Pool(dlmm, DLMM_POOLS.first())
        for ((active, step) in listOf(0 to 25, 1 to 1, -1 to 100, -5000 to 10, 5000 to 10, 443636 to 1, -443636 to 1)) {
            val data = pool.data.copyOf()
            putI32(data, DLMM_ACTIVE, active)
            data[DLMM_STEP] = step.toByte()
            data[DLMM_STEP + 1] = (step shr 8).toByte()
            val expected = power(BigDecimal.ONE.add(BigDecimal(step).divide(BigDecimal(10000), MC)), active)
            assertWithin01Percent(expected, value(assertNotNull(pool.price(data), "active $active step $step")), "active $active step $step")
        }
    }

    @Test
    fun `Q-063-7 F-11 AC 2 AMM v4 price is reserve B over reserve A`() {
        for (name in listOf("raydium-amm-sol-usdc-pool", "raydium-amm-ray-usdc-pool")) {
            val pool = Pool(RaydiumAmmAdapter(Network.MAINNET), name)
            val big = BigInteger.TEN.pow(18)
            val price = assertNotNull(pool.price(vaults = big to big.multiply(BigInteger.valueOf(2))), name)
            assertWithin01Percent(BigDecimal(2), value(price), name)
        }
    }

    @Test
    fun `Q-063-8 F-11 AC 2 CPMM price is reserve B over reserve A`() {
        for (name in listOf("raydium-cpmm-sol-ego-pool", "raydium-cpmm-sol-useless-pool")) {
            val pool = Pool(RaydiumCpmmAdapter(Network.MAINNET), name)
            val big = BigInteger.TEN.pow(18)
            val price = assertNotNull(pool.price(vaults = big.multiply(BigInteger.valueOf(4)) to big), name)
            assertWithin01Percent(BigDecimal("0.25"), value(price), name)
        }
    }

    @Test
    fun `Q-063-9 F-11 AC 7 AMM v4 and CPMM with empty reserves give null`() {
        assertNull(Pool(RaydiumAmmAdapter(Network.MAINNET), "raydium-amm-sol-usdc-pool").price(vaults = ZERO_VAULTS))
        assertNull(Pool(RaydiumAmmAdapter(Network.MAINNET), "raydium-amm-sol-usdc-pool").price(vaults = BigInteger.ZERO to BigInteger.TEN.pow(18)))
        assertNull(Pool(RaydiumAmmAdapter(Network.MAINNET), "raydium-amm-sol-usdc-pool").price(vaults = BigInteger.TEN.pow(18) to BigInteger.ZERO))
        assertNull(Pool(RaydiumCpmmAdapter(Network.MAINNET), "raydium-cpmm-sol-ego-pool").price(vaults = ZERO_VAULTS))
        assertNull(Pool(RaydiumCpmmAdapter(Network.MAINNET), "raydium-cpmm-sol-ego-pool").price(vaults = BigInteger.ZERO to BigInteger.TEN.pow(18)))
        assertNull(Pool(RaydiumCpmmAdapter(Network.MAINNET), "raydium-cpmm-sol-ego-pool").price(vaults = BigInteger.TEN.pow(18) to BigInteger.ZERO))
    }

    @Test
    fun `Q-063-10 F-11 AC 7 CLMM and Whirlpool with a zero square root price give null`() {
        val c = Pool(clmm, CLMM_POOLS.first())
        val cData = c.data.copyOf().also { put128(it, CLMM_SQRT, BigInteger.ZERO) }
        assertNull(c.price(cData))
        val w = Pool(whirlpools, WHIRLPOOL_POOLS.first())
        val wData = w.data.copyOf().also { put128(it, WP_SQRT, BigInteger.ZERO) }
        assertNull(w.price(wData))
    }

    @Test
    fun `Q-063-11 F-11 AC 7 DLMM pair that is not enabled gives null`() {
        val pool = Pool(dlmm, DLMM_POOLS.first())
        assertEquals(0, pool.data[DLMM_STATUS].toInt(), "fixture pair must be enabled")
        val data = pool.data.copyOf().also { it[DLMM_STATUS] = 1 }
        assertNull(pool.price(data))
    }

    @Test
    fun `Q-063-12 technical a wrong owner, a wrong size and cut data give null and never throw`() {
        val pools = listOf(Pool(clmm, CLMM_POOLS.first()), Pool(whirlpools, WHIRLPOOL_POOLS.first()), Pool(dlmm, DLMM_POOLS.first()),
            Pool(RaydiumAmmAdapter(Network.MAINNET), "raydium-amm-sol-usdc-pool"), Pool(RaydiumCpmmAdapter(Network.MAINNET), "raydium-cpmm-sol-ego-pool"))
        val big = BigInteger.TEN.pow(18) to BigInteger.TEN.pow(18)
        for (p in pools) {
            val other = pools.first { it.adapter !== p.adapter }.adapter.programId
            assertNull(p.price(owner = other, vaults = big), "${p.name} wrong owner")
            assertNull(p.price(ByteArray(0), vaults = big), "${p.name} empty")
            assertNull(p.price(p.data.copyOf(p.data.size - 1), vaults = big), "${p.name} one byte short")
            assertNull(p.price(p.data.copyOf(p.data.size / 2), vaults = big), "${p.name} half")
            assertNull(p.price(p.data.copyOf(p.data.size + 1), vaults = big), "${p.name} one byte long")
        }
    }

    @Test
    fun `Q-063-13 technical DLMM active id outside the bin range or extreme gives null and never throws`() {
        val pool = Pool(dlmm, DLMM_POOLS.first())
        for (active in listOf(Int.MIN_VALUE, Int.MAX_VALUE, 900_000_000, -900_000_000, 1_000_000_000, -1_000_000_000)) {
            val data = pool.data.copyOf().also { putI32(it, DLMM_ACTIVE, active) }
            assertNull(pool.price(data), "active id $active")
        }
    }

    @Test
    fun `Q-063-14 technical the spot price is an exact fraction with a positive denominator`() {
        val all = CLMM_POOLS.map { Pool(clmm, it) } + WHIRLPOOL_POOLS.map { Pool(whirlpools, it) } + DLMM_POOLS.map { Pool(dlmm, it) }
        for (p in all) {
            val price = assertNotNull(p.price(), p.name)
            assertTrue(price.denominator.signum() > 0 && price.numerator.signum() > 0, "${p.name} $price")
        }
    }
}
