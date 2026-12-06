package dexagg.solana.dex.raydium.cpmm

import dexagg.core.market.QuoteResult
import dexagg.solana.dex.keys.Network
import dexagg.solana.dex.keys.ProgramIds
import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.pool.BuildContext
import dexagg.solana.dex.pool.BuildResult
import dexagg.solana.dex.pool.DexMathResult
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

class RaydiumCpmmAdapterTest {
    private val adapter = RaydiumCpmmAdapter(Network.MAINNET)
    private val owner = adapter.programId
    private val uselessAddress = "Q2sPHPdUWFMg7M7wwrQKLrn619cAucfRsmhVJffodSp"
    private val egoAddress = "HKRn6cDo5ACgWYY4N52ScCNzziAMSgS5YaEfwsBu4nu3"

    /** The fixture files name their source and slot in a first comment line. */
    private fun fixture(name: String): ByteArray {
        val text =
            checkNotNull(javaClass.getResourceAsStream("/fixtures/raydium-cpmm-$name.b64")) { "Missing fixture $name" }
                .bufferedReader()
                .readLines()
                .filterNot { it.startsWith("#") || it.isBlank() }
                .joinToString("")
        return Base64.getDecoder().decode(text)
    }

    private fun key(text: String) = Pubkey.fromBase58(text)

    private fun pool(name: String) = SolanaAccount(owner, fixture("$name-pool"))

    private fun config(name: String) = SolanaAccount(owner, fixture("$name-config"))

    private fun vault(
        name: String,
        which: Int,
        program: Pubkey = ProgramIds.SPL_TOKEN,
    ) = SolanaAccount(program, fixture("$name-vault$which"))

    private val noFee = MintData(6, null, null)
    private val openContextTime = Instant.parse("2026-01-01T00:00:00Z")

    private fun context(
        mintDataB: MintData = noFee,
        chainTime: Instant = openContextTime,
    ) = BuildContext(5, chainTime, chainTime, noFee, mintDataB)

    private fun build(
        name: String,
        address: String,
        context: BuildContext = context(),
        pool: SolanaAccount = pool(name),
        config: SolanaAccount? = config(name),
    ): BuildResult {
        val static = assertNotNull(adapter.decodePool(key(address), pool))
        val configKey = adapter.liveAccounts(static, pool, emptyMap())[2]
        val accounts = mapOf(static.vaultA to vault(name, 0), static.vaultB to vault(name, 1), configKey to config)
        return adapter.buildPool(static, pool, accounts, context)
    }

    private fun putU64(
        data: ByteArray,
        offset: Int,
        value: Long,
    ) {
        for (i in 0 until 8) data[offset + i] = (value shr (8 * i)).toByte()
    }

    @Test
    fun `F-11 AC 1 decodes the real SOL-USELESS pool of slot 464572373`() {
        val static = assertNotNull(adapter.decodePool(key(uselessAddress), pool("sol-useless")))
        assertEquals(key("So11111111111111111111111111111111111111112"), static.mintA)
        assertEquals(key("Dz9mQ9NzkBcCsuGPFJ3r1bS4wgqKMHBPiVuniW8Mbonk"), static.mintB)
        assertEquals(key("HgNPDD8bpbSrGyHegiCT5xrYxHTfwLfZydwGkjNCJRKA"), static.vaultA)
        assertEquals(key("9xsCiNwYQXM3ZeHFSVj9JQdP1vREJREpN23f6wvxA1ty"), static.vaultB)
        assertEquals(key("D4FPEruKEHrG5TenZ2mpDGEfu1iUvTiqBxvpU8HLBvC2"), (static as RaydiumCpmmStatic).ammConfig)
    }

    @Test
    fun `F-11 AC 1 decodes the real SOL-EGO pool of slot 464572380`() {
        val static = assertNotNull(adapter.decodePool(key(egoAddress), pool("sol-ego")))
        assertEquals(key("egoS1kE1g4JuExTcvG6bB6cg5LWpACQ469uk6DTMuJq"), static.mintB)
        assertEquals(key("2P5Q8Fvrij3wjMSH1ZpUVi4Hd49H38iAo9xW2cyRJite"), static.vaultA)
        assertEquals(key("2wtTFFE5c8Qu1qzqDmMUetVXpXvMqLsnvNTURpfpzf2V"), static.vaultB)
        assertEquals(key("G95xxie3XbkCqtE39GgQ9Ggc7xBC8Uceve7HFDEFApkc"), (static as RaydiumCpmmStatic).ammConfig)
    }

    @Test
    fun `decodePool gives the same keys as decodeKeys on the scan slice`() {
        for ((name, address) in listOf("sol-useless" to uselessAddress, "sol-ego" to egoAddress)) {
            val account = pool(name)
            val static = assertNotNull(adapter.decodePool(key(address), account))
            val d = adapter.discovery
            val slice = account.data.copyOfRange(d.sliceOffset, d.sliceOffset + d.sliceLength)
            val keys = assertNotNull(adapter.decodeKeys(key(address), slice))
            assertEquals(
                listOf(static.mintA, static.mintB, static.vaultA, static.vaultB),
                listOf(keys.mintA, keys.mintB, keys.vaultA, keys.vaultB),
            )
            assertEquals("Raydium CPMM", keys.dex)
            assertEquals(637, d.dataSize)
            assertTrue(assertNotNull(d.typeTag).contentEquals(account.data.copyOf(8)))
        }
        assertNull(adapter.decodeKeys(key(uselessAddress), ByteArray(159)))
    }

    @Test
    fun `wrong owner, wrong tag, cut data, and empty data give null or a failure and never throw`() {
        val address = key(uselessAddress)
        val good = pool("sol-useless")
        assertNull(adapter.decodePool(address, SolanaAccount(ProgramIds.SPL_TOKEN, good.data)))
        for (size in listOf(0, 1, 8, 100, 328, 636)) {
            assertNull(adapter.decodePool(address, SolanaAccount(owner, good.data.copyOf(size))))
        }
        assertNull(adapter.decodePool(address, SolanaAccount(owner, good.data + 0)))
        // the AmmConfig account of the same program is not a pool
        assertNull(adapter.decodePool(address, config("sol-useless")))
        val wrongTag = good.data.copyOf()
        wrongTag[0] = 0
        assertNull(adapter.decodePool(address, SolanaAccount(owner, wrongTag)))
        val static = assertNotNull(adapter.decodePool(address, good))
        val cut = SolanaAccount(owner, good.data.copyOf(500))
        assertIs<BuildResult.Failed>(adapter.buildPool(static, cut, emptyMap(), context()))
        assertIs<BuildResult.Failed>(adapter.buildPool(static, SolanaAccount(ProgramIds.SPL_TOKEN, good.data), emptyMap(), context()))
        assertIs<BuildResult.Failed>(adapter.buildPool(static, SolanaAccount(owner, wrongTag), emptyMap(), context()))
        assertNull(adapter.spotPrice(static, cut, BigInteger.ONE to BigInteger.ONE))
        assertEquals(2, adapter.liveAccounts(static, cut, emptyMap()).size - 1)
    }

    @Test
    fun `liveAccounts are both vaults and the AmmConfig`() {
        val static = assertNotNull(adapter.decodePool(key(uselessAddress), pool("sol-useless")))
        assertEquals(
            listOf(static.vaultA, static.vaultB, key("D4FPEruKEHrG5TenZ2mpDGEfu1iUvTiqBxvpU8HLBvC2")),
            adapter.liveAccounts(static, pool("sol-useless"), emptyMap()),
        )
    }

    @Test
    fun `F-11 AC 1 builds a pool from real accounts, with a vault in either token program`() {
        val built = assertIs<BuildResult.Built>(build("sol-useless", uselessAddress))
        assertEquals("Raydium CPMM", built.pool.dex)
        assertEquals(openContextTime, built.pool.dataTime)
        assertIs<QuoteResult.Filled>(built.pool.quote(built.pool.tokenA, BigInteger.valueOf(1_000_000_000)))
        assertIs<BuildResult.Built>(build("sol-ego", egoAddress))
        val static = assertNotNull(adapter.decodePool(key(uselessAddress), pool("sol-useless")))
        val configKey = adapter.liveAccounts(static, pool("sol-useless"), emptyMap())[2]
        val accounts =
            mapOf(
                static.vaultA to vault("sol-useless", 0, ProgramIds.TOKEN_2022),
                static.vaultB to vault("sol-useless", 1, ProgramIds.TOKEN_2022),
                configKey to config("sol-useless"),
            )
        assertIs<BuildResult.Built>(adapter.buildPool(static, pool("sol-useless"), accounts, context()))
    }

    @Test
    fun `build fails for a missing, wrong, or cut vault or AmmConfig`() {
        val static = assertNotNull(adapter.decodePool(key(uselessAddress), pool("sol-useless")))
        val configKey = adapter.liveAccounts(static, pool("sol-useless"), emptyMap())[2]
        val p = pool("sol-useless")
        val v0 = vault("sol-useless", 0)
        val v1 = vault("sol-useless", 1)
        val c = config("sol-useless")

        fun result(accounts: Map<Pubkey, SolanaAccount?>) = adapter.buildPool(static, p, accounts, context())
        assertIs<BuildResult.Failed>(result(emptyMap()))
        assertIs<BuildResult.Failed>(result(mapOf(static.vaultA to null, static.vaultB to v1, configKey to c)))
        assertIs<BuildResult.Failed>(result(mapOf(static.vaultA to v1, static.vaultB to v0, configKey to c))) // swapped
        assertIs<BuildResult.Failed>(
            result(mapOf(static.vaultA to SolanaAccount(owner, v0.data), static.vaultB to v1, configKey to c)),
        )
        assertIs<BuildResult.Failed>(
            result(mapOf(static.vaultA to SolanaAccount(v0.owner, v0.data.copyOf(60)), static.vaultB to v1, configKey to c)),
        )
        assertIs<BuildResult.Failed>(result(mapOf(static.vaultA to v0, static.vaultB to v1, configKey to null)))
        assertIs<BuildResult.Failed>(
            result(
                mapOf(
                    static.vaultA to v0,
                    static.vaultB to v1,
                    configKey to SolanaAccount(owner, c.data.copyOf(100)),
                ),
            ),
        )
        assertIs<BuildResult.Failed>(
            result(
                mapOf(
                    static.vaultA to v0,
                    static.vaultB to v1,
                    configKey to SolanaAccount(ProgramIds.SPL_TOKEN, c.data),
                ),
            ),
        )
        assertIs<BuildResult.Failed>(
            result(
                mapOf(
                    static.vaultA to v0,
                    static.vaultB to v1,
                    configKey to SolanaAccount(owner, p.data.copyOf(236)),
                ),
            ),
        )
    }

    @Test
    fun `a pool whose swap status bit is on is a build failure, other bits are not`() {
        for (status in listOf(4, 5, 6, 7, 255)) {
            val data = pool("sol-useless").data.copyOf()
            data[CpmmLayout.STATUS] = status.toByte()
            assertIs<BuildResult.Failed>(build("sol-useless", uselessAddress, pool = SolanaAccount(owner, data)), "status $status")
        }
        for (status in listOf(0, 1, 2, 3)) {
            val data = pool("sol-useless").data.copyOf()
            data[CpmmLayout.STATUS] = status.toByte()
            assertIs<BuildResult.Built>(build("sol-useless", uselessAddress, pool = SolanaAccount(owner, data)), "status $status")
        }
    }

    @Test
    fun `a pool not open yet by chain time is a build failure`() {
        val data = pool("sol-useless").data.copyOf()
        val openTime = 2_000_000_000L
        putU64(data, CpmmLayout.OPEN_TIME, openTime)
        val account = SolanaAccount(owner, data)
        assertNotNull(adapter.decodePool(key(uselessAddress), account))
        assertIs<BuildResult.Failed>(
            build("sol-useless", uselessAddress, context(chainTime = Instant.ofEpochSecond(openTime - 1)), account),
        )
        assertIs<BuildResult.Built>(
            build("sol-useless", uselessAddress, context(chainTime = Instant.ofEpochSecond(openTime)), account),
        )
    }

    @Test
    fun `build fails for a bad creator fee mode, flag, or fee rate`() {
        val badMode = pool("sol-useless").data.copyOf().also { it[CpmmLayout.CREATOR_FEE_ON] = 3 }
        assertIs<BuildResult.Failed>(build("sol-useless", uselessAddress, pool = SolanaAccount(owner, badMode)))
        val badFlag = pool("sol-useless").data.copyOf().also { it[CpmmLayout.ENABLE_CREATOR_FEE] = 2 }
        assertIs<BuildResult.Failed>(build("sol-useless", uselessAddress, pool = SolanaAccount(owner, badFlag)))
        val badConfig = config("sol-useless").data.copyOf()
        putU64(badConfig, CpmmLayout.CONFIG_TRADE_FEE_RATE, 1_000_001)
        assertIs<BuildResult.Failed>(build("sol-useless", uselessAddress, config = SolanaAccount(owner, badConfig)))
    }

    @Test
    fun `build fails when the fees owed are as big as the vault`() {
        val data = pool("sol-useless").data.copyOf()
        putU64(data, CpmmLayout.CREATOR_FEES_0, Long.MAX_VALUE)
        assertIs<BuildResult.Failed>(build("sol-useless", uselessAddress, pool = SolanaAccount(owner, data)))
    }

    @Test
    fun `reserves are vault amounts minus protocol, fund, and creator fees owed`() {
        val account = pool("sol-useless")
        val v0 = CpmmLayout.u64(vault("sol-useless", 0).data, CpmmLayout.TOKEN_AMOUNT)
        val v1 = CpmmLayout.u64(vault("sol-useless", 1).data, CpmmLayout.TOKEN_AMOUNT)
        val d = account.data
        val owed0 = CpmmLayout.u64(d, 341) + CpmmLayout.u64(d, 357) + CpmmLayout.u64(d, 397)
        val owed1 = CpmmLayout.u64(d, 349) + CpmmLayout.u64(d, 365) + CpmmLayout.u64(d, 405)
        val static = assertNotNull(adapter.decodePool(key(uselessAddress), account))
        val price = assertNotNull(adapter.spotPrice(static, account, v0 to v1))
        assertEquals(v1 - owed1, price.numerator)
        assertEquals(v0 - owed0, price.denominator)
        assertNull(adapter.spotPrice(static, account, owed0 to v1))

        // Creator fees owed count too: put them into the account and the build gives the matching output.
        val withCreator = d.copyOf()
        putU64(withCreator, CpmmLayout.CREATOR_FEES_0, 1_000_000_000_000L)
        val before = assertIs<BuildResult.Built>(build("sol-useless", uselessAddress))
        val after = assertIs<BuildResult.Built>(build("sol-useless", uselessAddress, pool = SolanaAccount(owner, withCreator)))
        val amount = BigInteger.valueOf(10).pow(12)
        val outBefore = assertIs<QuoteResult.Filled>(before.pool.quote(before.pool.tokenB, amount)).amountOut
        val outAfter = assertIs<QuoteResult.Filled>(after.pool.quote(after.pool.tokenB, amount)).amountOut
        assertTrue(outAfter < outBefore)
    }

    private fun vectorLines(): List<List<String>> =
        checkNotNull(javaClass.getResourceAsStream("/vectors/raydium-cpmm.csv"))
            .bufferedReader()
            .readLines()
            .drop(1)
            .filter { it.isNotBlank() }
            .map { it.split(",") }

    private fun mathOf(f: List<String>) =
        RaydiumCpmmMath(
            BigInteger(f[1]),
            BigInteger(f[2]),
            BigInteger(f[3]),
            BigInteger(f[4]),
            CreatorFeeOn.entries[f[5].toInt()],
            f[6] == "1",
        )

    @Test
    fun `F-13 AC 1 every math vector gives exactly the expected output`() {
        val lines = vectorLines()
        assertTrue(lines.size >= 10)
        for (f in lines) {
            val result = mathOf(f).swap(BigInteger(f[8]), f[7] == "zero_to_one")
            assertEquals(DexMathResult.Gross(BigInteger(f[9])), result, f.joinToString(","))
        }
    }

    @Test
    fun `math takes any amount, with fee rounded up and output rounded down`() {
        val math =
            RaydiumCpmmMath(
                BigInteger.valueOf(1_000_000),
                BigInteger.valueOf(1_000_000),
                BigInteger.valueOf(2500),
                BigInteger.ZERO,
                CreatorFeeOn.BOTH_TOKEN,
                false,
            )
        // 100 in: fee ceil(0.25) = 1, 99 left, out floor(1,000,000 * 99 / 1,000,099) = 98
        assertEquals(DexMathResult.Gross(BigInteger.valueOf(98)), math.swap(BigInteger.valueOf(100), true))
        assertIs<DexMathResult.Gross>(math.swap(BigInteger.TEN.pow(40), false))
    }

    @Test
    fun `F-13 AC 8 a transfer fee mint changes the quote through SolanaPool`() {
        val fee = TransferFee(BigInteger.ZERO, BigInteger.valueOf(1_000_000_000_000_000L), 100) // 1 %
        val mintB = MintData(6, TransferFeeConfig(fee, fee), null)
        val built = assertIs<BuildResult.Built>(build("sol-useless", uselessAddress, context(mintB)))
        val plain = assertIs<BuildResult.Built>(build("sol-useless", uselessAddress))
        val row = vectorLines().first { it[0] == "sol-useless" && it[7] == "zero_to_one" && it[8] == "10000" }
        val gross = BigInteger(row[9])
        val expectedFee = (gross + BigInteger.valueOf(99)) / BigInteger.valueOf(100)
        val input = BigInteger.valueOf(10_000)
        assertEquals(QuoteResult.Filled(gross), plain.pool.quote(plain.pool.tokenA, input))
        assertEquals(QuoteResult.Filled(gross - expectedFee), built.pool.quote(built.pool.tokenA, input))
        // the other way round: the input fee is taken first
        assertIs<QuoteResult.Filled>(built.pool.quote(built.pool.tokenB, input))
    }
}
