package dexagg.solana.dex.raydium.amm

import dexagg.core.market.QuoteResult
import dexagg.core.market.TokenId
import dexagg.solana.dex.keys.Network
import dexagg.solana.dex.keys.ProgramIds
import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.pool.BuildContext
import dexagg.solana.dex.pool.BuildResult
import dexagg.solana.dex.pool.DexMathResult
import dexagg.solana.dex.pool.PoolStatic
import dexagg.solana.dex.pool.SolanaAccount
import dexagg.solana.dex.token.MintData
import dexagg.solana.dex.token.TransferFee
import dexagg.solana.dex.token.TransferFeeConfig
import org.junit.jupiter.api.Test
import java.math.BigInteger
import java.time.Instant
import java.util.Base64
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RaydiumAmmAdapterTest {
    private val adapter = RaydiumAmmAdapter(Network.MAINNET)
    private val owner = adapter.programId

    /** The fixture files name their source and slot in a first comment line. */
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

    private fun pool(name: String) = SolanaAccount(owner, fixture("raydium-amm-$name-pool"))

    private fun vault(
        name: String,
        which: String,
        program: Pubkey = ProgramIds.SPL_TOKEN,
    ) = SolanaAccount(program, fixture("raydium-amm-$name-$which-vault"))

    private val noFee = MintData(6, null, null)

    private fun context(
        mintDataB: MintData = noFee,
        chainTime: Instant = Instant.parse("2026-01-01T00:00:00Z"),
    ) = BuildContext(5, chainTime, chainTime, noFee, mintDataB)

    private fun build(
        name: String,
        address: String,
        context: BuildContext = context(),
        pool: SolanaAccount = pool(name),
    ): BuildResult {
        val static = assertNotNull(adapter.decodePool(key(address), pool))
        val accounts =
            mapOf(
                static.vaultA to vault(name, "coin"),
                static.vaultB to vault(name, "pc"),
            )
        return adapter.buildPool(static, pool, accounts, context)
    }

    @Test
    fun `F-11 AC 1 decodes real SOL-USDC pool of slot 464570186`() {
        val static = assertNotNull(adapter.decodePool(key("58oQChx4yWmvKdwLLZzBi4ChoCc2fqCUWBkwMihLYQo2"), pool("sol-usdc")))
        assertEquals(key("So11111111111111111111111111111111111111112"), static.mintA)
        assertEquals(key("EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v"), static.mintB)
        assertEquals(key("DQyrAcCrDXQ7NeoqGgDCZwBvWDcYmFCjSb9JtteuvPpz"), static.vaultA)
        assertEquals(key("HLmqeL62xR1QoZ1HKKbXRrdN1p3phKpxRMb2VVopvBBz"), static.vaultB)
    }

    @Test
    fun `F-11 AC 1 decodes real SOL-USDT and RAY-USDC pools`() {
        val usdt = assertNotNull(adapter.decodePool(key("7XawhbbxtsRcQA8KTkHT9f9nc6d69UwqCDh6U5EEbEmX"), pool("sol-usdt")))
        assertEquals(key("Es9vMFrzaCERmJfrF4H2FYD4KCoNkY11McCe8BenwNYB"), usdt.mintB)
        assertEquals(key("876Z9waBygfzUrwwKFfnRcc7cfY4EQf6Kz1w7GRgbVYW"), usdt.vaultA)
        val ray = assertNotNull(adapter.decodePool(key("6UmmUiYoBjSrhakAobJw8BvkmJtDVxaeBtbt7rxWo1mg"), pool("ray-usdc")))
        assertEquals(key("4k3Dyjzvzp8eMZWUXbBCjEvwSkkk59S5iCNLY3QrkX6R"), ray.mintA)
        assertEquals(key("FdmKUE4UMiJYFK5ogCngHzShuVKrFXBamPWcewDr31th"), ray.vaultA)
    }

    @Test
    fun `decodePool gives the same keys as decodeKeys`() {
        val account = pool("sol-usdc")
        val address = key("58oQChx4yWmvKdwLLZzBi4ChoCc2fqCUWBkwMihLYQo2")
        val static = assertNotNull(adapter.decodePool(address, account))
        val d = adapter.discovery
        val keys = assertNotNull(adapter.decodeKeys(address, account.data.copyOfRange(d.sliceOffset, d.sliceOffset + d.sliceLength)))
        assertEquals(
            listOf(static.mintA, static.mintB, static.vaultA, static.vaultB),
            listOf(keys.mintA, keys.mintB, keys.vaultA, keys.vaultB),
        )
        assertEquals("Raydium AMM v4", keys.dex)
        assertNull(adapter.decodeKeys(address, ByteArray(127)))
    }

    @Test
    fun `non-pool account of the same program gives null`() {
        val config = SolanaAccount(owner, fixture("raydium-amm-non-pool-account"))
        assertNull(adapter.decodePool(key("9DCxsMizn3H1hprZ7xWe6LDzeUeZBksYFpBWBtSf1PQX"), config))
    }

    @Test
    fun `wrong owner, cut data, and empty data give null or a failure and never throw`() {
        val address = key("58oQChx4yWmvKdwLLZzBi4ChoCc2fqCUWBkwMihLYQo2")
        val good = pool("sol-usdc")
        assertNull(adapter.decodePool(address, SolanaAccount(ProgramIds.SPL_TOKEN, good.data)))
        for (size in listOf(0, 1, 100, 335, 751)) {
            assertNull(adapter.decodePool(address, SolanaAccount(owner, good.data.copyOf(size))))
        }
        assertNull(adapter.decodePool(address, SolanaAccount(owner, good.data + 0)))
        val static = assertNotNull(adapter.decodePool(address, good))
        val cut = SolanaAccount(owner, good.data.copyOf(500))
        assertIs<BuildResult.Failed>(adapter.buildPool(static, cut, emptyMap(), context()))
        assertIs<BuildResult.Failed>(adapter.buildPool(static, SolanaAccount(ProgramIds.SPL_TOKEN, good.data), emptyMap(), context()))
        assertNull(adapter.spotPrice(static, cut, BigInteger.ONE to BigInteger.ONE))
    }

    @Test
    fun `status that does not allow swaps gives null and a build failure`() {
        val address = key("58oQChx4yWmvKdwLLZzBi4ChoCc2fqCUWBkwMihLYQo2")
        val static = assertNotNull(adapter.decodePool(address, pool("sol-usdc")))
        for (status in listOf(0, 2, 3, 4, 5, 8, 255)) {
            val data = pool("sol-usdc").data.copyOf()
            data[0] = status.toByte()
            assertNull(adapter.decodePool(address, SolanaAccount(owner, data)), "status $status")
            assertIs<BuildResult.Failed>(adapter.buildPool(static, SolanaAccount(owner, data), emptyMap(), context()))
        }
        val huge = pool("sol-usdc").data.copyOf()
        huge[8 - 1] = 1 // status above any known value
        assertNull(adapter.decodePool(address, SolanaAccount(owner, huge)))
    }

    @Test
    fun `waiting trade pool is built only when its open time has come`() {
        val address = key("58oQChx4yWmvKdwLLZzBi4ChoCc2fqCUWBkwMihLYQo2")
        val data = pool("sol-usdc").data.copyOf()
        data[0] = 7
        val openTime = 2_000_000_000L
        for (i in 0 until 8) data[AmmInfoLayout.POOL_OPEN_TIME + i] = (openTime shr (8 * i)).toByte()
        val account = SolanaAccount(owner, data)
        assertNotNull(adapter.decodePool(address, account))
        assertIs<BuildResult.Failed>(
            build("sol-usdc", address.toBase58(), context(chainTime = Instant.ofEpochSecond(openTime - 1)), account),
        )
        assertIs<BuildResult.Built>(build("sol-usdc", address.toBase58(), context(chainTime = Instant.ofEpochSecond(openTime)), account))
    }

    @Test
    fun `liveAccounts are both vaults`() {
        val static = assertNotNull(adapter.decodePool(key("58oQChx4yWmvKdwLLZzBi4ChoCc2fqCUWBkwMihLYQo2"), pool("sol-usdc")))
        assertEquals(listOf(static.vaultA, static.vaultB), adapter.liveAccounts(static, pool("sol-usdc"), emptyMap()))
    }

    @Test
    fun `F-11 AC 1 builds a pool from a real account and a vault in either token program`() {
        val address = "58oQChx4yWmvKdwLLZzBi4ChoCc2fqCUWBkwMihLYQo2"
        val built = assertIs<BuildResult.Built>(build("sol-usdc", address))
        assertEquals("Raydium AMM v4", built.pool.dex)
        val static = assertNotNull(adapter.decodePool(key(address), pool("sol-usdc")))
        val t22 =
            mapOf(
                static.vaultA to vault("sol-usdc", "coin", ProgramIds.TOKEN_2022),
                static.vaultB to vault("sol-usdc", "pc", ProgramIds.TOKEN_2022),
            )
        assertIs<BuildResult.Built>(adapter.buildPool(static, pool("sol-usdc"), t22, context()))
    }

    @Test
    fun `build fails for a missing, wrong, or cut vault`() {
        val address = "58oQChx4yWmvKdwLLZzBi4ChoCc2fqCUWBkwMihLYQo2"
        val account = pool("sol-usdc")
        val static: PoolStatic = assertNotNull(adapter.decodePool(key(address), account))
        val coin = vault("sol-usdc", "coin")
        val pc = vault("sol-usdc", "pc")
        val cases =
            listOf(
                mapOf(static.vaultA to null, static.vaultB to pc),
                mapOf(static.vaultA to coin, static.vaultB to coin), // mint of vault B does not match
                mapOf(static.vaultA to SolanaAccount(owner, coin.data), static.vaultB to pc), // wrong owner
                mapOf(static.vaultA to SolanaAccount(coin.owner, coin.data.copyOf(70)), static.vaultB to pc),
                emptyMap(),
            )
        for (accounts in cases) assertIs<BuildResult.Failed>(adapter.buildPool(static, account, accounts, context()))
    }

    @Test
    fun `build fails when the waiting profit is as big as the vault`() {
        val address = "58oQChx4yWmvKdwLLZzBi4ChoCc2fqCUWBkwMihLYQo2"
        val data = pool("sol-usdc").data.copyOf()
        // need_take_pnl_coin = max u64, so reserve is below 0
        for (i in 0 until 8) data[AmmInfoLayout.NEED_TAKE_PNL_COIN + i] = 0xFF.toByte()
        assertIs<BuildResult.Failed>(build("sol-usdc", address, pool = SolanaAccount(owner, data)))
    }

    private fun putU64(
        data: ByteArray,
        offset: Int,
        value: Long,
    ) {
        for (i in 0 until 8) data[offset + i] = (value shr (8 * i)).toByte()
    }

    @Test
    fun `reserves are vault amounts minus need_take_pnl`() {
        // The real fixtures have need_take_pnl 0 (swap-only pools), so the waiting amounts are set in a copy.
        val address = "58oQChx4yWmvKdwLLZzBi4ChoCc2fqCUWBkwMihLYQo2"
        val data = pool("sol-usdc").data.copyOf()
        val pnlCoin = 1_000_000_000L
        val pnlPc = 5_000_000L
        putU64(data, AmmInfoLayout.NEED_TAKE_PNL_COIN, pnlCoin)
        putU64(data, AmmInfoLayout.NEED_TAKE_PNL_PC, pnlPc)
        val account = SolanaAccount(owner, data)
        val coinVault = AmmInfoLayout.u64(vault("sol-usdc", "coin").data, 64)
        val pcVault = AmmInfoLayout.u64(vault("sol-usdc", "pc").data, 64)
        val coin = coinVault - BigInteger.valueOf(pnlCoin)
        val pc = pcVault - BigInteger.valueOf(pnlPc)
        val static = assertNotNull(adapter.decodePool(key(address), account))
        val price = assertNotNull(adapter.spotPrice(static, account, coinVault to pcVault))
        assertEquals(pc, price.numerator)
        assertEquals(coin, price.denominator)
        assertNull(adapter.spotPrice(static, account, BigInteger.ZERO to pcVault))
        val built = assertIs<BuildResult.Built>(build("sol-usdc", address, pool = account))
        for ((amount, aToB) in listOf(1_000_000_000L to true, 50_000_000L to false)) {
            val expected =
                RaydiumAmmMath(
                    coin,
                    pc,
                    BigInteger.valueOf(25),
                    BigInteger.valueOf(10_000),
                ).swap(BigInteger.valueOf(amount), aToB)
            val input = if (aToB) built.pool.tokenA else built.pool.tokenB
            assertEquals(
                QuoteResult.Filled((expected as DexMathResult.Gross).grossOut),
                built.pool.quote(input, BigInteger.valueOf(amount)),
            )
        }
    }

    @Test
    fun `F-13 AC 1 every math vector gives exactly the expected output`() {
        val lines =
            checkNotNull(
                javaClass.getResourceAsStream("/vectors/raydium-amm-v4.csv"),
            ).bufferedReader().readLines().drop(1).filter { it.isNotBlank() }
        assertTrue(lines.size >= 10)
        for (line in lines) {
            val f = line.split(",")
            val math = RaydiumAmmMath(BigInteger(f[1]), BigInteger(f[2]), BigInteger(f[3]), BigInteger(f[4]))
            val result = math.swap(BigInteger(f[6]), f[5] == "coin_to_pc")
            assertEquals(DexMathResult.Gross(BigInteger(f[7])), result, line)
        }
    }

    @Test
    fun `math takes any amount, with fee rounded up and output rounded down`() {
        val math =
            RaydiumAmmMath(BigInteger.valueOf(1_000_000), BigInteger.valueOf(1_000_000), BigInteger.valueOf(25), BigInteger.valueOf(10_000))
        // 100 in: fee ceil(0.25) = 1, 99 left, out floor(1,000,000 * 99 / 1,000,099) = 98
        assertEquals(DexMathResult.Gross(BigInteger.valueOf(98)), math.swap(BigInteger.valueOf(100), true))
        assertIs<DexMathResult.Gross>(math.swap(BigInteger.TEN.pow(40), false))
    }

    @Test
    fun `F-13 AC 8 a transfer fee mint changes the quote through SolanaPool`() {
        val address = "58oQChx4yWmvKdwLLZzBi4ChoCc2fqCUWBkwMihLYQo2"
        val fee = TransferFee(BigInteger.ZERO, BigInteger.valueOf(1_000_000_000_000L), 100) // 1 %
        val mintB = MintData(6, TransferFeeConfig(fee, fee), null)
        val built = assertIs<BuildResult.Built>(build("sol-usdc", address, context(mintB)))
        val plain = assertIs<BuildResult.Built>(build("sol-usdc", address))
        // 10,000 lamports in, no input fee on SOL: gross 932 USDC units (vector), output fee ceil(9.32) = 10
        assertEquals(QuoteResult.Filled(BigInteger.valueOf(932)), plain.pool.quote(plain.pool.tokenA, BigInteger.valueOf(10_000)))
        assertEquals(QuoteResult.Filled(BigInteger.valueOf(922)), built.pool.quote(built.pool.tokenA, BigInteger.valueOf(10_000)))
        // the other way: the input fee is taken first
        val inB = built.pool.quote(TokenId(built.pool.tokenB.chain, built.pool.tokenB.address), BigInteger.valueOf(10_000))
        assertIs<QuoteResult.Filled>(inB)
    }
}
