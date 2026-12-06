package dexagg.solana.dex.keys

import dexagg.solana.dex.pool.DexAdapters
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The per-network address table and the one list of adapters (architecture.md 13.2, SOLANADEXA-88).
 */
class NetworkAddressesTest {
    private fun key(text: String) = Pubkey.fromBase58(text)

    @Test
    fun `the mainnet table is the addresses of 6_5 and 7_5`() {
        val mainnet = NetworkAddresses.MAINNET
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
    fun `the devnet table is the addresses of 13_2 and Orca and Meteora stay the same`() {
        val devnet = NetworkAddresses.DEVNET
        assertEquals(Network.DEVNET, devnet.network)
        assertEquals(key("DRaya7Kj3aMWQSy19kSjvmuwq9docCHofyP9kanQGaav"), devnet.raydiumAmmV4)
        assertEquals(key("DRaycpLY18LhpbydsBWbVJtxpNv9oXPgjRSfpF2bWpYb"), devnet.raydiumCpmm)
        assertEquals(key("DRayAUgENGQBKVaX8owNhgzkEDyoHTGVEGHVJT1E9pfH"), devnet.raydiumClmm)
        assertEquals(NetworkAddresses.MAINNET.orcaWhirlpools, devnet.orcaWhirlpools)
        assertEquals(NetworkAddresses.MAINNET.meteoraDlmm, devnet.meteoraDlmm)
    }

    @Test
    fun `each vault authority of both networks is the PDA of its program`() {
        val ammSeed = "amm authority".toByteArray(Charsets.US_ASCII)
        val cpmmSeed = "vault_and_lp_mint_auth_seed".toByteArray(Charsets.US_ASCII)
        for (addresses in listOf(NetworkAddresses.MAINNET, NetworkAddresses.DEVNET)) {
            assertEquals(
                findProgramAddress(listOf(ammSeed), addresses.raydiumAmmV4).address,
                addresses.raydiumAmmVaultAuthority,
                "AMM v4 authority of ${addresses.network}",
            )
            assertEquals(
                findProgramAddress(listOf(cpmmSeed), addresses.raydiumCpmm).address,
                addresses.raydiumCpmmVaultAuthority,
                "CPMM authority of ${addresses.network}",
            )
        }
    }

    @Test
    fun `DexAdapters gives the five FR-1 adapters of each network`() {
        val names = listOf("Raydium AMM v4", "Raydium CPMM", "Raydium CLMM", "Orca Whirlpools", "Meteora DLMM")

        val mainnet = DexAdapters.of(Network.MAINNET)
        assertEquals(5, mainnet.size)
        assertEquals(names, mainnet.map { it.dexName })
        assertEquals(
            listOf(
                "675kPX9MHTjS2zt1qfr1NYHuzeLXfQM9H24wFSUt1Mp8",
                "CPMMoo8L3F4NbTegBCKVNunggL7H1ZpdTHKxQB5qKP1C",
                "CAMMCzo5YL8w4VFF8KVHrK22GGUsp5VTaW7grrKgrWqK",
                "whirLbMiicVdio4qvUfM5KAg6Ct8VwpYzGff3uctyCc",
                "LBUZKhRxPF3XUpBCjp4YzTKgLccjZhTSDM9YuVaPwxo",
            ),
            mainnet.map { it.programId.toBase58() },
        )

        val devnet = DexAdapters.of(Network.DEVNET)
        assertEquals(5, devnet.size)
        assertEquals(names, devnet.map { it.dexName })
        assertEquals(
            listOf(
                "DRaya7Kj3aMWQSy19kSjvmuwq9docCHofyP9kanQGaav",
                "DRaycpLY18LhpbydsBWbVJtxpNv9oXPgjRSfpF2bWpYb",
                "DRayAUgENGQBKVaX8owNhgzkEDyoHTGVEGHVJT1E9pfH",
                "whirLbMiicVdio4qvUfM5KAg6Ct8VwpYzGff3uctyCc",
                "LBUZKhRxPF3XUpBCjp4YzTKgLccjZhTSDM9YuVaPwxo",
            ),
            devnet.map { it.programId.toBase58() },
        )
    }

    @Test
    fun `no mainnet address is written outside the table`() {
        val root = repositoryRoot()
        val holders = mainnetAddressHolders(root)
        assertTrue(holders.isEmpty(), "A mainnet address is written outside the table: $holders")
    }

    @Test
    fun `the scan reports a mainnet address in another file named NetworkAddresses_kt`() {
        val root = Files.createTempDirectory("scan").toFile()
        try {
            PRODUCT_MODULES.forEach { module -> File(root, "$module/src/main").mkdirs() }
            // The table itself: left out because of its path, not because of its file name (SOLANADEXA-119, R2-1).
            val table = File(root, TABLE_PATH)
            table.parentFile.mkdirs()
            table.writeText(MAINNET_ADDRESSES.first())
            // A copy of the table in another module with the same file name: reported.
            val copy = File(root, "app/src/main/kotlin/dexagg/app/probe/NetworkAddresses.kt")
            copy.parentFile.mkdirs()
            copy.writeText(MAINNET_ADDRESSES.first())

            assertEquals(listOf("app/src/main/kotlin/dexagg/app/probe/NetworkAddresses.kt"), mainnetAddressHolders(root))
        } finally {
            root.deleteRecursively()
        }
    }

    /** Each product file that writes a mainnet address of the table, with its path from [root]; the table is left out. */
    private fun mainnetAddressHolders(root: File): List<String> =
        productSources(root).mapNotNull { file ->
            val text = file.readText()
            if (MAINNET_ADDRESSES.any { it in text }) file.relativeTo(root).invariantSeparatorsPath else null
        }

    /** Every file under `src/main` of the Kotlin product modules (architecture.md 13.2), without the table file. */
    private fun productSources(root: File): List<File> =
        PRODUCT_MODULES.flatMap { module ->
            val main = File(root, "$module/src/main")
            check(main.isDirectory) { "Missing product module folder $main" }
            main
                .walkTopDown()
                .filter { it.isFile && it.relativeTo(root).invariantSeparatorsPath != TABLE_PATH }
                .toList()
        }

    private fun repositoryRoot(): File =
        sourceDir()
            .parentFile.parentFile.parentFile.parentFile

    /** The `src/main/kotlin` folder of this module; the test may run from the module or the repository root. */
    private fun sourceDir(): File {
        val table = "dexagg/solana/dex/keys/NetworkAddresses.kt"
        var folder: File? = File(System.getProperty("user.dir")).absoluteFile
        while (folder != null) {
            if (File(folder, "src/main/kotlin/$table").isFile) return File(folder, "src/main/kotlin")
            if (File(folder, "solana-dex/src/main/kotlin/$table").isFile) return File(folder, "solana-dex/src/main/kotlin")
            folder = folder.parentFile
        }
        error("Cannot find src/main/kotlin from ${System.getProperty("user.dir")}")
    }

    private companion object {
        val PRODUCT_MODULES = listOf("app", "core", "jupiter", "solana-rpc", "solana-dex", "solana-indexer")

        /** The only product file that may hold a mainnet address, found by its path from the repository root (13.2). */
        const val TABLE_PATH = "solana-dex/src/main/kotlin/dexagg/solana/dex/keys/NetworkAddresses.kt"

        val MAINNET_ADDRESSES =
            listOf(
                "675kPX9MHTjS2zt1qfr1NYHuzeLXfQM9H24wFSUt1Mp8",
                "CPMMoo8L3F4NbTegBCKVNunggL7H1ZpdTHKxQB5qKP1C",
                "CAMMCzo5YL8w4VFF8KVHrK22GGUsp5VTaW7grrKgrWqK",
                "whirLbMiicVdio4qvUfM5KAg6Ct8VwpYzGff3uctyCc",
                "LBUZKhRxPF3XUpBCjp4YzTKgLccjZhTSDM9YuVaPwxo",
                "5Q544fKrFoe6tsEbD7S8EmxGTJYAKtTVhAW5Q5pge4j1",
                "GpMZbSM2GgvTKHJirzeGfMFoaZ8UR2X7F4v8vHTvxFbL",
            )
    }
}
