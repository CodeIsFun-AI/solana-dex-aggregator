package dexagg.solana.dex.orca.whirlpools

import dexagg.solana.dex.keys.Network
import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.pool.SolanaAccount
import org.junit.jupiter.api.Test
import java.math.BigInteger
import java.util.Base64
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OrcaWhirlpoolsAdapterTest {
    private val adapter = OrcaWhirlpoolsAdapter(Network.MAINNET)
    private val owner = adapter.programId

    private val normalAddress = "Czfq3xZZDmsdGdUyrNLtRhGc47cXcZtLG4crryfu44zE"
    private val adaptiveAddress = "6oFJ2FnsQ89gH2eXgBFEjnKh6YjgwDyvZyxEsRAHWByB"
    private val sol = "So11111111111111111111111111111111111111112"
    private val usdc = "EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v"

    /** The fixture files name their source and slot in a first comment line. */
    private fun fixture(file: String): ByteArray {
        val text =
            checkNotNull(javaClass.getResourceAsStream("/fixtures/orca-whirlpools-$file.b64")) { "Missing fixture $file" }
                .bufferedReader()
                .readLines()
        assertTrue(text.first().startsWith("# Source: Solana mainnet-beta") && "slot" in text.first())
        return Base64.getDecoder().decode(text.filterNot { it.startsWith("#") || it.isBlank() }.joinToString(""))
    }

    private fun account(file: String) = SolanaAccount(owner, fixture(file))

    private fun key(text: String) = Pubkey.fromBase58(text)

    private fun normalPool() = account("sol-usdc-ts4-pool")

    private fun adaptivePool() = account("adaptive-ts1-pool")

    // ---- decoding ----

    @Test
    fun `F-11 AC 1 Whirlpool of a real mainnet pool decodes to the expected values`() {
        val state = assertNotNull(WhirlpoolDecoder.pool(normalPool(), owner))
        assertEquals(key("2LecshUwdy9xi7meFgHtFJQNSKk4KdTrcpvaB56dP2NQ"), state.config)
        assertEquals(key(sol), state.mintA)
        assertEquals(key(usdc), state.mintB)
        assertEquals(key("EUuUbDcafPrmVTD5M6qoJAoyyNbihBhugADAxRMn5he9"), state.vaultA)
        assertEquals(key("2WLWEuKDgkDUccTpbwYp1GToYktiSB1cXvreHUwiSUVP"), state.vaultB)
        assertEquals(4, state.tickSpacing)
        assertEquals(4, state.feeTierIndex)
        assertEquals(400, state.feeRate)
        assertEquals(1300, state.protocolFeeRate)
        assertEquals(BigInteger("444874661018792"), state.liquidity)
        assertEquals(BigInteger("5583274477139268863"), state.sqrtPrice)
        assertEquals(-23904, state.tickCurrentIndex)
        assertEquals(false, state.usesAdaptiveFee)
    }

    @Test
    fun `F-11 AC 1 Whirlpool with an adaptive fee tier decodes and is marked adaptive`() {
        val state = assertNotNull(WhirlpoolDecoder.pool(adaptivePool(), owner))
        assertEquals(1, state.tickSpacing)
        assertEquals(1026, state.feeTierIndex)
        assertEquals(100, state.feeRate)
        assertEquals(BigInteger("574102618150595487513"), state.liquidity)
        assertEquals(BigInteger("9479875347898970866"), state.sqrtPrice)
        assertEquals(-13315, state.tickCurrentIndex)
        assertEquals(key(usdc), state.mintB)
        assertEquals(key("B5EYodJqWru5yCStKBC8iYhELHSCexT7avPM6vwyT3Nh"), state.mintA)
        assertEquals(true, state.usesAdaptiveFee)
    }

    @Test
    fun `F-11 AC 1 fixed format tick array of a real pool decodes`() {
        val array = assertNotNull(WhirlpoolDecoder.tickArray(account("sol-usdc-ts4-tickarraym23936"), owner))
        assertEquals(false, array.dynamic)
        assertEquals(-23936, array.startTickIndex)
        assertEquals(key(normalAddress), array.whirlpool)
        assertEquals(88, array.ticks.size)
        assertTrue(array.ticks.any { it.initialized })
        assertTrue(array.ticks.filter { it.initialized }.all { it.liquidityNet.signum() != 0 })
        assertTrue(array.ticks.filterNot { it.initialized }.all { it.liquidityNet.signum() == 0 })
    }

    @Test
    fun `F-11 AC 1 dynamic format tick array of a real pool decodes with its two initialized ticks`() {
        val array = assertNotNull(WhirlpoolDecoder.tickArray(account("adaptive-ts1-tickarraym13376"), owner))
        assertEquals(true, array.dynamic)
        assertEquals(-13376, array.startTickIndex)
        assertEquals(key(adaptiveAddress), array.whirlpool)
        assertEquals(88, array.ticks.size)
        val liquidity = BigInteger("574102618150595487513")
        assertEquals(listOf(61, 68), array.ticks.indices.filter { array.ticks[it].initialized })
        assertEquals(liquidity, array.ticks[61].liquidityNet)
        assertEquals(liquidity.negate(), array.ticks[68].liquidityNet)
        val empty = assertNotNull(WhirlpoolDecoder.tickArray(account("adaptive-ts1-tickarraym13464"), owner))
        assertEquals(true, empty.dynamic)
        assertEquals(-13464, empty.startTickIndex)
        assertTrue(empty.ticks.none { it.initialized })
    }

    @Test
    fun `F-11 AC 1 oracle of a real adaptive fee pool decodes`() {
        val oracle = assertNotNull(WhirlpoolDecoder.oracle(account("adaptive-ts1-oracle"), owner))
        assertEquals(key(adaptiveAddress), oracle.whirlpool)
        assertEquals(BigInteger.ZERO, oracle.tradeEnableTimestamp)
        assertEquals(WhirlpoolAdaptiveFeeConstants(30, 600, 5000, 90000, 880000, 1, 1), oracle.constants)
        assertEquals(WhirlpoolAdaptiveFeeVariables(1759761190, 1759760869, 5000, -13315, 5000), oracle.variables)
    }

    @Test
    fun `decodePool gives the keys and the fixed data`() {
        val static = assertIs<OrcaWhirlpoolsStatic>(adapter.decodePool(key(normalAddress), normalPool()))
        assertEquals(key(normalAddress), static.address)
        assertEquals(key(sol), static.mintA)
        assertEquals(key(usdc), static.mintB)
        assertEquals(key("EUuUbDcafPrmVTD5M6qoJAoyyNbihBhugADAxRMn5he9"), static.vaultA)
        assertEquals(key("2WLWEuKDgkDUccTpbwYp1GToYktiSB1cXvreHUwiSUVP"), static.vaultB)
        assertEquals(4, static.tickSpacing)
        assertEquals(false, static.usesAdaptiveFee)
        assertEquals(true, assertIs<OrcaWhirlpoolsStatic>(adapter.decodePool(key(adaptiveAddress), adaptivePool())).usesAdaptiveFee)
    }

    @Test
    fun `decodeKeys on the discovery slice gives the same keys as decodePool`() {
        for ((address, pool) in listOf(normalAddress to normalPool(), adaptiveAddress to adaptivePool())) {
            val d = adapter.discovery
            assertEquals(653, d.dataSize)
            val slice = pool.data.copyOfRange(d.sliceOffset, d.sliceOffset + d.sliceLength)
            val keys = assertNotNull(adapter.decodeKeys(key(address), slice))
            val static = assertNotNull(adapter.decodePool(key(address), pool))
            assertEquals(static.mintA, keys.mintA)
            assertEquals(static.mintB, keys.mintB)
            assertEquals(static.vaultA, keys.vaultA)
            assertEquals(static.vaultB, keys.vaultB)
            assertEquals("Orca Whirlpools", keys.dex)
            assertTrue(pool.data.copyOf(8).contentEquals(d.typeTag))
        }
        assertNull(adapter.decodeKeys(key(normalAddress), ByteArray(143)))
    }

    // ---- addresses and live accounts ----

    @Test
    fun `tick array and oracle addresses match the ones derived by a separate script`() {
        val pool = key(normalAddress)
        assertEquals(key("99uf6aziV5imEaqsXRmiAg4wwDADZ3McWGYPZfjkgzLd"), WhirlpoolTickArrays.tickArrayAddress(pool, -23936, owner))
        assertEquals(
            key("VSfSBh4R8P8pL4haedRU2DMWCU8vbKcCdRcsz3YbRzS"),
            WhirlpoolTickArrays.oracleAddress(key(adaptiveAddress), owner),
        )
    }

    @Test
    fun `liveAccounts of a normal pool names the vaults and seven tick arrays and no oracle`() {
        val static = assertNotNull(adapter.decodePool(key(normalAddress), normalPool()))
        val expected =
            listOf(
                "EUuUbDcafPrmVTD5M6qoJAoyyNbihBhugADAxRMn5he9",
                "2WLWEuKDgkDUccTpbwYp1GToYktiSB1cXvreHUwiSUVP",
                "99uf6aziV5imEaqsXRmiAg4wwDADZ3McWGYPZfjkgzLd", // -23936, the current array
                "Dsb9ogdvNLTtefz48ZBb6XUewrsHGmwQ82W8RMiQc5E1", // -23584
                "7ayWKntkc7zDBSUHQPjBKexQRzGf9XUgCiSZN1xj6Bey", // -23232
                "7T6JQngtMoLfPoxT6ZpbzY1uGiWkGPgwLC2vR1sTjPsn", // -22880
                "FhCuVGm1UYYevgc6xtMU8s96Au4zQzeS1VFqtKHB1xZe", // -24288
                "8Rs3qKaVGBndwNdeDqHcayatonVzdBrdYoq27CKyjuE7", // -24640
                "65cUCgkA4THMitgKTyatqDnKHPSytxkt5GGJ1VMVNarC", // -24992
            ).map(::key)
        assertEquals(expected, adapter.liveAccounts(static, normalPool(), emptyMap()))
    }

    @Test
    fun `liveAccounts of an adaptive fee pool also names the oracle`() {
        val static = assertNotNull(adapter.decodePool(key(adaptiveAddress), adaptivePool()))
        val expected =
            listOf(
                "6awdHPYJ8kaTBRx6evV14gowTS5AH4s8CedDRBorck8K",
                "3S918gTcGPycHFxX6m1x8NJTTngEi6tynqvUf23G5Z2G",
                "Be5K3Jhq37ECuHXwm2C5Rsrcnxei5xUWVEJpUFoMunVi", // -13376
                "F7ZCrCVsQcpBX72Mq1Kmra4zMfGYWPMEqJggDHbQF6iW", // -13288
                "ArMpVjSSgw4MNhDmETjPiPXqfksF4nkydrYngoQbCaEa", // -13200
                "4kVTXSNamsmLDN7dGwKPXKEDuxMgAR1gAuKsE5aZ57N4", // -13112
                "8tbZK2KSw1AWgjRyLZ7sT2EiNe8HDyY8G1YhJE637Dmf", // -13464
                "BA99RxxUBHtAewPknWzhMY9dBFJpjh78yBJtLtHw3Kyy", // -13552
                "HgARJCnXbhFhTKa9194VsQJwb4omy1UrLgSn5HHMHWEy", // -13640
                "VSfSBh4R8P8pL4haedRU2DMWCU8vbKcCdRcsz3YbRzS", // oracle
            ).map(::key)
        assertEquals(expected, adapter.liveAccounts(static, adaptivePool(), emptyMap()))
    }

    @Test
    fun `the number of next tick arrays is a constructor value`() {
        val static = assertNotNull(adapter.decodePool(key(normalAddress), normalPool()))
        assertEquals(3, OrcaWhirlpoolsAdapter.DEFAULT_NEXT_TICK_ARRAYS)
        assertEquals(5, OrcaWhirlpoolsAdapter(Network.MAINNET, 1).liveAccounts(static, normalPool(), emptyMap()).size)
        assertEquals(3, OrcaWhirlpoolsAdapter(Network.MAINNET, 0).liveAccounts(static, normalPool(), emptyMap()).size)
    }

    @Test
    fun `tick arrays beyond the tick range of the program are left out`() {
        val spacing = 64
        val span = 88L * spacing
        val last = Math.floorDiv(WhirlpoolTickArrays.MAX_TICK_INDEX.toLong(), span) * span
        val first = Math.floorDiv(WhirlpoolTickArrays.MIN_TICK_INDEX.toLong(), span) * span
        assertEquals(listOf(last, last - span), WhirlpoolTickArrays.startIndexes(WhirlpoolTickArrays.MAX_TICK_INDEX, spacing, 1))
        assertEquals(listOf(first, first + span), WhirlpoolTickArrays.startIndexes(WhirlpoolTickArrays.MIN_TICK_INDEX, spacing, 1))
    }

    // ---- bad data ----

    @Test
    fun `wrong owner, cut data, and other account types give null and never throw`() {
        val good = normalPool()
        val other = key(normalAddress)
        assertNull(adapter.decodePool(other, SolanaAccount(other, good.data)))
        assertNull(adapter.decodePool(other, SolanaAccount(owner, good.data.copyOf(652))))
        assertNull(adapter.decodePool(other, SolanaAccount(owner, good.data + 0)))
        assertNull(adapter.decodePool(other, SolanaAccount(owner, ByteArray(0))))
        assertNull(adapter.decodePool(other, SolanaAccount(owner, ByteArray(653))))
        assertNull(adapter.decodePool(other, account("sol-usdc-ts4-vaulta")))
        assertNull(adapter.decodePool(other, account("adaptive-ts1-oracle")))
        assertNull(WhirlpoolDecoder.pool(SolanaAccount(other, good.data), owner))
    }

    @Test
    fun `tick array and oracle decoders reject wrong owner, cut data, and bad tags`() {
        val fixed = fixture("sol-usdc-ts4-tickarraym23936")
        val dynamic = fixture("adaptive-ts1-tickarraym13376")
        val oracle = fixture("adaptive-ts1-oracle")
        val stranger = key(normalAddress)
        for (data in listOf(fixed, dynamic)) {
            assertNull(WhirlpoolDecoder.tickArray(SolanaAccount(stranger, data), owner))
            assertNull(WhirlpoolDecoder.tickArray(SolanaAccount(owner, data.copyOf(data.size - 1)), owner))
            assertNull(WhirlpoolDecoder.tickArray(SolanaAccount(owner, data + 0), owner))
            assertNull(WhirlpoolDecoder.tickArray(SolanaAccount(owner, data.copyOf(10)), owner))
        }
        assertNull(WhirlpoolDecoder.tickArray(SolanaAccount(owner, ByteArray(0)), owner))
        val badTag = dynamic.copyOf().also { it[WhirlpoolLayout.DYNAMIC_ARRAY_TICKS] = 7 }
        assertNull(WhirlpoolDecoder.tickArray(SolanaAccount(owner, badTag), owner))
        assertNull(WhirlpoolDecoder.oracle(SolanaAccount(stranger, oracle), owner))
        assertNull(WhirlpoolDecoder.oracle(SolanaAccount(owner, oracle.copyOf(253)), owner))
        assertNull(WhirlpoolDecoder.oracle(SolanaAccount(owner, ByteArray(254)), owner))
        assertNull(WhirlpoolDecoder.oracle(SolanaAccount(owner, fixed), owner))
    }

    @Test
    fun `liveAccounts never throws for a cut pool account or a tick spacing of 0`() {
        val static = assertNotNull(adapter.decodePool(key(normalAddress), normalPool()))
        val vaults = listOf(static.vaultA, static.vaultB)
        assertEquals(vaults, adapter.liveAccounts(static, SolanaAccount(owner, ByteArray(10)), emptyMap()))
        val zeroSpacing =
            normalPool().data.copyOf().also {
                it[41] = 0
                it[42] = 0
            }
        assertEquals(vaults, adapter.liveAccounts(static, SolanaAccount(owner, zeroSpacing), emptyMap()))
    }
}
