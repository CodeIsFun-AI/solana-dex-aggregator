package dexagg.solana.dex.pool

import dexagg.core.market.QuoteResult
import dexagg.solana.dex.keys.Network
import dexagg.solana.dex.keys.NetworkAddresses
import dexagg.solana.dex.keys.ProgramIds
import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.raydium.amm.AmmInfoLayout
import dexagg.solana.dex.raydium.amm.RaydiumAmmStatic
import dexagg.solana.dex.raydium.clmm.ClmmTickArrays
import dexagg.solana.dex.raydium.clmm.RaydiumClmmStatic
import dexagg.solana.dex.raydium.cpmm.CpmmLayout
import dexagg.solana.dex.raydium.cpmm.RaydiumCpmmStatic
import dexagg.solana.dex.token.MintData
import org.junit.jupiter.api.Test
import java.math.BigInteger
import java.time.Instant
import java.util.Base64
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * SOLANADEXA-17 AC 10 (address part): with the devnet table, each adapter accepts a pool account owned by its
 * devnet program and refuses the same account owned by the mainnet program. Orca Whirlpools and Meteora DLMM use
 * the same program address on both networks (architecture.md 13.2), so for them the two owners are the same;
 * their tests check that one address instead.
 *
 * The tests after the decode checks go through the devnet adapters past `decodePool`: the live accounts, the build,
 * and the spot price. They use addresses derived from the devnet program of the table, so a helper that falls back
 * to its mainnet default fails them (Review R1-1 of SOLANADEXA-88).
 */
class PerNetworkAdapterTest {
    private val pool = Pubkey.fromBase58("11111111111111111111111111111111")

    private val noFee = MintData(6, null, null)
    private val context = BuildContext(5, Instant.parse("2026-01-01T00:00:00Z"), Instant.parse("2026-01-01T00:00:00Z"), noFee, noFee)

    private fun fixture(name: String): ByteArray {
        val text =
            checkNotNull(javaClass.getResourceAsStream("/fixtures/$name.b64")) { "Missing fixture $name" }
                .bufferedReader()
                .readLines()
                .filterNot { it.startsWith("#") || it.isBlank() }
                .joinToString("")
        return Base64.getDecoder().decode(text)
    }

    private fun key(text: String) = Pubkey.fromBase58(text)

    private fun adapter(
        network: Network,
        dexName: String,
    ): DexAdapter = DexAdapters.of(network).single { it.dexName == dexName }

    private fun checkDifferentProgram(
        dexName: String,
        fixtureName: String,
    ) {
        val mainnet = adapter(Network.MAINNET, dexName)
        val devnet = adapter(Network.DEVNET, dexName)
        val data = fixture(fixtureName)

        assertNotEquals(mainnet.programId, devnet.programId, "$dexName must have another program on devnet.")
        assertNotNull(
            devnet.decodePool(pool, SolanaAccount(devnet.programId, data)),
            "SOLANADEXA-17 AC 10: $dexName must accept an account of its devnet program.",
        )
        assertNull(
            devnet.decodePool(pool, SolanaAccount(mainnet.programId, data)),
            "SOLANADEXA-17 AC 10: $dexName must refuse an account of the mainnet program.",
        )
    }

    private fun checkSameProgram(
        dexName: String,
        fixtureName: String,
    ) {
        val mainnet = adapter(Network.MAINNET, dexName)
        val devnet = adapter(Network.DEVNET, dexName)

        assertEquals(mainnet.programId, devnet.programId, "$dexName must use the same program on both networks (13.2).")
        assertNotNull(
            devnet.decodePool(pool, SolanaAccount(devnet.programId, fixture(fixtureName))),
            "SOLANADEXA-17 AC 10: $dexName must accept an account of the one program of both networks.",
        )
    }

    @Test
    fun `Raydium AMM v4 follows the devnet program`() = checkDifferentProgram("Raydium AMM v4", "raydium-amm-sol-usdc-pool")

    @Test
    fun `Raydium CPMM follows the devnet program`() = checkDifferentProgram("Raydium CPMM", "raydium-cpmm-sol-ego-pool")

    @Test
    fun `Raydium CLMM follows the devnet program`() = checkDifferentProgram("Raydium CLMM", "raydium-clmm-sol-usdc-ts1-pool")

    @Test
    fun `Orca Whirlpools uses the same program on both networks`() =
        checkSameProgram("Orca Whirlpools", "orca-whirlpools-sol-usdc-ts4-pool")

    @Test
    fun `Meteora DLMM uses the same program on both networks`() = checkSameProgram("Meteora DLMM", "meteora-dlmm-sol-usdc-bs4-pair")

    // ---- the devnet adapters past decodePool ----

    private val clmmPool = "8sLbNZoA1cfnvMJLPfp98ZLAnFSYCFApfJKMbiXNLwxj"
    private val clmmStarts = listOf(-23940L, -23760L, -23700L, -23640L, -24000L, -24060L, -24120L)

    private fun clmmTickArrayFile(start: Long) = "raydium-clmm-sol-usdc-ts1-tickarray${if (start < 0) "m" else "p"}${Math.abs(start)}"

    private fun devnetClmmRead(): Triple<DexAdapter, RaydiumClmmStatic, SolanaAccount> {
        val devnet = NetworkAddresses.of(Network.DEVNET)
        val adapter = adapter(Network.DEVNET, "Raydium CLMM")
        val address = key(clmmPool)
        val poolAccount = SolanaAccount(devnet.raydiumClmm, fixture("raydium-clmm-sol-usdc-ts1-pool"))
        val static = assertIs<RaydiumClmmStatic>(assertNotNull(adapter.decodePool(address, poolAccount)))
        return Triple(adapter, static, poolAccount)
    }

    @Test
    fun `the Raydium CLMM adapter of devnet names the devnet extension and tick arrays`() {
        val devnet = NetworkAddresses.of(Network.DEVNET)
        val (adapter, static, poolAccount) = devnetClmmRead()
        val address = key(clmmPool)
        val expected =
            listOf(
                static.vaultA,
                static.vaultB,
                static.ammConfig,
                ClmmTickArrays.bitmapExtensionAddress(address, devnet.raydiumClmm),
            ) + clmmStarts.map { ClmmTickArrays.tickArrayAddress(address, it, devnet.raydiumClmm) }

        assertEquals(expected, adapter.liveAccounts(static, poolAccount, emptyMap()))

        val mainnet = adapter(Network.MAINNET, "Raydium CLMM")
        val mainnetPool = SolanaAccount(NetworkAddresses.MAINNET.raydiumClmm, poolAccount.data)
        val mainnetLive = mainnet.liveAccounts(static, mainnetPool, emptyMap())
        assertNotEquals(mainnetLive[3], expected[3], "The devnet bitmap extension must not be the mainnet one.")
        assertNotEquals(mainnetLive.drop(4), expected.drop(4), "The devnet tick arrays must not be the mainnet ones.")
    }

    @Test
    fun `the Raydium CLMM adapter of devnet builds and prices the pool from devnet accounts`() {
        val devnet = NetworkAddresses.of(Network.DEVNET)
        val (adapter, static, poolAccount) = devnetClmmRead()
        val address = key(clmmPool)
        val accounts =
            mapOf(
                static.vaultA to SolanaAccount(ProgramIds.SPL_TOKEN, fixture("raydium-clmm-sol-usdc-ts1-vault0")),
                static.vaultB to SolanaAccount(ProgramIds.SPL_TOKEN, fixture("raydium-clmm-sol-usdc-ts1-vault1")),
                static.ammConfig to SolanaAccount(devnet.raydiumClmm, fixture("raydium-clmm-sol-usdc-ts1-config")),
                ClmmTickArrays.bitmapExtensionAddress(address, devnet.raydiumClmm) to
                    SolanaAccount(devnet.raydiumClmm, fixture("raydium-clmm-sol-usdc-ts1-bitmap-extension")),
            ) +
                clmmStarts.associate {
                    ClmmTickArrays.tickArrayAddress(address, it, devnet.raydiumClmm) to
                        SolanaAccount(devnet.raydiumClmm, fixture(clmmTickArrayFile(it)))
                }

        val built = assertIs<BuildResult.Built>(adapter.buildPool(static, poolAccount, accounts, context))
        // the same amount through the mainnet pool gives this output (vectors/raydium-clmm.csv, ts1)
        assertEquals(
            QuoteResult.Filled(BigInteger.valueOf(91_648_673)),
            built.pool.quote(built.pool.tokenA, BigInteger.valueOf(1_000_000_000)),
        )

        val sqrt = BigInteger("5586650426620430255")
        assertEquals(
            PriceFraction(sqrt * sqrt, BigInteger.ONE.shiftLeft(128)),
            adapter.spotPrice(static, poolAccount, BigInteger.ZERO to BigInteger.ZERO),
        )
    }

    @Test
    fun `the Raydium AMM v4 adapter of devnet builds and prices the pool from devnet accounts`() {
        val devnet = NetworkAddresses.of(Network.DEVNET)
        val adapter = adapter(Network.DEVNET, "Raydium AMM v4")
        val address = key("58oQChx4yWmvKdwLLZzBi4ChoCc2fqCUWBkwMihLYQo2")
        val poolAccount = SolanaAccount(devnet.raydiumAmmV4, fixture("raydium-amm-sol-usdc-pool"))
        val static = assertIs<RaydiumAmmStatic>(assertNotNull(adapter.decodePool(address, poolAccount)))
        val coin = SolanaAccount(ProgramIds.SPL_TOKEN, fixture("raydium-amm-sol-usdc-coin-vault"))
        val pc = SolanaAccount(ProgramIds.SPL_TOKEN, fixture("raydium-amm-sol-usdc-pc-vault"))

        assertIs<BuildResult.Built>(
            adapter.buildPool(static, poolAccount, mapOf(static.vaultA to coin, static.vaultB to pc), context),
        )

        val coinAmount = AmmInfoLayout.u64(coin.data, AmmInfoLayout.TOKEN_AMOUNT)
        val pcAmount = AmmInfoLayout.u64(pc.data, AmmInfoLayout.TOKEN_AMOUNT)
        val expected =
            PriceFraction(
                pcAmount - AmmInfoLayout.u64(poolAccount.data, AmmInfoLayout.NEED_TAKE_PNL_PC),
                coinAmount - AmmInfoLayout.u64(poolAccount.data, AmmInfoLayout.NEED_TAKE_PNL_COIN),
            )
        assertEquals(expected, adapter.spotPrice(static, poolAccount, coinAmount to pcAmount))
    }

    @Test
    fun `the Raydium CPMM adapter of devnet builds and prices the pool from devnet accounts`() {
        val devnet = NetworkAddresses.of(Network.DEVNET)
        val adapter = adapter(Network.DEVNET, "Raydium CPMM")
        val address = key("HKRn6cDo5ACgWYY4N52ScCNzziAMSgS5YaEfwsBu4nu3")
        val poolAccount = SolanaAccount(devnet.raydiumCpmm, fixture("raydium-cpmm-sol-ego-pool"))
        val static = assertIs<RaydiumCpmmStatic>(assertNotNull(adapter.decodePool(address, poolAccount)))
        val vault0 = SolanaAccount(ProgramIds.SPL_TOKEN, fixture("raydium-cpmm-sol-ego-vault0"))
        val vault1 = SolanaAccount(ProgramIds.SPL_TOKEN, fixture("raydium-cpmm-sol-ego-vault1"))
        val config = SolanaAccount(devnet.raydiumCpmm, fixture("raydium-cpmm-sol-ego-config"))

        assertIs<BuildResult.Built>(
            adapter.buildPool(
                static,
                poolAccount,
                mapOf(static.vaultA to vault0, static.vaultB to vault1, static.ammConfig to config),
                context,
            ),
        )

        val amount0 = CpmmLayout.u64(vault0.data, CpmmLayout.TOKEN_AMOUNT)
        val amount1 = CpmmLayout.u64(vault1.data, CpmmLayout.TOKEN_AMOUNT)
        val expected = PriceFraction(amount1 - owed(poolAccount.data, 1), amount0 - owed(poolAccount.data, 0))
        assertEquals(expected, adapter.spotPrice(static, poolAccount, amount0 to amount1))
    }

    private fun owed(
        data: ByteArray,
        token: Int,
    ): BigInteger =
        if (token == 0) {
            CpmmLayout.u64(data, CpmmLayout.PROTOCOL_FEES_0) +
                CpmmLayout.u64(data, CpmmLayout.FUND_FEES_0) +
                CpmmLayout.u64(data, CpmmLayout.CREATOR_FEES_0)
        } else {
            CpmmLayout.u64(data, CpmmLayout.PROTOCOL_FEES_1) +
                CpmmLayout.u64(data, CpmmLayout.FUND_FEES_1) +
                CpmmLayout.u64(data, CpmmLayout.CREATOR_FEES_1)
        }
}
