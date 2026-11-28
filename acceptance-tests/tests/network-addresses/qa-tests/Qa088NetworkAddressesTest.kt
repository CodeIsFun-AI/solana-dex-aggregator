package dexagg.solana.dex.qa088

// QA acceptance tests for SOLANADEXA-88: the per-network address table in solana-dex (architecture.md 13.2).
// They are written from the acceptance criteria of the task and use only the public API of the module: Network,
// NetworkAddresses, DexAdapters, DexAdapter, PoolDiscovery, SolanaAccount, and the public address helpers of the
// three DEXes whose derived addresses are checked. Every test name starts with its scenario ID.

import dexagg.solana.dex.keys.Network
import dexagg.solana.dex.keys.NetworkAddresses
import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.meteora.dlmm.DlmmBinArrays
import dexagg.solana.dex.orca.whirlpools.WhirlpoolTickArrays
import dexagg.solana.dex.pool.DexAdapter
import dexagg.solana.dex.pool.DexAdapters
import dexagg.solana.dex.pool.SolanaAccount
import dexagg.solana.dex.raydium.clmm.ClmmTickArrays
import org.bouncycastle.math.ec.rfc8032.Ed25519
import org.junit.jupiter.api.Test
import java.io.File
import java.security.MessageDigest
import java.util.Base64
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * * SOLANADEXA-17 AC 1: with the mainnet table every adapter still accepts its mainnet pool and its discovery
 *   filter does not change (the whole suite proves the existing tests are unchanged).
 * * SOLANADEXA-17 AC 10 (address part): with the devnet table each adapter accepts a pool account owned by its
 *   devnet program and refuses the same account owned by the mainnet program. Orca Whirlpools and Meteora DLMM
 *   use the same program on both networks (13.2), so for them the one program is checked.
 * * Technical: the vault authorities are the PDAs of 13.2; the devnet tick array and bin array match SDK-made
 *   values; no mainnet address is written outside the table; DexAdapters gives the five FR-1 adapters.
 */
class Qa088NetworkAddressesTest {
    private fun key(text: String) = Pubkey.fromBase58(text)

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

    private fun failsOnOwner(
        dexName: String,
        fixtureName: String,
    ) {
        val mainnet = adapter(Network.MAINNET, dexName)
        val devnet = adapter(Network.DEVNET, dexName)
        val data = fixture(fixtureName)
        val anyKey = key("11111111111111111111111111111111")

        assertNotEquals(devnet.programId, mainnet.programId, "$dexName must have another program on devnet (13.2).")
        assertNotNull(
            devnet.decodePool(anyKey, SolanaAccount(devnet.programId, data)),
            "SOLANADEXA-17 AC 10: the devnet $dexName must accept a pool account of its devnet program.",
        )
        assertNull(
            devnet.decodePool(anyKey, SolanaAccount(mainnet.programId, data)),
            "SOLANADEXA-17 AC 10: the devnet $dexName must refuse the same account owned by the mainnet program.",
        )
    }

    // ---- SOLANADEXA-17 AC 1: mainnet unchanged ----

    @Test
    fun `Q-088-1 F-17 AC 1 the mainnet table holds the 6_5 programs and the 7_5 vault authorities`() {
        val mainnet = NetworkAddresses.of(Network.MAINNET)
        assertEquals(Network.MAINNET, mainnet.network)
        assertEquals(key("675kPX9MHTjS2zt1qfr1NYHuzeLXfQM9H24wFSUt1Mp8"), mainnet.raydiumAmmV4)
        assertEquals(key("CPMMoo8L3F4NbTegBCKVNunggL7H1ZpdTHKxQB5qKP1C"), mainnet.raydiumCpmm)
        assertEquals(key("CAMMCzo5YL8w4VFF8KVHrK22GGUsp5VTaW7grrKgrWqK"), mainnet.raydiumClmm)
        assertEquals(key("whirLbMiicVdio4qvUfM5KAg6Ct8VwpYzGff3uctyCc"), mainnet.orcaWhirlpools)
        assertEquals(key("LBUZKhRxPF3XUpBCjp4YzTKgLccjZhTSDM9YuVaPwxo"), mainnet.meteoraDlmm)
        assertEquals(key("5Q544fKrFoe6tsEbD7S8EmxGTJYAKtTVhAW5Q5pge4j1"), mainnet.raydiumAmmVaultAuthority)
        assertEquals(key("GpMZbSM2GgvTKHJirzeGfMFoaZ8UR2X7F4v8vHTvxFbL"), mainnet.raydiumCpmmVaultAuthority)
    }

    @Test
    fun `Q-088-2 F-17 AC 1 each mainnet adapter still accepts its pool and keeps the 6_7 discovery filter`() {
        val cases =
            listOf(
                // DEX, fixture, pool size, type tag hex (6.7)
                listOf("Raydium AMM v4", "raydium-amm-sol-usdc-pool", "752", ""),
                listOf("Raydium CPMM", "raydium-cpmm-sol-ego-pool", "637", "f7ede3f5d7c3de46"),
                listOf("Raydium CLMM", "raydium-clmm-sol-usdc-ts1-pool", "1544", "f7ede3f5d7c3de46"),
                listOf("Orca Whirlpools", "orca-whirlpools-sol-usdc-ts4-pool", "653", "3f95d10ce1806309"),
                listOf("Meteora DLMM", "meteora-dlmm-sol-usdc-bs4-pair", "904", "210b3162b565b10d"),
            )
        for ((dexName, fixtureName, size, tagHex) in cases) {
            val mainnet = adapter(Network.MAINNET, dexName)
            assertNotNull(
                mainnet.decodePool(key("11111111111111111111111111111111"), SolanaAccount(mainnet.programId, fixture(fixtureName))),
                "F-17 AC 1: the mainnet $dexName must still accept its mainnet pool account.",
            )
            assertEquals(size.toInt(), mainnet.discovery.dataSize, "$dexName pool size (6.7)")
            assertEquals(tagHex, mainnet.discovery.typeTag?.joinToString("") { "%02x".format(it) } ?: "", "$dexName type tag (6.7)")
        }
    }

    // ---- SOLANADEXA-17 AC 10 (address part): the devnet table ----

    @Test
    fun `Q-088-3 F-17 AC 10 the devnet Raydium AMM v4 adapter accepts the devnet owner and refuses the mainnet owner`() =
        failsOnOwner("Raydium AMM v4", "raydium-amm-sol-usdc-pool")

    @Test
    fun `Q-088-4 F-17 AC 10 the devnet Raydium CPMM adapter accepts the devnet owner and refuses the mainnet owner`() =
        failsOnOwner("Raydium CPMM", "raydium-cpmm-sol-ego-pool")

    @Test
    fun `Q-088-5 F-17 AC 10 the devnet Raydium CLMM adapter accepts the devnet owner and refuses the mainnet owner`() =
        failsOnOwner("Raydium CLMM", "raydium-clmm-sol-usdc-ts1-pool")

    @Test
    fun `Q-088-6 F-17 AC 10 the Orca adapter of both networks accepts an account of the one Orca program`() {
        val mainnet = adapter(Network.MAINNET, "Orca Whirlpools")
        val devnet = adapter(Network.DEVNET, "Orca Whirlpools")
        assertEquals(
            mainnet.programId,
            devnet.programId,
            "13.2: Orca Whirlpools has the same program on devnet and mainnet.",
        )
        assertNotNull(
            devnet.decodePool(
                key("11111111111111111111111111111111"),
                SolanaAccount(devnet.programId, fixture("orca-whirlpools-sol-usdc-ts4-pool")),
            ),
            "F-17 AC 10: the devnet Orca adapter must accept a pool account of the Orca program.",
        )
    }

    @Test
    fun `Q-088-7 F-17 AC 10 the DLMM adapter of both networks accepts an account of the one DLMM program`() {
        val mainnet = adapter(Network.MAINNET, "Meteora DLMM")
        val devnet = adapter(Network.DEVNET, "Meteora DLMM")
        assertEquals(
            mainnet.programId,
            devnet.programId,
            "13.2: Meteora DLMM has the same program on devnet and mainnet.",
        )
        assertNotNull(
            devnet.decodePool(
                key("11111111111111111111111111111111"),
                SolanaAccount(devnet.programId, fixture("meteora-dlmm-sol-usdc-bs4-pair")),
            ),
            "F-17 AC 10: the devnet DLMM adapter must accept a pool account of the DLMM program.",
        )
    }

    // ---- Technical: the vault authorities are PDAs (13.2) ----

    @Test
    fun `Q-088-8 technical each vault authority of both networks is the PDA of its program`() {
        val ammSeed = "amm authority".toByteArray(Charsets.US_ASCII)
        val cpmmSeed = "vault_and_lp_mint_auth_seed".toByteArray(Charsets.US_ASCII)
        for (addresses in listOf(NetworkAddresses.of(Network.MAINNET), NetworkAddresses.of(Network.DEVNET))) {
            assertEquals(
                pda(listOf(ammSeed), addresses.raydiumAmmV4),
                addresses.raydiumAmmVaultAuthority,
                "13.2: the AMM v4 authority of ${addresses.network} must be the PDA of its program.",
            )
            assertEquals(
                pda(listOf(cpmmSeed), addresses.raydiumCpmm),
                addresses.raydiumCpmmVaultAuthority,
                "13.2: the CPMM authority of ${addresses.network} must be the PDA of its program.",
            )
        }
        // The rule itself is checked against the mainnet authorities of 7.5, made outside this code.
        assertEquals(
            key("5Q544fKrFoe6tsEbD7S8EmxGTJYAKtTVhAW5Q5pge4j1"),
            pda(listOf(ammSeed), key("675kPX9MHTjS2zt1qfr1NYHuzeLXfQM9H24wFSUt1Mp8")),
        )
    }

    // ---- Technical: devnet derived addresses match the DEX SDK-made values ----

    // Source of the expected values: solana-dex/src/test/resources/fixtures/devnet-derived-addresses.txt. It names
    // the SDK packages, versions, and calls that made them (raydium-sdk-v2 0.2.85-alpha, whirlpools-sdk 0.22.0,
    // @meteora-ag/dlmm 1.9.14). The pool key is the same for every DEX.
    private val sdkPool = "So11111111111111111111111111111111111111112"

    @Test
    fun `Q-088-9 technical the devnet CLMM adapter names the SDK tick array and bitmap extension`() {
        val devnet = NetworkAddresses.of(Network.DEVNET)
        // The SDK says tick array start index -24000 of this pool has address Cckcr... and the extension is HoRws...
        val pool = key(sdkPool)
        val sdkTickArray = key("CckcrPFQzVkn3TvJnejLkiSmHugxtqCt8qQpiAFVMmhk")
        val sdkExtension = key("HoRwsJNAkm2igPzQuLvM1xZfugHCm4aDb3fdZSrttxiW")

        // The product's derivation with the devnet program gives the SDK values.
        assertEquals(sdkTickArray, ClmmTickArrays.tickArrayAddress(pool, -24000, devnet.raydiumClmm))
        assertEquals(sdkExtension, ClmmTickArrays.bitmapExtensionAddress(pool, devnet.raydiumClmm))
        // My own PDA rule (6.1) gives them too.
        assertEquals(sdkTickArray, pda(listOf("tick_array".toByteArray(), pool.toBytes(), i32(-24000)), devnet.raydiumClmm))
        assertEquals(sdkExtension, pda(listOf("pool_tick_array_bitmap_extension".toByteArray(), pool.toBytes()), devnet.raydiumClmm))

        // And the devnet adapter itself names them for this pool's account.
        val clmm = adapter(Network.DEVNET, "Raydium CLMM")
        val poolAccount = SolanaAccount(devnet.raydiumClmm, fixture("raydium-clmm-sol-usdc-ts1-pool"))
        val static = assertNotNull(clmm.decodePool(pool, poolAccount))
        val live = clmm.liveAccounts(static, poolAccount, emptyMap())
        assertTrue(sdkExtension in live, "The devnet CLMM adapter must read the SDK's devnet bitmap extension.")
        assertTrue(sdkTickArray in live, "The devnet CLMM adapter must read the SDK's devnet tick array.")
    }

    @Test
    fun `Q-088-10 technical the devnet Whirlpools tick array matches the SDK`() {
        val devnet = NetworkAddresses.of(Network.DEVNET)
        val pool = key(sdkPool)
        val sdkTickArray = key("FuANoqFjyHAYggMJZ7WPmTgEchQgamupwnEFBgvrqwXx")
        val sdkOracle = key("5sUfZjqEC7nYT54S5zp5UYxRQCFKgmiFX7zQGpqYjGhL")

        assertEquals(sdkTickArray, WhirlpoolTickArrays.tickArrayAddress(pool, -23640, devnet.orcaWhirlpools))
        assertEquals(sdkOracle, WhirlpoolTickArrays.oracleAddress(pool, devnet.orcaWhirlpools))
        // The SDK seeds the start index as text; my own rule gives the same address.
        assertEquals(
            sdkTickArray,
            pda(listOf("tick_array".toByteArray(), pool.toBytes(), "-23640".toByteArray()), devnet.orcaWhirlpools),
        )
    }

    @Test
    fun `Q-088-11 technical the devnet DLMM bin array matches the SDK`() {
        val devnet = NetworkAddresses.of(Network.DEVNET)
        val pool = key(sdkPool)
        val sdkBinArray = key("AjVFJsRVpyJkUSr9ArzNugfZCp2CKwjA5yQMmMc8FTGF")
        val sdkExtension = key("82KEXfQ8oMkoXVVx5q7UYShznWvSN4LVWH3Z7bKHhrGQ")

        assertEquals(sdkBinArray, DlmmBinArrays.binArrayAddress(pool, 0, devnet.meteoraDlmm))
        assertEquals(sdkExtension, DlmmBinArrays.bitmapExtensionAddress(pool, devnet.meteoraDlmm))
        // The SDK seeds the index as a 64-bit little-endian number; my own rule gives the same address.
        assertEquals(
            sdkBinArray,
            pda(listOf("bin_array".toByteArray(), pool.toBytes(), ByteArray(8)), devnet.meteoraDlmm),
        )
    }

    // ---- Technical: no mainnet address outside the table ----

    @Test
    fun `Q-088-12 technical no mainnet program address is written outside the table`() {
        val addresses =
            listOf(
                "675kPX9MHTjS2zt1qfr1NYHuzeLXfQM9H24wFSUt1Mp8",
                "CPMMoo8L3F4NbTegBCKVNunggL7H1ZpdTHKxQB5qKP1C",
                "CAMMCzo5YL8w4VFF8KVHrK22GGUsp5VTaW7grrKgrWqK",
                "whirLbMiicVdio4qvUfM5KAg6Ct8VwpYzGff3uctyCc",
                "LBUZKhRxPF3XUpBCjp4YzTKgLccjZhTSDM9YuVaPwxo",
                "5Q544fKrFoe6tsEbD7S8EmxGTJYAKtTVhAW5Q5pge4j1",
                "GpMZbSM2GgvTKHJirzeGfMFoaZ8UR2X7F4v8vHTvxFbL",
            )
        val root = repositoryRoot()
        val table = "solana-dex/src/main/kotlin/dexagg/solana/dex/keys/NetworkAddresses.kt"
        val sources =
            PRODUCT_MODULES.flatMap { module ->
                val main = File(root, "$module/src/main")
                check(main.isDirectory) { "Missing product module folder $main" }
                main.walkTopDown().filter { it.isFile }
            }
        for (address in addresses) {
            val holders =
                sources
                    .filter { it.relativeTo(root).path != table }
                    .filter { address in String(it.readBytes(), Charsets.ISO_8859_1) }
                    .map { it.relativeTo(root).path }
            assertTrue(holders.isEmpty(), "13.2: $address is written outside the table in $holders")
        }
    }

    // ---- Technical: DexAdapters is the one list, for each network ----

    @Test
    fun `Q-088-13 technical DexAdapters gives the five FR-1 adapters of each network`() {
        val names = setOf("Raydium AMM v4", "Raydium CPMM", "Raydium CLMM", "Orca Whirlpools", "Meteora DLMM")
        for (network in Network.values()) {
            val addresses = NetworkAddresses.of(network)
            val adapters = DexAdapters.of(network)
            assertEquals(5, adapters.size, "$network must get the five FR-1 adapters.")
            assertEquals(names, adapters.map { it.dexName }.toSet(), "$network adapter names")
            assertEquals(5, adapters.map { it.programId }.toSet().size, "$network adapters must have 5 different programs.")
            assertEquals(
                mapOf(
                    "Raydium AMM v4" to addresses.raydiumAmmV4,
                    "Raydium CPMM" to addresses.raydiumCpmm,
                    "Raydium CLMM" to addresses.raydiumClmm,
                    "Orca Whirlpools" to addresses.orcaWhirlpools,
                    "Meteora DLMM" to addresses.meteoraDlmm,
                ),
                adapters.associate { it.dexName to it.programId },
                "$network adapters must take their programs from the table.",
            )
        }
    }

    // ---- Helpers ----

    /** The PDA rule of 6.1, written here independently of the product code. */
    private fun pda(
        seeds: List<ByteArray>,
        programId: Pubkey,
    ): Pubkey {
        val marker = "ProgramDerivedAddress".toByteArray(Charsets.US_ASCII)
        for (bump in 255 downTo 0) {
            val digest = MessageDigest.getInstance("SHA-256")
            seeds.forEach { digest.update(it) }
            digest.update(bump.toByte())
            digest.update(programId.toBytes())
            digest.update(marker)
            val hash = digest.digest()
            if (!Ed25519.validatePublicKeyPartial(hash, 0)) return Pubkey.fromBytes(hash)
        }
        error("No bump gives a program address for $programId.")
    }

    private fun i32(value: Int): ByteArray = java.nio.ByteBuffer.allocate(4).putInt(value).array()

    private fun repositoryRoot(): File {
        var folder: File? = File(System.getProperty("user.dir")).absoluteFile
        while (folder != null) {
            if (File(folder, "settings.gradle.kts").isFile &&
                File(folder, "solana-dex/src/main/kotlin/dexagg/solana/dex/keys/NetworkAddresses.kt").isFile
            ) {
                return folder
            }
            folder = folder.parentFile
        }
        error("Cannot find the repository root from ${System.getProperty("user.dir")}")
    }

    private companion object {
        val PRODUCT_MODULES = listOf("app", "core", "jupiter", "solana-rpc", "solana-dex", "solana-indexer")
    }
}