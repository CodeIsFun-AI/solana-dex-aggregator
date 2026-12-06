package dexagg.solana.dex.orca.whirlpools

import dexagg.core.market.QuoteResult
import dexagg.solana.dex.keys.Network
import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.pool.BuildContext
import dexagg.solana.dex.pool.BuildResult
import dexagg.solana.dex.pool.SolanaAccount
import dexagg.solana.dex.pool.SolanaPool
import dexagg.solana.dex.token.MintData
import dexagg.solana.dex.token.TransferFee
import dexagg.solana.dex.token.TransferFeeConfig
import org.junit.jupiter.api.Test
import java.math.BigInteger
import java.time.Instant
import java.util.Base64
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class OrcaWhirlpoolsSwapTest {
    private val adapter = OrcaWhirlpoolsAdapter(Network.MAINNET)
    private val owner = adapter.programId
    private val noFee = MintData(6, null, null)

    private class Fixture(
        val name: String,
        val address: String,
        val tickArrayStarts: List<Long>,
    )

    private val ts4 =
        Fixture(
            "sol-usdc-ts4",
            "Czfq3xZZDmsdGdUyrNLtRhGc47cXcZtLG4crryfu44zE",
            listOf(-22528, -22880, -23232, -23584, -23936, -24288, -24640, -24992, -25344),
        )
    private val adaptive = Fixture("adaptive-ts1", "6oFJ2FnsQ89gH2eXgBFEjnKh6YjgwDyvZyxEsRAHWByB", listOf(-13464, -13376, -13288))
    private val fixtures = listOf(ts4, adaptive)

    private fun fixture(file: String): ByteArray {
        val text =
            checkNotNull(javaClass.getResourceAsStream("/fixtures/orca-whirlpools-$file.b64")) { "Missing fixture $file" }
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

    private class Read(
        val static: OrcaWhirlpoolsStatic,
        val poolAccount: SolanaAccount,
        val accounts: MutableMap<Pubkey, SolanaAccount?>,
    )

    private fun read(
        f: Fixture,
        poolAccount: SolanaAccount = account("${f.name}-pool"),
    ): Read {
        val static = adapter.decodePool(key(f.address), poolAccount) as OrcaWhirlpoolsStatic
        val accounts = mutableMapOf<Pubkey, SolanaAccount?>()
        for (start in f.tickArrayStarts) {
            accounts[WhirlpoolTickArrays.tickArrayAddress(static.address, start, owner)] = account(tickArrayFile(f, start))
        }
        if (static.usesAdaptiveFee) accounts[WhirlpoolTickArrays.oracleAddress(static.address, owner)] = account("${f.name}-oracle")
        return Read(static, poolAccount, accounts)
    }

    private fun context(
        mintDataB: MintData = noFee,
        seconds: Long = 1_759_761_200L,
    ) = Instant.ofEpochSecond(seconds).let { BuildContext(5, it, it, noFee, mintDataB) }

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

    private fun changed(
        f: Fixture,
        file: String,
        change: (ByteArray) -> Unit,
    ): SolanaAccount {
        val data = fixture("${f.name}-$file").copyOf()
        change(data)
        return SolanaAccount(owner, data)
    }

    private class Vector(
        val pool: String,
        val aToB: Boolean,
        val amountIn: BigInteger,
        val timestamp: Long,
        val expected: String,
        val ticksCrossed: Int,
    )

    private fun vectors(): List<Vector> =
        checkNotNull(javaClass.getResourceAsStream("/vectors/orca-whirlpools.csv"))
            .bufferedReader()
            .readLines()
            .drop(1)
            .filter { it.isNotBlank() }
            .map { it.split(",") }
            .map { Vector(it[0], it[1] == "a_to_b", BigInteger(it[2]), it[3].toLong(), it[4], it.getOrNull(5)?.toIntOrNull() ?: 0) }

    // ---- vectors ----

    @Test
    fun `F-13 AC 1 and AC 9 every vector gives exactly the expected output or not enough liquidity`() {
        val vectors = vectors()
        assertTrue(vectors.size >= 10)
        assertTrue(vectors.any { it.aToB } && vectors.any { !it.aToB })
        for (v in vectors) {
            val f = fixtures.first { it.name == v.pool }
            val pool = built(read(f), context(seconds = v.timestamp))
            val result = pool.quote(if (v.aToB) pool.tokenA else pool.tokenB, v.amountIn)
            val expected = if (v.expected == "NOT_ENOUGH") QuoteResult.NotEnoughLiquidity else QuoteResult.Filled(BigInteger(v.expected))
            assertEquals(expected, result, "${v.pool} ${if (v.aToB) "a_to_b" else "b_to_a"} ${v.amountIn} at ${v.timestamp}")
        }
    }

    @Test
    fun `F-13 AC 1 the vectors cover small and large amounts, crossed ticks, the adaptive fee, and the not enough case`() {
        val vectors = vectors()
        assertTrue(vectors.any { it.expected == "NOT_ENOUGH" && it.pool == "sol-usdc-ts4" && it.aToB })
        assertTrue(vectors.any { it.expected == "NOT_ENOUGH" && it.pool == "sol-usdc-ts4" && !it.aToB })
        assertTrue(vectors.any { it.expected != "NOT_ENOUGH" && it.expected != "0" && it.amountIn < BigInteger.valueOf(10_000) })
        assertTrue(vectors.count { it.ticksCrossed >= 2 && it.aToB } >= 2)
        assertTrue(vectors.count { it.ticksCrossed >= 2 && !it.aToB } >= 2)
        // the adaptive fee pool gives other outputs at other times, for the same amount
        val sameAmount = vectors.filter { it.pool == "adaptive-ts1" && !it.aToB && it.amountIn == BigInteger.TEN.pow(17) }
        assertTrue(sameAmount.map { it.expected }.toSet().size >= 2)
    }

    @Test
    fun `F-13 AC 8 a transfer fee mint changes the quote through SolanaPool`() {
        val fee = TransferFee(BigInteger.ZERO, BigInteger.valueOf(1_000_000_000_000_000L), 100) // 1 %
        val mintB = MintData(6, TransferFeeConfig(fee, fee), null)
        val plain = built(read(ts4))
        val withFee = built(read(ts4), context(mintB))
        val v = vectors().first { it.pool == "sol-usdc-ts4" && it.aToB && it.amountIn == BigInteger.valueOf(10_000_000_000) }
        val gross = BigInteger(v.expected)
        val expectedFee = (gross + BigInteger.valueOf(99)) / BigInteger.valueOf(100)
        assertEquals(QuoteResult.Filled(gross), plain.quote(plain.tokenA, v.amountIn))
        assertEquals(QuoteResult.Filled(gross - expectedFee), withFee.quote(withFee.tokenA, v.amountIn))
        // token B in: the input fee is taken first, so the pool gets less than the plain pool
        val w = vectors().first { it.pool == "sol-usdc-ts4" && !it.aToB && it.amountIn == BigInteger.valueOf(100_000_000) }
        val inFee = (w.amountIn + BigInteger.valueOf(99)) / BigInteger.valueOf(100)
        assertEquals(plain.quote(plain.tokenB, w.amountIn - inFee), withFee.quote(withFee.tokenB, w.amountIn))
    }

    // ---- not enough liquidity ----

    @Test
    fun `F-13 AC 9 an input larger than the read tick arrays can take gives NotEnoughLiquidity`() {
        for (f in fixtures) {
            val pool = built(read(f))
            assertEquals(QuoteResult.NotEnoughLiquidity, pool.quote(pool.tokenB, BigInteger.TEN.pow(18)), f.name)
            assertEquals(QuoteResult.NotEnoughLiquidity, pool.quote(pool.tokenA, BigInteger.TEN.pow(30)), f.name)
        }
        val pool = built(read(ts4))
        assertEquals(QuoteResult.NotEnoughLiquidity, quoteAtoB(pool, 1_000_000_000_000_000L))
    }

    @Test
    fun `a pool with no read tick array gives NotEnoughLiquidity in both directions`() {
        val read = read(ts4)
        for (start in ts4.tickArrayStarts) read.accounts.remove(WhirlpoolTickArrays.tickArrayAddress(read.static.address, start, owner))
        val pool = built(read)
        assertEquals(QuoteResult.NotEnoughLiquidity, quoteAtoB(pool, 1_000))
        assertEquals(QuoteResult.NotEnoughLiquidity, pool.quote(pool.tokenB, BigInteger.valueOf(1_000)))
    }

    @Test
    fun `a missing tick array has no liquidity - the swap stops before it and never jumps over it`() {
        val full = built(read(ts4))
        val amount = 3_000_000_000_000L
        assertIs<QuoteResult.Filled>(quoteAtoB(full, amount))
        for (missing in listOf<SolanaAccount?>(null, SolanaAccount(owner, ByteArray(10)))) {
            val read = read(ts4)
            // the arrays at -24640 and -24992 are read, but the one between the current array and them is not
            read.accounts[WhirlpoolTickArrays.tickArrayAddress(read.static.address, -24288, owner)] = missing
            val pool = built(read)
            assertEquals(QuoteResult.NotEnoughLiquidity, quoteAtoB(pool, amount))
            assertEquals(quoteAtoB(full, 1_000_000), quoteAtoB(pool, 1_000_000))
        }
    }

    @Test
    fun `a tick array of another pool or another start index stops the swap`() {
        val read = read(ts4)
        read.accounts[WhirlpoolTickArrays.tickArrayAddress(read.static.address, -24288, owner)] = account(tickArrayFile(ts4, -24992))
        assertEquals(QuoteResult.NotEnoughLiquidity, quoteAtoB(built(read), 3_000_000_000_000L))
        val other = read(ts4)
        val data = fixture(tickArrayFile(ts4, -24288)).copyOf()
        data[9956] = (data[9956] + 1).toByte() // the pool key of the fixed format
        other.accounts[WhirlpoolTickArrays.tickArrayAddress(other.static.address, -24288, owner)] = SolanaAccount(owner, data)
        assertEquals(QuoteResult.NotEnoughLiquidity, quoteAtoB(built(other), 3_000_000_000_000L))
    }

    // ---- build failures ----

    @Test
    fun `F-11 AC 1 a pool is built from the real accounts of both tick array formats`() {
        for (f in fixtures) {
            val pool = built(read(f))
            assertEquals("Orca Whirlpools", pool.dex)
            assertEquals(f.address, pool.id.address)
            assertTrue(pool.dataTime != null)
        }
        assertTrue(
            WhirlpoolDecoder.tickArray(account(tickArrayFile(ts4, -23936)), owner)!!.dynamic.not() &&
                WhirlpoolDecoder.tickArray(account(tickArrayFile(adaptive, -13376)), owner)!!.dynamic,
        )
    }

    @Test
    fun `a pool that cannot swap now is a build failure`() {
        // not a pool account
        assertIs<BuildResult.Failed>(adapter.buildPool(read(ts4).static, SolanaAccount(owner, ByteArray(653)), emptyMap(), context()))
        // tick spacing 0
        val base = read(ts4)
        val noSpacing =
            changed(ts4, "pool") {
                it[41] = 0
                it[42] = 0
                it[43] = 0
                it[44] = 0
            }
        assertIs<BuildResult.Failed>(adapter.buildPool(base.static, noSpacing, base.accounts, context()))
        // square root price below the lowest price
        val noPrice = changed(ts4, "pool") { for (i in 65 until 81) it[i] = 0 }
        assertIs<BuildResult.Failed>(adapter.buildPool(base.static, noPrice, base.accounts, context()))
    }

    @Test
    fun `an adaptive fee pool without a valid oracle, or not yet open, is a build failure`() {
        val missing = read(adaptive)
        missing.accounts.remove(WhirlpoolTickArrays.oracleAddress(missing.static.address, owner))
        assertIs<BuildResult.Failed>(build(missing))
        val wrong = read(adaptive)
        wrong.accounts[WhirlpoolTickArrays.oracleAddress(wrong.static.address, owner)] = account("adaptive-ts1-pool")
        assertIs<BuildResult.Failed>(build(wrong))
        // trading starts at 1759770000 (offset 40 of the oracle)
        val notOpen = read(adaptive)
        notOpen.accounts[WhirlpoolTickArrays.oracleAddress(notOpen.static.address, owner)] =
            changed(adaptive, "oracle") {
                java.nio.ByteBuffer
                    .wrap(it)
                    .order(java.nio.ByteOrder.LITTLE_ENDIAN)
                    .putLong(40, 1_759_770_000L)
            }
        assertIs<BuildResult.Failed>(build(notOpen))
        assertIs<BuildResult.Built>(build(notOpen, context(seconds = 1_759_770_000L)))
        // a chain time before the last update of the oracle
        assertIs<BuildResult.Failed>(build(read(adaptive), context(seconds = 1_759_761_000L)))
    }

    // ---- math details ----

    @Test
    fun `the tick math gives the program constants at the highest and lowest tick and rounds back to the tick`() {
        assertEquals(WhirlpoolTickMath.MAX_SQRT_PRICE, WhirlpoolTickMath.sqrtPriceAtTick(WhirlpoolTickArrays.MAX_TICK_INDEX))
        assertEquals(WhirlpoolTickMath.MIN_SQRT_PRICE, WhirlpoolTickMath.sqrtPriceAtTick(WhirlpoolTickArrays.MIN_TICK_INDEX))
        assertEquals(BigInteger.ONE.shiftLeft(64), WhirlpoolTickMath.sqrtPriceAtTick(0))
        for (tick in listOf(-443636, -300000, -23904, -13315, -1, 0, 1, 7, 13315, 250000, 443635)) {
            val price = WhirlpoolTickMath.sqrtPriceAtTick(tick)
            assertEquals(tick, WhirlpoolTickMath.tickAtSqrtPrice(price), "tick $tick")
            assertEquals(tick - 1, WhirlpoolTickMath.tickAtSqrtPrice(price - BigInteger.ONE), "just below tick $tick")
        }
    }

    @Test
    fun `the quote does not change between calls and a zero result is a fill of 0`() {
        val pool = built(read(ts4))
        assertEquals(QuoteResult.Filled(BigInteger.ZERO), quoteAtoB(pool, 1))
        assertEquals(quoteAtoB(pool, 123_456_789), quoteAtoB(pool, 123_456_789))
    }
}
