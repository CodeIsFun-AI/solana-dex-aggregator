package dexagg.solana.dex.raydium.amm.qa047

// QA acceptance tests for SOLANADEXA-47: Raydium AMM v4 adapter (architecture.md 6.4, 6.5, 6.6; SOLANADEXA-11 AC 1,
// SOLANADEXA-13 AC 1 and AC 8). Written by QA from the criteria. They use only the public API of `solana-dex`
// (RaydiumAmmAdapter as a DexAdapter, SolanaPool, BuildContext). The expected numbers come from QA's own BigInteger
// formula ("swap base in": fee rounded up, output rounded down), not from the product code. Real mainnet accounts
// come from the committed fixtures. The spec `solanadexa-47-raydium-amm-v4.spec.ts` copies this file into a clean
// clone of the commit under test and runs it there. Every test name starts with its scenario ID.

import dexagg.core.market.QuoteResult
import dexagg.solana.dex.keys.ProgramIds
import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.pool.BuildContext
import dexagg.solana.dex.pool.BuildResult
import dexagg.solana.dex.pool.DexAdapter
import dexagg.solana.dex.pool.SolanaAccount
import dexagg.solana.dex.raydium.amm.RaydiumAmmAdapter
import dexagg.solana.dex.token.MintData
import dexagg.solana.dex.token.TransferFee
import dexagg.solana.dex.token.TransferFeeConfig
import java.math.BigInteger
import java.time.Instant
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail
import dexagg.solana.dex.keys.Network

private val ADAPTER: DexAdapter = RaydiumAmmAdapter(Network.MAINNET)
private val PROGRAM = Pubkey.fromBase58("675kPX9MHTjS2zt1qfr1NYHuzeLXfQM9H24wFSUt1Mp8")
private val OTHER_OWNER = Pubkey.fromBase58("11111111111111111111111111111111")
private val WSOL = "So11111111111111111111111111111111111111112"
private val USDC = "EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v"
private val USDT = "Es9vMFrzaCERmJfrF4H2FYD4KCoNkY11McCe8BenwNYB"
private val RAY = "4k3Dyjzvzp8eMZWUXbBCjEvwSkkk59S5iCNLY3QrkX6R"
private val NOW = Instant.parse("2026-11-02T10:00:00Z")
private val U64_MAX = BigInteger("18446744073709551615")

private class Fx(
    val name: String,
    val address: String,
    val coinVault: String,
    val pcVault: String,
    val mintA: String,
    val mintB: String,
)

private val SOL_USDC = Fx("sol-usdc", "58oQChx4yWmvKdwLLZzBi4ChoCc2fqCUWBkwMihLYQo2", "DQyrAcCrDXQ7NeoqGgDCZwBvWDcYmFCjSb9JtteuvPpz", "HLmqeL62xR1QoZ1HKKbXRrdN1p3phKpxRMb2VVopvBBz", WSOL, USDC)
private val SOL_USDT = Fx("sol-usdt", "", "876Z9waBygfzUrwwKFfnRcc7cfY4EQf6Kz1w7GRgbVYW", "CB86HtaqpXbNWbq67L18y5x2RhqoJ6smb7xHUcyWdQAQ", WSOL, USDT)
private val RAY_USDC = Fx("ray-usdc", "", "FdmKUE4UMiJYFK5ogCngHzShuVKrFXBamPWcewDr31th", "Eqrhxd7bDUCH3MepKmdVkgwazXRzY6iHhEoBpY7yAohk", RAY, USDC)

private fun fixture(name: String): ByteArray {
    val text =
        object {}.javaClass.getResourceAsStream("/fixtures/$name.b64")?.bufferedReader()?.readText()
            ?: fail("fixture $name is missing")
    return Base64.getDecoder().decode(text.lines().filter { !it.startsWith("#") }.joinToString("").trim())
}

private fun poolData(fx: Fx) = fixture("raydium-amm-${fx.name}-pool")

private fun poolAddress(fx: Fx): Pubkey {
    // The address is named in the first comment line of the fixture file.
    val header = object {}.javaClass.getResourceAsStream("/fixtures/raydium-amm-${fx.name}-pool.b64")!!.bufferedReader().readLine()
    return Pubkey.fromBase58(Regex("address (\\w+)").find(header)!!.groupValues[1])
}

private fun vaultAccount(
    fx: Fx,
    coin: Boolean,
    owner: Pubkey = ProgramIds.SPL_TOKEN,
) = SolanaAccount(owner, fixture("raydium-amm-${fx.name}-${if (coin) "coin" else "pc"}-vault"))

private fun u64At(
    data: ByteArray,
    offset: Int,
): BigInteger {
    val be = ByteArray(8) { data[offset + 7 - it] }
    return BigInteger(1, be)
}

private fun putU64(
    data: ByteArray,
    offset: Int,
    value: Long,
) {
    for (i in 0 until 8) data[offset + i] = ((value ushr (8 * i)) and 0xff).toByte()
}

private fun noFee() = MintData(6, null, null)

private fun context(
    a: MintData = noFee(),
    b: MintData = noFee(),
    chainTime: Instant = NOW,
) = BuildContext(epoch = 700, chainTime = chainTime, dataTime = NOW, mintDataA = a, mintDataB = b)

private fun accountOf(
    data: ByteArray,
    owner: Pubkey = PROGRAM,
) = SolanaAccount(owner, data)

/** QA's own "swap base in": fee = ceil(in × n / d); out = floor(reserveOut × (in − fee) / (reserveIn + in − fee)). */
private fun oracle(
    reserveIn: BigInteger,
    reserveOut: BigInteger,
    amountIn: BigInteger,
    num: BigInteger,
    den: BigInteger,
): BigInteger {
    val fee = (amountIn * num + den - BigInteger.ONE) / den
    val net = amountIn - fee
    return reserveOut * net / (reserveIn + net)
}

private class Built(
    val pool: dexagg.solana.dex.pool.SolanaPool,
    val coinReserve: BigInteger,
    val pcReserve: BigInteger,
    val num: BigInteger,
    val den: BigInteger,
)

private fun build(
    fx: Fx,
    data: ByteArray = poolData(fx),
    ctx: BuildContext = context(),
    coinVaultOwner: Pubkey = ProgramIds.SPL_TOKEN,
): Built {
    val address = poolAddress(fx)
    val account = accountOf(data)
    val static = assertNotNull(ADAPTER.decodePool(address, account), "pool ${fx.name} must decode")
    val coin = vaultAccount(fx, true, coinVaultOwner)
    val pc = vaultAccount(fx, false)
    val result = ADAPTER.buildPool(static, account, mapOf(static.vaultA to coin, static.vaultB to pc), ctx)
    val built = result as? BuildResult.Built ?: fail("build failed: $result")
    return Built(
        built.pool,
        u64At(coin.data, 64) - u64At(data, 192),
        u64At(pc.data, 64) - u64At(data, 200),
        u64At(data, 176),
        u64At(data, 184),
    )
}

private fun Built.quoteOut(
    aToB: Boolean,
    amount: BigInteger,
): BigInteger {
    val input = if (aToB) pool.tokenA else pool.tokenB
    val result = pool.quote(input, amount)
    return (result as? QuoteResult.Filled ?: fail("expected Filled, got $result")).amountOut
}

private fun Built.expected(
    aToB: Boolean,
    amount: BigInteger,
) = if (aToB) oracle(coinReserve, pcReserve, amount, num, den) else oracle(pcReserve, coinReserve, amount, num, den)

private val AMOUNTS: List<BigInteger> =
    (listOf(1L, 2L, 3L, 7L, 10L, 99L, 100L, 399L, 400L, 401L, 1_000L, 12_345L, 1_000_000L, 999_999_999L, 1_000_000_000_000L)
        .map { BigInteger.valueOf(it) } + listOf(BigInteger.TEN.pow(15), BigInteger.TEN.pow(18), U64_MAX))

class Qa047RaydiumAmmTest {
    @Test
    fun `Q-047-1 F-11 AC 1 a real SOL-USDC pool decodes with its mints and vaults`() {
        val address = poolAddress(SOL_USDC)
        val static = assertNotNull(ADAPTER.decodePool(address, accountOf(poolData(SOL_USDC))))
        assertEquals(address, static.address)
        assertEquals(WSOL, static.mintA.toBase58())
        assertEquals(USDC, static.mintB.toBase58())
        assertEquals(SOL_USDC.coinVault, static.vaultA.toBase58())
        assertEquals(SOL_USDC.pcVault, static.vaultB.toBase58())
    }

    @Test
    fun `Q-047-2 F-11 AC 1 real SOL-USDT and RAY-USDC pools decode`() {
        for (fx in listOf(SOL_USDT, RAY_USDC)) {
            val static = assertNotNull(ADAPTER.decodePool(poolAddress(fx), accountOf(poolData(fx))), fx.name)
            assertEquals(fx.mintA, static.mintA.toBase58(), fx.name)
            assertEquals(fx.mintB, static.mintB.toBase58(), fx.name)
            assertEquals(fx.coinVault, static.vaultA.toBase58(), fx.name)
            assertEquals(fx.pcVault, static.vaultB.toBase58(), fx.name)
        }
    }

    @Test
    fun `Q-047-3 6-4 adapter facts and discovery filter`() {
        assertEquals("Raydium AMM v4", ADAPTER.dexName)
        assertEquals(PROGRAM, ADAPTER.programId)
        assertEquals(752, ADAPTER.discovery.dataSize)
        assertNull(ADAPTER.discovery.typeTag)
    }

    @Test
    fun `Q-047-4 6-4 decodeKeys on the discovery slice gives the same keys as decodePool`() {
        for (fx in listOf(SOL_USDC, SOL_USDT, RAY_USDC)) {
            val data = poolData(fx)
            val address = poolAddress(fx)
            val d = ADAPTER.discovery
            val slice = data.copyOfRange(d.sliceOffset, d.sliceOffset + d.sliceLength)
            val keys = assertNotNull(ADAPTER.decodeKeys(address, slice), fx.name)
            val static = assertNotNull(ADAPTER.decodePool(address, accountOf(data)), fx.name)
            assertEquals(static.mintA, keys.mintA)
            assertEquals(static.mintB, keys.mintB)
            assertEquals(static.vaultA, keys.vaultA)
            assertEquals(static.vaultB, keys.vaultB)
            assertEquals(address, keys.address)
            assertEquals("Raydium AMM v4", keys.dex)
            assertNull(ADAPTER.decodeKeys(address, slice.copyOf(slice.size - 1)))
            assertNull(ADAPTER.decodeKeys(address, ByteArray(0)))
        }
    }

    @Test
    fun `Q-047-5 6-4 liveAccounts are both vaults`() {
        val static = assertNotNull(ADAPTER.decodePool(poolAddress(SOL_USDC), accountOf(poolData(SOL_USDC))))
        val live = ADAPTER.liveAccounts(static, accountOf(poolData(SOL_USDC)), emptyMap())
        assertEquals(setOf(static.vaultA, static.vaultB), live.toSet())
        assertEquals(2, live.size)
    }

    @Test
    fun `Q-047-6 F-13 AC 1 quotes of real pools in both directions equal the QA formula`() {
        for (fx in listOf(SOL_USDC, SOL_USDT, RAY_USDC)) {
            val built = build(fx)
            for (amount in AMOUNTS) for (aToB in listOf(true, false)) {
                assertEquals(built.expected(aToB, amount), built.quoteOut(aToB, amount), "${fx.name} aToB=$aToB in=$amount")
            }
        }
    }

    @Test
    fun `Q-047-7 F-13 AC 1 the fee is rounded up and the output down with a changed fee`() {
        // 25/10000 is the real fee. Other fees show the rounding at the edge: 1/3 and 3/1000.
        for ((n, d) in listOf(25L to 10000L, 1L to 3L, 3L to 1000L, 0L to 10000L)) {
            val data = poolData(SOL_USDC)
            putU64(data, 176, n)
            putU64(data, 184, d)
            val built = build(SOL_USDC, data)
            for (amount in AMOUNTS) for (aToB in listOf(true, false)) {
                assertEquals(built.expected(aToB, amount), built.quoteOut(aToB, amount), "fee $n/$d aToB=$aToB in=$amount")
            }
        }
    }

    @Test
    fun `Q-047-8 6-5 reserves are the vault amounts minus need_take_pnl`() {
        val data = poolData(SOL_USDC)
        val coinVault = u64At(vaultAccount(SOL_USDC, true).data, 64)
        val pcVault = u64At(vaultAccount(SOL_USDC, false).data, 64)
        putU64(data, 192, coinVault.toLong() / 3)
        putU64(data, 200, pcVault.toLong() / 2)
        val built = build(SOL_USDC, data)
        assertEquals(coinVault - BigInteger.valueOf(coinVault.toLong() / 3), built.coinReserve)
        assertEquals(pcVault - BigInteger.valueOf(pcVault.toLong() / 2), built.pcReserve)
        for (amount in AMOUNTS) for (aToB in listOf(true, false)) {
            assertEquals(built.expected(aToB, amount), built.quoteOut(aToB, amount), "aToB=$aToB in=$amount")
        }
    }

    @Test
    fun `Q-047-9 6-5 any amount can be taken, no NotEnoughLiquidity from a constant product pool`() {
        val built = build(SOL_USDC)
        for (aToB in listOf(true, false)) {
            val out = built.pool.quote(if (aToB) built.pool.tokenA else built.pool.tokenB, U64_MAX)
            assertTrue(out is QuoteResult.Filled, "got $out")
        }
    }

    @Test
    fun `Q-047-10 F-13 AC 8 a transfer fee mint on the output is taken after the pool math`() {
        val fee =
            MintData(
                6,
                TransferFeeConfig(TransferFee(BigInteger.ZERO, BigInteger("1000000000000"), 100), TransferFee(BigInteger.ZERO, BigInteger("1000000000000"), 100)),
                null,
            )
        val plain = build(SOL_USDC)
        val withFee = build(SOL_USDC, ctx = context(b = fee))
        for (amount in listOf(1_000_000L, 5_000_000_000L, 1_000_000_000_000L).map { BigInteger.valueOf(it) }) {
            val gross = plain.expected(true, amount)
            val transferFee = ((gross * BigInteger.valueOf(100) + BigInteger.valueOf(9999)) / BigInteger.valueOf(10000)).min(BigInteger("1000000000000"))
            assertEquals(gross - transferFee, withFee.quoteOut(true, amount), "in=$amount")
        }
    }

    @Test
    fun `Q-047-11 F-13 AC 8 a transfer fee mint on the input is taken before the pool math`() {
        val fee =
            MintData(
                6,
                TransferFeeConfig(TransferFee(BigInteger.ZERO, BigInteger("1000000000000"), 100), TransferFee(BigInteger.ZERO, BigInteger("1000000000000"), 100)),
                null,
            )
        val plain = build(SOL_USDC)
        val withFee = build(SOL_USDC, ctx = context(a = fee))
        val amount = BigInteger.valueOf(2_000_000_000L)
        val transferFee = (amount * BigInteger.valueOf(100) + BigInteger.valueOf(9999)) / BigInteger.valueOf(10000)
        assertEquals(plain.expected(true, amount - transferFee), withFee.quoteOut(true, amount))
    }

    @Test
    fun `Q-047-12 technical a non-pool account of the program gives null`() {
        val data = fixture("raydium-amm-non-pool-account")
        assertNull(ADAPTER.decodePool(Pubkey.fromBase58("9DCxsMizn3H1hprZ7xWe6LDzeUeZBksYFpBWBtSf1PQX"), accountOf(data)))
    }

    @Test
    fun `Q-047-13 technical wrong owner gives null and a build failure`() {
        val data = poolData(SOL_USDC)
        val address = poolAddress(SOL_USDC)
        assertNull(ADAPTER.decodePool(address, accountOf(data, OTHER_OWNER)))
        assertNull(ADAPTER.decodePool(address, accountOf(data, ProgramIds.SPL_TOKEN)))
        val good = assertNotNull(ADAPTER.decodePool(address, accountOf(data)))
        val vaults = mapOf(good.vaultA to vaultAccount(SOL_USDC, true), good.vaultB to vaultAccount(SOL_USDC, false))
        val result = ADAPTER.buildPool(good, accountOf(data, OTHER_OWNER), vaults, context())
        assertTrue(result is BuildResult.Failed, "got $result")
    }

    @Test
    fun `Q-047-14 technical cut and longer data never crash, decode gives null`() {
        val data = poolData(SOL_USDC)
        val address = poolAddress(SOL_USDC)
        val good = assertNotNull(ADAPTER.decodePool(address, accountOf(data)))
        val vaults = mapOf(good.vaultA to vaultAccount(SOL_USDC, true), good.vaultB to vaultAccount(SOL_USDC, false))
        for (size in listOf(0, 1, 7, 8, 100, 335, 336, 400, 463, 464, 600, 751, 753, 800, 1500)) {
            val changed = if (size < data.size) data.copyOf(size) else data.copyOf(size)
            assertNull(ADAPTER.decodePool(address, accountOf(changed)), "size $size")
            val result = ADAPTER.buildPool(good, accountOf(changed), vaults, context())
            assertTrue(result is BuildResult.Failed, "size $size: $result")
            ADAPTER.liveAccounts(good, accountOf(changed), emptyMap())
        }
    }

    @Test
    fun `Q-047-15 technical a status that does not allow swaps gives null and a build failure`() {
        val address = poolAddress(SOL_USDC)
        val good = assertNotNull(ADAPTER.decodePool(address, accountOf(poolData(SOL_USDC))))
        val vaults = mapOf(good.vaultA to vaultAccount(SOL_USDC, true), good.vaultB to vaultAccount(SOL_USDC, false))
        // Program states: 0 uninitialized, 2 disabled, 3 withdraw only, 4 liquidity only, 5 order book only.
        for (status in listOf(0L, 2L, 3L, 4L, 5L, 8L, 255L, 1L shl 40)) {
            val data = poolData(SOL_USDC)
            putU64(data, 0, status)
            assertNull(ADAPTER.decodePool(address, accountOf(data)), "status $status")
            val result = ADAPTER.buildPool(good, accountOf(data), vaults, context())
            assertTrue(result is BuildResult.Failed, "status $status: $result")
        }
        val swapOnly = poolData(SOL_USDC)
        assertEquals(6L, u64At(swapOnly, 0).toLong(), "the fixture is a swap only pool")
        assertNotNull(ADAPTER.decodePool(address, accountOf(swapOnly)))
    }

    @Test
    fun `Q-047-16 technical bad vaults give a build failure and no crash`() {
        val data = poolData(SOL_USDC)
        val address = poolAddress(SOL_USDC)
        val account = accountOf(data)
        val good = assertNotNull(ADAPTER.decodePool(address, account))
        val coin = vaultAccount(SOL_USDC, true)
        val pc = vaultAccount(SOL_USDC, false)
        val cases =
            mapOf(
                "missing vault A" to mapOf(good.vaultA to null, good.vaultB to pc),
                "missing vault B" to mapOf(good.vaultA to coin, good.vaultB to null),
                "no accounts" to emptyMap(),
                "empty data" to mapOf(good.vaultA to SolanaAccount(ProgramIds.SPL_TOKEN, ByteArray(0)), good.vaultB to pc),
                "cut data" to mapOf(good.vaultA to SolanaAccount(ProgramIds.SPL_TOKEN, coin.data.copyOf(70)), good.vaultB to pc),
                "wrong owner" to mapOf(good.vaultA to SolanaAccount(OTHER_OWNER, coin.data), good.vaultB to pc),
                "swapped vaults" to mapOf(good.vaultA to pc, good.vaultB to coin),
            )
        for ((name, accounts) in cases) {
            val result = ADAPTER.buildPool(good, account, accounts, context())
            assertTrue(result is BuildResult.Failed, "$name: $result")
        }
    }

    @Test
    fun `Q-047-17 6-5 a vault owned by the Token-2022 program builds a pool`() {
        val built = build(SOL_USDC, coinVaultOwner = ProgramIds.TOKEN_2022)
        val amount = BigInteger.valueOf(1_000_000_000L)
        assertEquals(built.expected(true, amount), built.quoteOut(true, amount))
    }

    @Test
    fun `Q-047-18 technical a pool with no reserves left after need_take_pnl is a failure, not a crash`() {
        val address = poolAddress(SOL_USDC)
        val data = poolData(SOL_USDC)
        putU64(data, 192, u64At(vaultAccount(SOL_USDC, true).data, 64).toLong())
        val account = accountOf(data)
        val good = assertNotNull(ADAPTER.decodePool(address, account))
        val vaults = mapOf(good.vaultA to vaultAccount(SOL_USDC, true), good.vaultB to vaultAccount(SOL_USDC, false))
        val result = ADAPTER.buildPool(good, account, vaults, context())
        assertTrue(result is BuildResult.Failed, "got $result")
    }

    @Test
    fun `Q-047-19 technical the committed vectors are at least 10 and equal the QA formula`() {
        val lines =
            object {}.javaClass.getResourceAsStream("/vectors/raydium-amm-v4.csv")!!.bufferedReader().readLines()
                .filter { it.isNotBlank() && !it.startsWith("#") }
        val header = lines.first().split(",")
        val rows = lines.drop(1).map { line -> line.split(",").let { header.zip(it).toMap() } }
        assertTrue(rows.size >= 10, "only ${rows.size} vectors")
        val directions = rows.map { it.getValue("direction") }.toSet()
        assertEquals(2, directions.size, "both directions: $directions")
        for (row in rows) {
            val coinToPc = row.getValue("direction") == "coin_to_pc"
            val coin = BigInteger(row.getValue("coinReserve"))
            val pc = BigInteger(row.getValue("pcReserve"))
            val num = BigInteger(row.getValue("feeNumerator"))
            val den = BigInteger(row.getValue("feeDenominator"))
            val amount = BigInteger(row.getValue("amountIn"))
            val expected = if (coinToPc) oracle(coin, pc, amount, num, den) else oracle(pc, coin, amount, num, den)
            assertEquals(expected, BigInteger(row.getValue("amountOut")), "vector $row")
        }
    }

    @Test
    fun `Q-047-20 6-6 fixtures name their source and slot`() {
        val names =
            listOf(SOL_USDC, SOL_USDT, RAY_USDC).map { "raydium-amm-${it.name}-pool" } + "raydium-amm-non-pool-account"
        for (name in names) {
            val header = object {}.javaClass.getResourceAsStream("/fixtures/$name.b64")!!.bufferedReader().readLine()
            assertTrue(header.startsWith("#") && header.contains("slot") && header.contains("Source"), "$name: $header")
        }
        assertTrue(names.size >= 3)
    }
}
