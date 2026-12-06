package dexagg.solana.dex.qa119

// QA acceptance tests for SOLANADEXA-119: no mainnet default for the network or a program address in product code
// (architecture.md 13.2; SOLANADEXA-17 AC 1). Written from the acceptance criteria, before reading the product code.
// They use only the public API of solana-dex (Network, NetworkAddresses, DexAdapters, the five adapters, Pubkey) and
// QA's own source scan of `src/main` of the six product modules. Every test name starts with its scenario ID.

import dexagg.solana.dex.keys.Network
import dexagg.solana.dex.keys.NetworkAddresses
import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.meteora.dlmm.MeteoraDlmmAdapter
import dexagg.solana.dex.orca.whirlpools.OrcaWhirlpoolsAdapter
import dexagg.solana.dex.pool.DexAdapter
import dexagg.solana.dex.pool.DexAdapters
import dexagg.solana.dex.raydium.amm.RaydiumAmmAdapter
import dexagg.solana.dex.raydium.clmm.RaydiumClmmAdapter
import dexagg.solana.dex.raydium.cpmm.RaydiumCpmmAdapter
import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * * SOLANADEXA-17 AC 1 (mainnet unchanged): the five FR-1 adapters of the mainnet table keep the 6.5 program
 *   addresses and the 7.5 vault authorities.
 * * SOLANADEXA-17 AC 1 (devnet): the five FR-1 adapters of the devnet table use the devnet program addresses.
 * * Technical: no adapter is an object of a fixed network; each is a class whose first constructor parameter is
 *   `Network`; Raydium AMM v4 and CPMM are these classes and give the network's program.
 * * Technical: no constructor or function in `src/main` of the six modules has a default value for a `Network` or a
 *   `Pubkey` (program address, owner, vault authority). This is QA's own scan, not the Developer's test.
 */
class Qa119NoMainnetDefaultsTest {
    private fun key(text: String) = Pubkey.fromBase58(text)

    private fun adapters(network: Network): List<DexAdapter> = DexAdapters.of(network)

    // ---- SOLANADEXA-17 AC 1: the two tables through the public adapter list ----

    @Test
    fun `Q-119-1 F-17 AC 1 the five mainnet adapters use the 6_5 programs and the 7_5 vault authorities`() {
        val mainnet = adapters(Network.MAINNET)
        assertEquals(
            listOf("Raydium AMM v4", "Raydium CPMM", "Raydium CLMM", "Orca Whirlpools", "Meteora DLMM"),
            mainnet.map { it.dexName },
        )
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
        assertEquals(key("5Q544fKrFoe6tsEbD7S8EmxGTJYAKtTVhAW5Q5pge4j1"), NetworkAddresses.MAINNET.raydiumAmmVaultAuthority)
        assertEquals(key("GpMZbSM2GgvTKHJirzeGfMFoaZ8UR2X7F4v8vHTvxFbL"), NetworkAddresses.MAINNET.raydiumCpmmVaultAuthority)
    }

    @Test
    fun `Q-119-2 F-17 AC 1 the five devnet adapters use the 13_2 devnet programs`() {
        val devnet = adapters(Network.DEVNET)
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
        assertEquals(NetworkAddresses.MAINNET.orcaWhirlpools, NetworkAddresses.DEVNET.orcaWhirlpools)
        assertEquals(NetworkAddresses.MAINNET.meteoraDlmm, NetworkAddresses.DEVNET.meteoraDlmm)
    }

    // ---- Technical: each adapter is a class that takes the network ----

    @Test
    fun `Q-119-3 tech no adapter is an object and each first constructor parameter is the network`() {
        for (adapter in adapters(Network.MAINNET)) {
            val type = adapter.javaClass
            assertFalse(
                type.declaredFields.any { it.name == "INSTANCE" },
                "${type.simpleName} must be a class, not an object of a fixed network (13.2).",
            )
            val first = type.declaredConstructors.firstOrNull { !it.isSynthetic }
            assertTrue(first != null, "${type.simpleName} must have a public constructor.")
            assertEquals(
                Network::class.java,
                first!!.parameterTypes.first(),
                "${type.simpleName}: the first constructor parameter must be the network (13.2).",
            )
        }
        // The two Raydium adapters that were mainnet objects now take the network and follow it.
        assertEquals(key("DRaya7Kj3aMWQSy19kSjvmuwq9docCHofyP9kanQGaav"), RaydiumAmmAdapter(Network.DEVNET).programId)
        assertEquals(key("DRaycpLY18LhpbydsBWbVJtxpNv9oXPgjRSfpF2bWpYb"), RaydiumCpmmAdapter(Network.DEVNET).programId)
        assertEquals(key("675kPX9MHTjS2zt1qfr1NYHuzeLXfQM9H24wFSUt1Mp8"), RaydiumAmmAdapter(Network.MAINNET).programId)
        assertEquals(key("CPMMoo8L3F4NbTegBCKVNunggL7H1ZpdTHKxQB5qKP1C"), RaydiumCpmmAdapter(Network.MAINNET).programId)
        // The three other adapters still take the network first.
        assertEquals(key("CAMMCzo5YL8w4VFF8KVHrK22GGUsp5VTaW7grrKgrWqK"), RaydiumClmmAdapter(Network.MAINNET).programId)
        assertEquals(key("whirLbMiicVdio4qvUfM5KAg6Ct8VwpYzGff3uctyCc"), OrcaWhirlpoolsAdapter(Network.MAINNET).programId)
        assertEquals(key("LBUZKhRxPF3XUpBCjp4YzTKgLccjZhTSDM9YuVaPwxo"), MeteoraDlmmAdapter(Network.MAINNET).programId)
    }

    // ---- Technical: no default network or program address in product code ----

    @Test
    fun `Q-119-4 tech no product function or constructor has a default network or program address`() {
        val root = repositoryRoot()
        val violations = mutableListOf<String>()
        for (module in PRODUCT_MODULES) {
            val main = File(root, "$module/src/main")
            assertTrue(main.isDirectory, "Missing product module folder $main")
            main.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { file ->
                val text = file.readText()
                for (parameters in declarationParameterLists(text)) {
                    for (parameter in splitTopLevel(parameters)) {
                        val type = parameterType(parameter)
                        if ((type == "Network" || type == "Pubkey") && parameter.contains("=")) {
                            violations += "${file.relativeTo(root).invariantSeparatorsPath}: $parameter"
                        }
                    }
                }
            }
        }
        assertTrue(violations.isEmpty(), "A product declaration has a default network or program address: $violations")
    }

    /** The parameter lists of every `fun`, `constructor`, and class primary constructor in [text]. */
    private fun declarationParameterLists(text: String): List<String> {
        val lists = mutableListOf<String>()
        val declaration =
            Regex("""\b(?:fun\s+(?:<[^>\n]*>\s*)?[A-Za-z_][\w.]*\s*|constructor\s*|class\s+[A-Za-z_][\w]*(?:\s*<[^>\n]*>)?\s*)\( """.trim())
        var start = 0
        while (true) {
            val match = declaration.find(text, start) ?: break
            val open = match.range.last
            var depth = 0
            var index = open
            var inString = false
            while (index < text.length) {
                val c = text[index]
                if (inString) {
                    if (c == '\\') {
                        index += 2
                        continue
                    }
                    if (c == '"') inString = false
                } else {
                    when (c) {
                        '"' -> inString = true
                        '(', '[', '{' -> depth++
                        ')', ']', '}' -> {
                            depth--
                            if (depth == 0) break
                        }
                    }
                }
                index++
            }
            if (index < text.length && text[index] == ')') lists += text.substring(open + 1, index)
            start = index + 1
        }
        return lists
    }

    private fun splitTopLevel(parameters: String): List<String> {
        val parts = mutableListOf<String>()
        var depth = 0
        var inString = false
        var from = 0
        var index = 0
        while (index < parameters.length) {
            val c = parameters[index]
            if (inString) {
                if (c == '\\') {
                    index += 2
                    continue
                }
                if (c == '"') inString = false
            } else {
                when (c) {
                    '"' -> inString = true
                    '(', '[', '{' -> depth++
                    ')', ']', '}' -> depth--
                    ',' ->
                        if (depth == 0) {
                            parts += parameters.substring(from, index)
                            from = index + 1
                        }
                }
            }
            index++
        }
        parts += parameters.substring(from)
        return parts.map { it.trim() }.filter { it.isNotEmpty() }
    }

    /** `Network`, `Pubkey`, or null: the declared type of one parameter, without any default value. */
    private fun parameterType(parameter: String): String? {
        val beforeDefault = parameter.substringBefore("=")
        val match = Regex(""":\s*(Network|Pubkey)\b""").find(beforeDefault) ?: return null
        return match.groupValues[1]
    }

    private fun repositoryRoot(): File {
        var folder: File? = File(System.getProperty("user.dir")).absoluteFile
        while (folder != null) {
            if (File(folder, "settings.gradle.kts").isFile) return folder
            folder = folder.parentFile
        }
        error("Cannot find the repository root from ${System.getProperty("user.dir")}")
    }

    private companion object {
        val PRODUCT_MODULES = listOf("app", "core", "jupiter", "solana-rpc", "solana-dex", "solana-indexer")
    }
}
