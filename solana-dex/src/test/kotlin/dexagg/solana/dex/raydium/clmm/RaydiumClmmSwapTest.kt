package dexagg.solana.dex.raydium.clmm

import dexagg.core.market.QuoteResult
import dexagg.solana.dex.keys.Network
import dexagg.solana.dex.keys.ProgramIds
import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.pool.BuildContext
import dexagg.solana.dex.pool.BuildResult
import dexagg.solana.dex.pool.SolanaAccount
import dexagg.solana.dex.pool.SolanaPool
import dexagg.solana.dex.token.MintData
import dexagg.solana.dex.token.TransferFee
import dexagg.solana.dex.token.TransferFeeConfig
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.math.BigInteger
import java.math.MathContext
import java.time.Instant
import java.util.Base64
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class RaydiumClmmSwapTest {
    private val adapter = RaydiumClmmAdapter(Network.MAINNET)
    private val owner = adapter.programId
    private val noFee = MintData(6, null, null)
    private val chainTime = Instant.parse("2026-01-01T00:00:00Z")

    private class Fixture(
        val name: String,
        val address: String,
        val tickArrayStarts: List<Long>,
    )

    private val ts1 =
        Fixture(
            "sol-usdc-ts1",
            "8sLbNZoA1cfnvMJLPfp98ZLAnFSYCFApfJKMbiXNLwxj",
            listOf(-23940, -23760, -23700, -23640, -24000, -24060, -24120),
        )
    private val ts10 =
        Fixture(
            "sol-usdc-ts10",
            "2QdhepnKRTLjjSqPL1PtKNwqrUkoLee5Gqs8bvZhRdMv",
            listOf(-24000, -23400, -22800, -22200, -24600, -25200, -25800),
        )
    private val fixtures = listOf(ts1, ts10)

    private fun fixture(file: String): ByteArray {
        val text =
            checkNotNull(javaClass.getResourceAsStream("/fixtures/raydium-clmm-$file.b64")) { "Missing fixture $file" }
                .bufferedReader()
                .readLines()
        return Base64.getDecoder().decode(text.filterNot { it.startsWith("#") || it.isBlank() }.joinToString(""))
    }

    private fun account(file: String) = SolanaAccount(owner, fixture(file))

    private fun key(text: String) = Pubkey.fromBase58(text)

    private fun tickArrayFile(
        f: Fixture,
        start: Long,
    ) = "${f.name}-tickarray${if (start < 0) "m" else "p"}${Math.abs(start)}"

    /** The pool account and the accounts of one read: vaults, config, extension, and the saved tick arrays. */
    private class Read(
        val static: RaydiumClmmStatic,
        val poolAccount: SolanaAccount,
        val accounts: MutableMap<Pubkey, SolanaAccount?>,
    )

    private fun read(
        f: Fixture,
        poolAccount: SolanaAccount = account("${f.name}-pool"),
    ): Read {
        val static = adapter.decodePool(key(f.address), poolAccount) as RaydiumClmmStatic
        val accounts = mutableMapOf<Pubkey, SolanaAccount?>()
        accounts[static.vaultA] = SolanaAccount(ProgramIds.SPL_TOKEN, fixture("${f.name}-vault0"))
        accounts[static.vaultB] = SolanaAccount(ProgramIds.SPL_TOKEN, fixture("${f.name}-vault1"))
        accounts[static.ammConfig] = account("${f.name}-config")
        accounts[ClmmTickArrays.bitmapExtensionAddress(static.address, owner)] = account("${f.name}-bitmap-extension")
        for (start in f.tickArrayStarts) {
            accounts[ClmmTickArrays.tickArrayAddress(static.address, start, owner)] = account(tickArrayFile(f, start))
        }
        return Read(static, poolAccount, accounts)
    }

    private fun context(
        mintDataB: MintData = noFee,
        time: Instant = chainTime,
    ) = BuildContext(5, time, time, noFee, mintDataB)

    private fun build(
        read: Read,
        context: BuildContext = context(),
    ) = adapter.buildPool(read.static, read.poolAccount, read.accounts, context)

    private fun built(
        read: Read,
        context: BuildContext = context(),
    ): SolanaPool = assertIs<BuildResult.Built>(build(read, context)).pool

    private fun quoteAtoB(
        pool: SolanaPool,
        amount: Long,
    ) = pool.quote(pool.tokenA, BigInteger.valueOf(amount))

    private fun changedPool(
        f: Fixture,
        change: (ByteArray) -> Unit,
    ): SolanaAccount {
        val data = fixture("${f.name}-pool").copyOf()
        change(data)
        return SolanaAccount(owner, data)
    }

    private class Vector(
        val pool: String,
        val aToB: Boolean,
        val amountIn: BigInteger,
        val expected: String,
    )

    private fun vectors(): List<Vector> =
        checkNotNull(javaClass.getResourceAsStream("/vectors/raydium-clmm.csv"))
            .bufferedReader()
            .readLines()
            .drop(1)
            .filter { it.isNotBlank() }
            .map { it.split(",") }
            .map { Vector(it[0], it[1] == "a_to_b", BigInteger(it[2]), it[3]) }

    // ---- vectors ----

    @Test
    fun `F-13 AC 1 and AC 9 every vector gives exactly the expected output or not enough liquidity`() {
        val vectors = vectors()
        assertTrue(vectors.size >= 10)
        assertTrue(vectors.any { it.aToB } && vectors.any { !it.aToB })
        val pools = fixtures.associate { it.name to built(read(it)) }
        for (v in vectors) {
            val pool = pools.getValue(v.pool)
            val result = pool.quote(if (v.aToB) pool.tokenA else pool.tokenB, v.amountIn)
            val expected = if (v.expected == "NOT_ENOUGH") QuoteResult.NotEnoughLiquidity else QuoteResult.Filled(BigInteger(v.expected))
            assertEquals(expected, result, "${v.pool} ${if (v.aToB) "a_to_b" else "b_to_a"} ${v.amountIn}")
        }
        assertTrue(vectors.any { it.expected == "NOT_ENOUGH" })
        assertTrue(vectors.any { it.expected != "NOT_ENOUGH" && it.expected != "0" })
    }

    @Test
    fun `F-13 AC 1 the math object gives the gross output of the vectors`() {
        val v = vectors().first { it.pool == "sol-usdc-ts10" && it.aToB && it.expected != "NOT_ENOUGH" && it.expected != "0" }
        val read = read(ts10)
        val pool = built(read)
        // the same amount through the pool is the same, because the mints have no transfer fee
        assertEquals(QuoteResult.Filled(BigInteger(v.expected)), pool.quote(pool.tokenA, v.amountIn))
    }

    @Test
    fun `F-13 AC 8 a transfer fee mint changes the quote through SolanaPool`() {
        val fee = TransferFee(BigInteger.ZERO, BigInteger.valueOf(1_000_000_000_000_000L), 100) // 1 %
        val mintB = MintData(6, TransferFeeConfig(fee, fee), null)
        val plain = built(read(ts10))
        val withFee = built(read(ts10), context(mintB))
        val v = vectors().first { it.pool == "sol-usdc-ts10" && it.aToB && it.amountIn == BigInteger.valueOf(100_000_000_000) }
        val gross = BigInteger(v.expected)
        val expectedFee = (gross + BigInteger.valueOf(99)) / BigInteger.valueOf(100)
        assertEquals(QuoteResult.Filled(gross), plain.quote(plain.tokenA, v.amountIn))
        assertEquals(QuoteResult.Filled(gross - expectedFee), withFee.quote(withFee.tokenA, v.amountIn))
        // token B in: the input fee is taken first, so the pool gets less than the plain pool
        val w = vectors().first { it.pool == "sol-usdc-ts10" && !it.aToB && it.amountIn == BigInteger.valueOf(150_000_000) }
        val inFee = (w.amountIn + BigInteger.valueOf(99)) / BigInteger.valueOf(100)
        val netIn = w.amountIn - inFee
        val smaller = plain.quote(plain.tokenB, netIn)
        assertEquals(smaller, withFee.quote(withFee.tokenB, w.amountIn))
    }

    // ---- not enough liquidity and bitmap safety ----

    @Test
    fun `F-13 AC 9 an input larger than the read tick arrays can take gives NotEnoughLiquidity`() {
        for (f in fixtures) {
            val pool = built(read(f))
            assertEquals(QuoteResult.NotEnoughLiquidity, quoteAtoB(pool, 1_000_000_000_000_000L), f.name)
            assertEquals(QuoteResult.NotEnoughLiquidity, pool.quote(pool.tokenB, BigInteger.TEN.pow(18)), f.name)
            // an input above the u64 range of the program is also refused
            assertEquals(QuoteResult.NotEnoughLiquidity, pool.quote(pool.tokenA, BigInteger.TEN.pow(30)), f.name)
        }
    }

    @Test
    fun `a pool with no read tick array gives NotEnoughLiquidity in both directions`() {
        val read = read(ts10)
        for (start in ts10.tickArrayStarts) read.accounts.remove(ClmmTickArrays.tickArrayAddress(read.static.address, start, owner))
        val pool = built(read)
        assertEquals(QuoteResult.NotEnoughLiquidity, quoteAtoB(pool, 1_000))
        assertEquals(QuoteResult.NotEnoughLiquidity, pool.quote(pool.tokenB, BigInteger.valueOf(1_000)))
    }

    @Test
    fun `bitmap safety - the swap stops before an initialized array that was not read and never jumps over it`() {
        val full = built(read(ts10))
        val amount = 300_000_000_000L
        // with all arrays the swap needs more than the first two arrays below the price
        assertIs<QuoteResult.Filled>(quoteAtoB(full, amount))
        for (missing in listOf<SolanaAccount?>(null, SolanaAccount(owner, ByteArray(10)))) {
            val read = read(ts10)
            // the fresh bitmap marks the array at -24600, but it is not in accounts; the arrays at -25200 and -25800 are
            read.accounts[ClmmTickArrays.tickArrayAddress(read.static.address, -24600, owner)] = missing
            val pool = built(read)
            assertEquals(QuoteResult.NotEnoughLiquidity, quoteAtoB(pool, amount))
            // a small swap inside the first array does not need it
            assertEquals(quoteAtoB(full, 1_000_000_000), quoteAtoB(pool, 1_000_000_000))
        }
        val absent = read(ts10)
        absent.accounts.remove(ClmmTickArrays.tickArrayAddress(absent.static.address, -24600, owner))
        assertEquals(QuoteResult.NotEnoughLiquidity, quoteAtoB(built(absent), amount))
    }

    @Test
    fun `bitmap safety - a tick array of another pool or another start index stops the swap`() {
        val read = read(ts10)
        val other = account(tickArrayFile(ts10, -25200))
        read.accounts[ClmmTickArrays.tickArrayAddress(read.static.address, -24600, owner)] = other
        assertEquals(QuoteResult.NotEnoughLiquidity, quoteAtoB(built(read), 300_000_000_000L))
    }

    @Test
    fun `a tick with limit orders ends the swap there and the rest is NotEnoughLiquidity`() {
        val read = read(ts10)
        val address = ClmmTickArrays.tickArrayAddress(read.static.address, -24000, owner)
        val original = read.accounts.getValue(address)!!
        val array = assertNotNullArray(original)
        val pool = ClmmDecoder.pool(read.poolAccount, owner)!!
        val index = array.ticks.indexOfLast { it.initialized && it.tick <= pool.tickCurrent }
        val data = original.data.copyOf()
        val base = ClmmLayout.TICK_ARRAY_TICKS + index * ClmmLayout.TICK_STATE_SIZE
        data[base + ClmmLayout.TICK_ORDERS_AMOUNT] = 1
        read.accounts[address] = SolanaAccount(owner, data)
        val plain = built(read(ts10))
        val withOrders = built(read)
        // 1,000 lamports stay before the tick; 250,000,000 reach and pass it
        assertEquals(quoteAtoB(plain, 1_000), quoteAtoB(withOrders, 1_000))
        assertIs<QuoteResult.Filled>(quoteAtoB(plain, 250_000_000))
        assertEquals(QuoteResult.NotEnoughLiquidity, quoteAtoB(withOrders, 250_000_000))
    }

    private fun assertNotNullArray(account: SolanaAccount) = checkNotNull(ClmmDecoder.tickArray(account, owner))

    // ---- build failures ----

    @Test
    fun `F-11 AC 1 a pool is built from real accounts`() {
        for (f in fixtures) {
            val pool = built(read(f))
            assertEquals("Raydium CLMM", pool.dex)
            assertEquals(f.address, pool.id.address)
            assertEquals(chainTime, pool.dataTime)
        }
    }

    @Test
    fun `buildPool fails when swaps are switched off`() {
        val read = read(ts10, changedPool(ts10) { it[ClmmLayout.POOL_STATUS] = 16 })
        assertIs<BuildResult.Failed>(build(read))
        // other status bits do not stop swaps
        val other = read(ts10, changedPool(ts10) { it[ClmmLayout.POOL_STATUS] = 15 })
        assertIs<BuildResult.Built>(build(other))
    }

    @Test
    fun `buildPool fails before the open time and builds after it`() {
        fun openAt(seconds: Long) =
            changedPool(ts10) { data ->
                for (i in 0 until 8) {
                    data[ClmmLayout.POOL_OPEN_TIME + i] =
                        ((seconds shr (8 * i)) and 0xff).toByte()
                }
            }
        val now = chainTime.epochSecond
        assertIs<BuildResult.Failed>(build(read(ts10, openAt(now + 1))))
        assertIs<BuildResult.Failed>(build(read(ts10, openAt(now))))
        assertIs<BuildResult.Built>(build(read(ts10, openAt(now - 1))))
    }

    @Test
    fun `buildPool fails for a fee on a fixed token and for the dynamic fee (ADR-017)`() {
        assertIs<BuildResult.Failed>(build(read(ts10, changedPool(ts10) { it[ClmmLayout.POOL_FEE_ON] = 1 })))
        assertIs<BuildResult.Failed>(build(read(ts10, changedPool(ts10) { it[ClmmLayout.POOL_FEE_ON] = 2 })))
        assertIs<BuildResult.Failed>(build(read(ts10, changedPool(ts10) { it[ClmmLayout.POOL_DYNAMIC_FEE_INFO + 79] = 1 })))
        assertIs<BuildResult.Failed>(build(read(ts10, changedPool(ts10) { it[ClmmLayout.POOL_DYNAMIC_FEE_INFO + 3] = 1 })))
    }

    @Test
    fun `buildPool fails for a missing or wrong AmmConfig and a broken pool account`() {
        val missing = read(ts10)
        missing.accounts[missing.static.ammConfig] = null
        assertIs<BuildResult.Failed>(build(missing))
        val wrong = read(ts10)
        wrong.accounts[wrong.static.ammConfig] = account("${ts1.name}-vault0")
        assertIs<BuildResult.Failed>(build(wrong))
        val broken = read(ts10)
        assertIs<BuildResult.Failed>(
            adapter.buildPool(broken.static, SolanaAccount(owner, ByteArray(20)), broken.accounts, context()),
        )
    }

    @Test
    fun `buildPool fails for a trade fee rate of 100 percent`() {
        val read = read(ts10)
        val data =
            read.accounts
                .getValue(read.static.ammConfig)!!
                .data
                .copyOf()
        val rate = 1_000_000
        for (i in 0 until 4) data[ClmmLayout.CONFIG_TRADE_FEE_RATE + i] = ((rate shr (8 * i)) and 0xff).toByte()
        read.accounts[read.static.ammConfig] = SolanaAccount(owner, data)
        assertIs<BuildResult.Failed>(build(read))
    }

    // ---- program math ----

    @Test
    fun `sqrt price at tick gives the program constants at the ends and 2 to the 64 at tick 0`() {
        assertEquals(ClmmSqrtMath.MIN_SQRT_PRICE_X64, ClmmSqrtMath.sqrtPriceAtTick(ClmmTickArrays.MIN_TICK))
        assertEquals(ClmmSqrtMath.MAX_SQRT_PRICE_X64, ClmmSqrtMath.sqrtPriceAtTick(ClmmTickArrays.MAX_TICK))
        assertEquals(BigInteger.ONE.shiftLeft(64), ClmmSqrtMath.sqrtPriceAtTick(0))
    }

    @Test
    fun `sqrt price at tick agrees with 1_0001 to the tick over 2 within 1e-12`() {
        val mc = MathContext(60)
        val root = BigDecimal("1.0001").sqrt(mc)
        for (tick in listOf(-50_000, -23_892, -1, 1, 7, 12_345, 50_000)) {
            val exact =
                (
                    if (tick >=
                        0
                    ) {
                        root.pow(tick, mc)
                    } else {
                        BigDecimal.ONE.divide(root.pow(-tick, mc), mc)
                    }
                ).multiply(BigDecimal(BigInteger.ONE.shiftLeft(64)))
            val got = BigDecimal(ClmmSqrtMath.sqrtPriceAtTick(tick))
            assertTrue(got.subtract(exact).abs().divide(exact, mc) < BigDecimal("1e-12"), "tick $tick")
        }
    }

    @Test
    fun `the swap step rounds as the program - a hand made step`() {
        // liquidity 2^64, price 1.0 (2^64), target 4 % higher in price. Token 1 in (one for zero), fee 0.25 % (2500)
        val one = BigInteger.ONE.shiftLeft(64)
        val liquidity = one
        val target = one + one / BigInteger.valueOf(25)
        // reaching the target needs amount_in = ceil(L * diff / 2^64) = diff, because L is 2^64
        val reachIn = target - one
        assertEquals(BigInteger("737869762948382064"), reachIn)
        val enough = BigInteger.valueOf(1_000_000_000_000_000_000L)
        val step = checkNotNull(ClmmSqrtMath.computeSwapStep(one, target, liquidity, enough, 2500, false))
        assertEquals(target, step.sqrtPriceNextX64)
        assertEquals(reachIn, step.amountIn)
        assertEquals(ceil(reachIn * BigInteger.valueOf(2500), BigInteger.valueOf(997_500)), step.feeAmount)
        // a small input stops between the ticks: all of it is used, and the fee is what is left after amount_in
        val small = BigInteger.valueOf(1_000_003)
        val partial = checkNotNull(ClmmSqrtMath.computeSwapStep(one, target, liquidity, small, 2500, false))
        val forPrice = small * BigInteger.valueOf(997_500) / BigInteger.valueOf(1_000_000)
        assertEquals(one + (forPrice.shiftLeft(64) / liquidity), partial.sqrtPriceNextX64)
        assertEquals(small, partial.amountIn + partial.feeAmount)
    }

    private fun ceil(
        x: BigInteger,
        y: BigInteger,
    ): BigInteger = (x + y - BigInteger.ONE) / y
}
