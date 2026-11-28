package dexagg.solana.dex.pool

import dexagg.solana.dex.keys.Network
import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.meteora.dlmm.DlmmLayout
import dexagg.solana.dex.meteora.dlmm.MeteoraDlmmAdapter
import dexagg.solana.dex.orca.whirlpools.OrcaWhirlpoolsAdapter
import dexagg.solana.dex.orca.whirlpools.WhirlpoolLayout
import dexagg.solana.dex.raydium.clmm.ClmmLayout
import dexagg.solana.dex.raydium.clmm.RaydiumClmmAdapter
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.math.BigInteger
import java.math.MathContext
import java.util.Base64
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * F-11 AC 2 and AC 7 (price part), architecture 6.6: the spot price of the concentrated DEXes on saved mainnet
 * fixtures, against the price that the DEX's own SDK gives for the same account. The SDK values are in
 * the `spot-price` files in `src/test/resources/vectors`, made by the scripts `make_prices.mjs` in `test-vectors/`
 * (Raydium SDK v2 `SqrtPriceMath`, Orca core SDK `sqrtPriceToPrice`, DLMM SDK 1.7.5 `getPriceOfBinByBinId`).
 */
class ConcentratedSpotPriceTest {
    private val clmm = RaydiumClmmAdapter(Network.MAINNET)
    private val whirlpools = OrcaWhirlpoolsAdapter(Network.MAINNET)
    private val dlmm = MeteoraDlmmAdapter(Network.MAINNET)
    private val noVaults = BigInteger.ZERO to BigInteger.ZERO

    private fun lines(file: String): List<String> {
        val text =
            checkNotNull(javaClass.getResourceAsStream(file)) { "Missing file $file" }.bufferedReader().readLines()
        return text
    }

    private fun fixture(name: String): Pair<Pubkey, ByteArray> {
        val text = lines("/fixtures/$name.b64")
        assertTrue(text.first().startsWith("# Source: Solana mainnet-beta") && "slot" in text.first())
        val address = Regex("""([1-9A-HJ-NP-Za-km-z]{32,44}), owner""").find(text.first())!!.groupValues[1]
        val data = Base64.getDecoder().decode(text.filterNot { it.startsWith("#") || it.isBlank() }.joinToString(""))
        return Pubkey.fromBase58(address) to data
    }

    /** The rows of an SDK price file, without the header: the columns, as text. */
    private fun rows(file: String): List<List<String>> = lines("/vectors/$file").drop(1).filter { it.isNotBlank() }.map { it.split(",") }

    private fun assertWithin(
        expected: BigDecimal,
        actual: PriceFraction,
        percent: String = "0.1",
    ) {
        assertWithin(expected, BigDecimal(actual.numerator).divide(BigDecimal(actual.denominator), MathContext(40)), percent)
    }

    private fun assertWithin(
        expected: BigDecimal,
        value: BigDecimal,
        percent: String,
    ) {
        val limit = expected.multiply(BigDecimal(percent)).divide(BigDecimal(100), MathContext(40))
        assertTrue((value - expected).abs() <= limit, "price $value is not within $percent % of the SDK price $expected")
    }

    @Test
    fun `F-11 AC 2 Raydium CLMM spot price is within 0_1 percent of the Raydium SDK price`() {
        for ((name, decimals0, decimals1, _, sdkPrice) in rows("raydium-clmm-spot-price.csv")) {
            val (address, data) = fixture(name)
            val account = SolanaAccount(clmm.programId, data)
            val static = assertNotNull(clmm.decodePool(address, account))
            val price = assertNotNull(clmm.spotPrice(static, account, noVaults), name)
            // The SDK gives whole tokens (token 1 per token 0); ours is in smallest units.
            val whole = BigDecimal(price.numerator).divide(BigDecimal(price.denominator), MathContext(40))
            assertWithin(BigDecimal(sdkPrice), whole.movePointRight(decimals0.toInt() - decimals1.toInt()), "0.1")
        }
    }

    @Test
    fun `F-11 AC 2 Raydium CLMM spot price is exactly the square root price squared over 2 to the 128`() {
        val (address, data) = fixture("raydium-clmm-sol-usdc-ts1-pool")
        val account = SolanaAccount(clmm.programId, data)
        val static = assertNotNull(clmm.decodePool(address, account))
        val price = assertNotNull(clmm.spotPrice(static, account, noVaults))
        val sqrt = BigInteger("5586650426620430255")
        assertEquals(sqrt * sqrt, price.numerator)
        assertEquals(BigInteger.ONE.shiftLeft(128), price.denominator)
    }

    @Test
    fun `F-11 AC 2 Orca Whirlpools spot price is within 0_1 percent of the Orca SDK price`() {
        for ((name, _, sdkPrice) in rows("orca-whirlpools-spot-price.csv")) {
            val (address, data) = fixture(name)
            val account = SolanaAccount(whirlpools.programId, data)
            val static = assertNotNull(whirlpools.decodePool(address, account))
            assertWithin(BigDecimal(sdkPrice), assertNotNull(whirlpools.spotPrice(static, account, noVaults), name))
        }
    }

    @Test
    fun `F-11 AC 2 Meteora DLMM spot price is within 0_1 percent of the DLMM SDK price`() {
        for ((name, _, _, sdkPrice) in rows("meteora-dlmm-spot-price.csv")) {
            val (address, data) = fixture(name)
            val account = SolanaAccount(dlmm.programId, data)
            val static = assertNotNull(dlmm.decodePool(address, account))
            assertWithin(BigDecimal(sdkPrice), assertNotNull(dlmm.spotPrice(static, account, noVaults), name), "0.0000001")
        }
    }

    @Test
    fun `F-11 AC 2 Meteora DLMM price of bin 0 is exactly 1 and a positive bin id raises it`() {
        val (address, data) = fixture("meteora-dlmm-sol-usdc-bs10-pair")

        fun price(activeId: Int): PriceFraction {
            val copy = data.copyOf()
            for (i in 0 until 4) copy[DlmmLayout.PAIR_ACTIVE_ID + i] = (activeId shr (8 * i)).toByte()
            val account = SolanaAccount(dlmm.programId, copy)
            return assertNotNull(dlmm.spotPrice(assertNotNull(dlmm.decodePool(address, account)), account, noVaults))
        }
        val one = price(0)
        assertEquals(one.numerator, one.denominator)
        val up = price(100)
        val down = price(-100)
        assertWithin(BigDecimal("1.001").pow(100, MathContext(40)), up, "0.000001")
        assertWithin(BigDecimal.ONE.divide(BigDecimal("1.001").pow(100, MathContext(40)), MathContext(40)), down, "0.000001")
    }

    @Test
    fun `F-11 AC 7 a pool with no price now gives null`() {
        val (clmmAddress, clmmData) = fixture("raydium-clmm-sol-usdc-ts1-pool")
        val clmmAccount = SolanaAccount(clmm.programId, clmmData)
        val clmmStatic = assertNotNull(clmm.decodePool(clmmAddress, clmmAccount))
        val zeroSqrtClmm = clmmData.copyOf().also { for (i in 0 until 16) it[ClmmLayout.POOL_SQRT_PRICE + i] = 0 }
        assertNull(clmm.spotPrice(clmmStatic, SolanaAccount(clmm.programId, zeroSqrtClmm), noVaults))
        val switchedOff = clmmData.copyOf().also { it[ClmmLayout.POOL_STATUS] = (1 shl 4).toByte() }
        assertNull(clmm.spotPrice(clmmStatic, SolanaAccount(clmm.programId, switchedOff), noVaults))

        val (orcaAddress, orcaData) = fixture("orca-whirlpools-sol-usdc-ts4-pool")
        val orcaAccount = SolanaAccount(whirlpools.programId, orcaData)
        val orcaStatic = assertNotNull(whirlpools.decodePool(orcaAddress, orcaAccount))
        val zeroSqrtOrca = orcaData.copyOf().also { for (i in 0 until 16) it[WhirlpoolLayout.POOL_SQRT_PRICE + i] = 0 }
        assertNull(whirlpools.spotPrice(orcaStatic, SolanaAccount(whirlpools.programId, zeroSqrtOrca), noVaults))

        val (dlmmAddress, dlmmData) = fixture("meteora-dlmm-sol-usdc-bs10-pair")
        val dlmmAccount = SolanaAccount(dlmm.programId, dlmmData)
        val dlmmStatic = assertNotNull(dlmm.decodePool(dlmmAddress, dlmmAccount))
        val disabled = dlmmData.copyOf().also { it[DlmmLayout.PAIR_STATUS] = 1 }
        assertNull(dlmm.spotPrice(dlmmStatic, SolanaAccount(dlmm.programId, disabled), noVaults))
    }

    @Test
    fun `F-11 AC 7 a DLMM active id outside the program range gives null and never throws`() {
        val (address, data) = fixture("meteora-dlmm-sol-usdc-bs10-pair")
        val static = assertNotNull(dlmm.decodePool(address, SolanaAccount(dlmm.programId, data)))

        fun price(activeId: Int): PriceFraction? {
            val copy = data.copyOf()
            for (i in 0 until 4) copy[DlmmLayout.PAIR_ACTIVE_ID + i] = (activeId shr (8 * i)).toByte()
            return dlmm.spotPrice(static, SolanaAccount(dlmm.programId, copy), noVaults)
        }
        for (id in listOf(Int.MIN_VALUE, Int.MAX_VALUE, 900_000_000, -900_000_000, 443_637, -443_637)) {
            assertNull(price(id), "active id $id")
        }
        assertNotNull(price(443_636))
        assertNotNull(price(-443_636))
    }

    @Test
    fun `F-11 AC 7 cut data or a wrong owner gives null and never throws`() {
        val (clmmAddress, clmmData) = fixture("raydium-clmm-sol-usdc-ts1-pool")
        val clmmStatic = assertNotNull(clmm.decodePool(clmmAddress, SolanaAccount(clmm.programId, clmmData)))
        assertNull(clmm.spotPrice(clmmStatic, SolanaAccount(clmm.programId, clmmData.copyOf(100)), noVaults))
        assertNull(clmm.spotPrice(clmmStatic, SolanaAccount(whirlpools.programId, clmmData), noVaults))
        val (orcaAddress, orcaData) = fixture("orca-whirlpools-sol-usdc-ts4-pool")
        val orcaStatic = assertNotNull(whirlpools.decodePool(orcaAddress, SolanaAccount(whirlpools.programId, orcaData)))
        assertNull(whirlpools.spotPrice(orcaStatic, SolanaAccount(whirlpools.programId, orcaData.copyOf(100)), noVaults))
        assertNull(whirlpools.spotPrice(orcaStatic, SolanaAccount(clmm.programId, orcaData), noVaults))
        val (dlmmAddress, dlmmData) = fixture("meteora-dlmm-sol-usdc-bs10-pair")
        val dlmmStatic = assertNotNull(dlmm.decodePool(dlmmAddress, SolanaAccount(dlmm.programId, dlmmData)))
        assertNull(dlmm.spotPrice(dlmmStatic, SolanaAccount(dlmm.programId, dlmmData.copyOf(100)), noVaults))
        assertNull(dlmm.spotPrice(dlmmStatic, SolanaAccount(clmm.programId, dlmmData), noVaults))
    }
}
