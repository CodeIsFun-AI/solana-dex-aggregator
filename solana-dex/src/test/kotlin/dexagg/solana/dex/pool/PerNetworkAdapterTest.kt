package dexagg.solana.dex.pool

import dexagg.solana.dex.keys.Network
import dexagg.solana.dex.keys.Pubkey
import org.junit.jupiter.api.Test
import java.util.Base64
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * SOLANADEXA-17 AC 10 (address part): with the devnet table, each adapter accepts a pool account owned by its
 * devnet program and refuses the same account owned by the mainnet program. Orca Whirlpools and Meteora DLMM use
 * the same program address on both networks (architecture.md 13.2), so for them the two owners are the same and
 * there is nothing to refuse.
 */
class PerNetworkAdapterTest {
    private val pool = Pubkey.fromBase58("11111111111111111111111111111111")

    private fun fixture(name: String): ByteArray {
        val text =
            checkNotNull(javaClass.getResourceAsStream("/fixtures/$name.b64")) { "Missing fixture $name" }
                .bufferedReader()
                .readLines()
                .filterNot { it.startsWith("#") || it.isBlank() }
                .joinToString("")
        return Base64.getDecoder().decode(text)
    }

    private fun adapter(
        network: Network,
        dexName: String,
    ): DexAdapter = DexAdapters.of(network).single { it.dexName == dexName }

    private fun check(
        dexName: String,
        fixtureName: String,
    ) {
        val mainnet = adapter(Network.MAINNET, dexName)
        val devnet = adapter(Network.DEVNET, dexName)
        val data = fixture(fixtureName)

        assertNotNull(
            devnet.decodePool(pool, SolanaAccount(devnet.programId, data)),
            "SOLANADEXA-17 AC 10: $dexName must accept an account of its devnet program.",
        )
        if (mainnet.programId != devnet.programId) {
            assertNull(
                devnet.decodePool(pool, SolanaAccount(mainnet.programId, data)),
                "SOLANADEXA-17 AC 10: $dexName must refuse an account of the mainnet program.",
            )
        } else {
            assertEquals(mainnet.programId, devnet.programId, "$dexName has the same program on both networks.")
        }
    }

    @Test
    fun `Raydium AMM v4 follows the network program`() = check("Raydium AMM v4", "raydium-amm-sol-usdc-pool")

    @Test
    fun `Raydium CPMM follows the network program`() = check("Raydium CPMM", "raydium-cpmm-sol-ego-pool")

    @Test
    fun `Raydium CLMM follows the network program`() = check("Raydium CLMM", "raydium-clmm-sol-usdc-ts1-pool")

    @Test
    fun `Orca Whirlpools has the same program on both networks`() = check("Orca Whirlpools", "orca-whirlpools-sol-usdc-ts4-pool")

    @Test
    fun `Meteora DLMM has the same program on both networks`() = check("Meteora DLMM", "meteora-dlmm-sol-usdc-bs4-pair")
}
