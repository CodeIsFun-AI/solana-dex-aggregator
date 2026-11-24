package dexagg.solana.dex.pool

import dexagg.solana.dex.keys.Network
import dexagg.solana.dex.keys.NetworkAddresses
import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.meteora.dlmm.DlmmBinArrays
import dexagg.solana.dex.orca.whirlpools.WhirlpoolTickArrays
import dexagg.solana.dex.raydium.clmm.ClmmTickArrays
import org.junit.jupiter.api.Test
import java.util.Properties
import kotlin.test.assertEquals

/**
 * Tick array, bin array, bitmap extension, and oracle addresses derived with the devnet table match the values the
 * official DEX SDKs made (architecture.md 13.2; SOLANADEXA-88 technical criterion).
 */
class DevnetDerivedAddressesTest {
    private val devnet = NetworkAddresses.of(Network.DEVNET)

    private val expected: Properties by lazy {
        val text =
            checkNotNull(javaClass.getResourceAsStream("/fixtures/devnet-derived-addresses.txt")) {
                "Missing fixture devnet-derived-addresses.txt"
            }.bufferedReader().use { it.readText() }
        val clean = text.lines().joinToString("\n") { if (it.trimStart().startsWith("#")) "" else it }
        Properties().apply { load(clean.reader()) }
    }

    private val pool = Pubkey.fromBase58(expected.getProperty("pool"))

    private fun at(name: String) = Pubkey.fromBase58(expected.getProperty(name))

    @Test
    fun `the fixture uses the devnet programs of the table`() {
        assertEquals(devnet.raydiumClmm, at("clmm.program"))
        assertEquals(devnet.orcaWhirlpools, at("whirlpools.program"))
        assertEquals(devnet.meteoraDlmm, at("dlmm.program"))
    }

    @Test
    fun `CLMM derives the SDK tick array address`() {
        val start = expected.getProperty("clmm.tickArray.startIndex").toLong()
        assertEquals(at("clmm.tickArray.address"), ClmmTickArrays.tickArrayAddress(pool, start, devnet.raydiumClmm))
        assertEquals(at("clmm.bitmapExtension.address"), ClmmTickArrays.bitmapExtensionAddress(pool, devnet.raydiumClmm))
    }

    @Test
    fun `Whirlpools derives the SDK tick array and oracle addresses`() {
        val start = expected.getProperty("whirlpools.tickArray.startIndex").toLong()
        assertEquals(
            at("whirlpools.tickArray.address"),
            WhirlpoolTickArrays.tickArrayAddress(pool, start, devnet.orcaWhirlpools),
        )
        assertEquals(at("whirlpools.oracle.address"), WhirlpoolTickArrays.oracleAddress(pool, devnet.orcaWhirlpools))
    }

    @Test
    fun `DLMM derives the SDK bin array and bitmap extension addresses`() {
        val index = expected.getProperty("dlmm.binArray.index").toLong()
        assertEquals(at("dlmm.binArray.address"), DlmmBinArrays.binArrayAddress(pool, index, devnet.meteoraDlmm))
        assertEquals(
            at("dlmm.bitmapExtension.address"),
            DlmmBinArrays.bitmapExtensionAddress(pool, devnet.meteoraDlmm),
        )
    }
}
