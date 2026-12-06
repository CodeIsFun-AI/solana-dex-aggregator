package dexagg.solana.dex.pool

import dexagg.solana.dex.keys.Network
import dexagg.solana.dex.meteora.dlmm.MeteoraDlmmAdapter
import dexagg.solana.dex.orca.whirlpools.OrcaWhirlpoolsAdapter
import dexagg.solana.dex.raydium.amm.RaydiumAmmAdapter
import dexagg.solana.dex.raydium.clmm.RaydiumClmmAdapter
import dexagg.solana.dex.raydium.cpmm.RaydiumCpmmAdapter
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/** SOLANADEXA-62, F-11 AC 1 (discovery part): each adapter's filter has the values of architecture.md 6.7. */
class DiscoveryTableTest {
    private fun check(
        adapter: DexAdapter,
        size: Int,
        tagHex: String?,
        offset: Int,
        length: Int,
    ) {
        val d = adapter.discovery
        assertEquals(size, d.dataSize, adapter.dexName)
        assertEquals(tagHex, d.typeTag?.joinToString("") { "%02x".format(it) }, adapter.dexName)
        assertEquals(offset, d.sliceOffset, adapter.dexName)
        assertEquals(length, d.sliceLength, adapter.dexName)
    }

    @Test
    fun `F-11 AC 1 discovery values of all five DEXes match architecture 6-7`() {
        check(RaydiumAmmAdapter(Network.MAINNET), 752, null, 336, 128)
        check(RaydiumCpmmAdapter(Network.MAINNET), 637, "f7ede3f5d7c3de46", 72, 160)
        check(RaydiumClmmAdapter(Network.MAINNET), 1544, "f7ede3f5d7c3de46", 73, 128)
        check(OrcaWhirlpoolsAdapter(Network.MAINNET), 653, "3f95d10ce1806309", 101, 144)
        check(MeteoraDlmmAdapter(Network.MAINNET), 904, "210b3162b565b10d", 88, 128)
    }
}
