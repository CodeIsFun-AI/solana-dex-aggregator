package dexagg.solana.dex.pool.qa062

// QA acceptance tests for SOLANADEXA-62: discovery filters and pool keys of the five DEX adapters (architecture.md 6.4, 6.7;
// SOLANADEXA-11 AC 1, discovery part). Written by QA from the criteria and the 6.7 table. The expected values are typed
// here from the table, and the expected keys are cut from the saved mainnet pool fixtures with QA's own byte offsets,
// not taken from the product code. They use only the public API of `solana-dex` (DexAdapter, discovery, decodeKeys,
// decodePool). The spec `solanadexa-62-discovery-filters.spec.ts` copies this file into a clean clone of the commit under
// test and runs it there. Every test name starts with its scenario ID.

import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.meteora.dlmm.MeteoraDlmmAdapter
import dexagg.solana.dex.orca.whirlpools.OrcaWhirlpoolsAdapter
import dexagg.solana.dex.pool.DexAdapter
import dexagg.solana.dex.pool.SolanaAccount
import dexagg.solana.dex.raydium.amm.RaydiumAmmAdapter
import dexagg.solana.dex.raydium.clmm.RaydiumClmmAdapter
import dexagg.solana.dex.raydium.cpmm.RaydiumCpmmAdapter
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.fail
import dexagg.solana.dex.keys.Network

/** Table 6.7 row plus the fixtures and the field offsets inside the slice (mint A, mint B, vault A, vault B), typed by QA. */
private class Row(
    val adapter: DexAdapter,
    val dexName: String,
    val size: Int,
    val tagHex: String?,
    val offset: Int,
    val length: Int,
    val mintAAt: Int,
    val mintBAt: Int,
    val vaultAAt: Int,
    val vaultBAt: Int,
    val fixtures: List<String>,
)

private val ROWS =
    listOf(
        // coin vault, pc vault, coin mint, pc mint
        Row(RaydiumAmmAdapter(Network.MAINNET), "Raydium AMM v4", 752, null, 336, 128, 64, 96, 0, 32, listOf("raydium-amm-sol-usdc-pool", "raydium-amm-sol-usdt-pool", "raydium-amm-ray-usdc-pool")),
        // vault 0, vault 1, LP mint, mint 0, mint 1
        Row(RaydiumCpmmAdapter(Network.MAINNET), "Raydium CPMM", 637, "f7ede3f5d7c3de46", 72, 160, 96, 128, 0, 32, listOf("raydium-cpmm-sol-ego-pool", "raydium-cpmm-sol-useless-pool")),
        // mint 0, mint 1, vault 0, vault 1
        Row(RaydiumClmmAdapter(Network.MAINNET), "Raydium CLMM", 1544, "f7ede3f5d7c3de46", 73, 128, 0, 32, 64, 96, listOf("raydium-clmm-sol-usdc-ts1-pool", "raydium-clmm-sol-usdc-ts10-pool")),
        // mint A, vault A, 16 bytes skipped, mint B, vault B
        Row(OrcaWhirlpoolsAdapter(Network.MAINNET), "Orca Whirlpools", 653, "3f95d10ce1806309", 101, 144, 0, 80, 32, 112, listOf("orca-whirlpools-sol-usdc-ts4-pool", "orca-whirlpools-adaptive-ts1-pool")),
        // mint X, mint Y, reserve X, reserve Y
        Row(MeteoraDlmmAdapter(Network.MAINNET), "Meteora DLMM", 904, "210b3162b565b10d", 88, 128, 0, 32, 64, 96, listOf("meteora-dlmm-sol-usdc-bs10-pair", "meteora-dlmm-sol-usdc-bs4-pair", "meteora-dlmm-extension-bs2-pair")),
    )

private fun fixtureText(name: String): String =
    object {}.javaClass.getResourceAsStream("/fixtures/$name.b64")?.bufferedReader()?.readText()
        ?: fail("fixture $name is missing")

private fun fixture(name: String): ByteArray =
    Base64.getDecoder().decode(fixtureText(name).lines().filter { !it.startsWith("#") }.joinToString("").trim())

private fun fixtureAddress(name: String): Pubkey {
    val header = fixtureText(name).lines().first()
    return Pubkey.fromBase58(Regex("(?:address|pool account|LbPair) (\\w+)").find(header)!!.groupValues[1])
}

private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }

private fun key(
    data: ByteArray,
    at: Int,
) = Pubkey.fromBytes(data.copyOfRange(at, at + 32))

class Qa062DiscoveryKeysTest {
    @Test
    fun `Q-062-1 F-11 AC 1 every adapter has the discovery size, tag, offset and length of 6-7`() {
        for (row in ROWS) {
            val d = row.adapter.discovery
            assertEquals(row.size, d.dataSize, row.dexName)
            assertEquals(row.tagHex, d.typeTag?.let { hex(it) }, row.dexName)
            assertEquals(row.offset, d.sliceOffset, row.dexName)
            assertEquals(row.length, d.sliceLength, row.dexName)
            assertEquals(row.dexName, row.adapter.dexName)
        }
    }

    @Test
    fun `Q-062-2 F-11 AC 1 saved pool fixtures have the 6-7 size and type tag`() {
        for (row in ROWS) {
            for (name in row.fixtures) {
                val data = fixture(name)
                assertEquals(row.size, data.size, name)
                if (row.tagHex != null) assertEquals(row.tagHex, hex(data.copyOfRange(0, 8)), name)
            }
        }
    }

    @Test
    fun `Q-062-3 technical the slice at the 6-7 offset gives the mints and vaults QA cut from the bytes`() {
        for (row in ROWS) {
            for (name in row.fixtures) {
                val data = fixture(name)
                val address = fixtureAddress(name)
                val slice = data.copyOfRange(row.offset, row.offset + row.length)
                val keys = assertNotNull(row.adapter.decodeKeys(address, slice), name)
                assertEquals(key(slice, row.mintAAt), keys.mintA, "$name mint A")
                assertEquals(key(slice, row.mintBAt), keys.mintB, "$name mint B")
                assertEquals(key(slice, row.vaultAAt), keys.vaultA, "$name vault A")
                assertEquals(key(slice, row.vaultBAt), keys.vaultB, "$name vault B")
                assertEquals(address, keys.address, name)
                assertEquals(row.dexName, keys.dex, name)
            }
        }
    }

    @Test
    fun `Q-062-4 technical the slice keys equal decodePool of the same pool, in the same order`() {
        for (row in ROWS) {
            for (name in row.fixtures) {
                val data = fixture(name)
                val address = fixtureAddress(name)
                val slice = data.copyOfRange(row.offset, row.offset + row.length)
                val keys = assertNotNull(row.adapter.decodeKeys(address, slice), name)
                val static = assertNotNull(row.adapter.decodePool(address, SolanaAccount(row.adapter.programId, data)), name)
                assertEquals(static.mintA, keys.mintA, name)
                assertEquals(static.mintB, keys.mintB, name)
                assertEquals(static.vaultA, keys.vaultA, name)
                assertEquals(static.vaultB, keys.vaultB, name)
            }
        }
    }

    @Test
    fun `Q-062-5 technical a slice that is one byte too short gives null`() {
        for (row in ROWS) {
            val name = row.fixtures.first()
            val data = fixture(name)
            val slice = data.copyOfRange(row.offset, row.offset + row.length)
            assertNull(row.adapter.decodeKeys(fixtureAddress(name), slice.copyOf(slice.size - 1)), row.dexName)
        }
    }

    @Test
    fun `Q-062-6 technical an empty slice and a very short slice give null and do not crash`() {
        for (row in ROWS) {
            val address = fixtureAddress(row.fixtures.first())
            assertNull(row.adapter.decodeKeys(address, ByteArray(0)), row.dexName)
            assertNull(row.adapter.decodeKeys(address, ByteArray(1)), row.dexName)
            assertNull(row.adapter.decodeKeys(address, ByteArray(row.length / 2)), row.dexName)
        }
    }

    @Test
    fun `Q-062-7 technical the slice offset and length stay inside the pool size`() {
        for (row in ROWS) {
            val d = row.adapter.discovery
            assertEquals(true, d.sliceOffset + d.sliceLength <= d.dataSize, row.dexName)
        }
    }

    @Test
    fun `Q-062-8 6-7 CPMM and CLMM have the same tag and are told apart by program and size`() {
        val cpmm = ROWS[1]
        val clmm = ROWS[2]
        assertContentEquals(cpmm.adapter.discovery.typeTag, clmm.adapter.discovery.typeTag)
        assertEquals(false, cpmm.adapter.programId == clmm.adapter.programId)
        assertEquals(false, cpmm.adapter.discovery.dataSize == clmm.adapter.discovery.dataSize)
    }

    @Test
    fun `Q-062-9 6-7 a discovery slice from one DEX is not accepted as a pool of another by decodePool of the other`() {
        for (row in ROWS) {
            val data = fixture(row.fixtures.first())
            for (other in ROWS) {
                if (other === row) continue
                assertNull(other.adapter.decodePool(fixtureAddress(row.fixtures.first()), SolanaAccount(other.adapter.programId, data)), "${row.dexName} data read by ${other.dexName}")
            }
        }
    }
}
