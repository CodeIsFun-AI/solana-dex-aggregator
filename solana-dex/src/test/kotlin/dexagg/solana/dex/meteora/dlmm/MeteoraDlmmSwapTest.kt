package dexagg.solana.dex.meteora.dlmm

import dexagg.core.market.QuoteResult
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

class MeteoraDlmmSwapTest {
    private val adapter = MeteoraDlmmAdapter()
    private val owner = adapter.programId
    private val noFee = MintData(6, null, null)

    private class Fixture(
        val name: String,
        val address: String,
        val arrayIndexes: List<Long>,
        val hasExtension: Boolean,
    )

    private val bs10 = Fixture("sol-usdc-bs10", "BGm1tav58oGcsQJehL9WXBFXF7D27vZsKefj4xJKD5Y", (-38L..-32L).toList(), true)
    private val bs4 = Fixture("sol-usdc-bs4", "5rCf1DM8LjKTw4YqhnoLcngyZYeNnQqztScTogYHAS6", (-89L..-83L).toList(), false)
    private val bs2 = Fixture("extension-bs2", "HDhWhQCBrSh9xNWmNtsTi86eWj3yCoEiaRodjgNydo1b", (642L..648L).toList(), true)
    private val fixtures = listOf(bs10, bs4, bs2)

    private fun fixture(file: String): ByteArray {
        val text =
            checkNotNull(javaClass.getResourceAsStream("/fixtures/meteora-dlmm-$file.b64")) { "Missing fixture $file" }
                .bufferedReader()
                .readLines()
        return Base64.getDecoder().decode(text.filterNot { it.startsWith("#") || it.isBlank() }.joinToString(""))
    }

    private fun account(file: String) = SolanaAccount(owner, fixture(file))

    private fun key(text: String) = Pubkey.fromBase58(text)

    private fun arrayFile(
        f: Fixture,
        index: Long,
    ) = "${f.name}-binarray${if (index < 0) "m" else ""}${Math.abs(index)}"

    private class Read(
        val static: MeteoraDlmmStatic,
        val poolAccount: SolanaAccount,
        val accounts: MutableMap<Pubkey, SolanaAccount?>,
    )

    private fun read(
        f: Fixture,
        poolAccount: SolanaAccount = account("${f.name}-pair"),
    ): Read {
        val static = adapter.decodePool(key(f.address), poolAccount) as MeteoraDlmmStatic
        val accounts = mutableMapOf<Pubkey, SolanaAccount?>()
        val extension = DlmmBinArrays.bitmapExtensionAddress(static.address)
        accounts[extension] = if (f.hasExtension) account("${f.name}-extension") else null
        for (index in f.arrayIndexes) accounts[DlmmBinArrays.binArrayAddress(static.address, index)] = account(arrayFile(f, index))
        return Read(static, poolAccount, accounts)
    }

    private fun lastUpdate(f: Fixture): Long = DlmmDecoder.pair(account("${f.name}-pair"))!!.variableParameters.lastUpdateTimestamp

    private fun context(
        mintDataB: MintData = noFee,
        seconds: Long = 1_793_662_300L,
        slot: Long? = 464_681_250L,
    ) = Instant.ofEpochSecond(seconds).let { BuildContext(5, it, it, noFee, mintDataB, slot) }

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
        change: (ByteArray) -> Unit,
    ): SolanaAccount {
        val data = fixture("${f.name}-pair").copyOf()
        change(data)
        return SolanaAccount(owner, data)
    }

    private class Vector(
        val pool: String,
        val aToB: Boolean,
        val amountIn: BigInteger,
        val timestamp: Long,
        val expected: String,
        val binsCrossed: Int,
    )

    private fun vectors(): List<Vector> =
        checkNotNull(javaClass.getResourceAsStream("/vectors/meteora-dlmm.csv"))
            .bufferedReader()
            .readLines()
            .drop(1)
            .filter { it.isNotBlank() }
            .map { it.split(",") }
            .map { Vector(it[0], it[1] == "a_to_b", BigInteger(it[2]), it[3].toLong(), it[4], it[5].toInt()) }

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
    fun `F-13 AC 1 the vectors cover small and large amounts, crossed bins, three chain times, and the not enough case`() {
        val vectors = vectors()
        for (f in fixtures) {
            val own = vectors.filter { it.pool == f.name }
            assertTrue(own.any { it.aToB } && own.any { !it.aToB }, f.name)
            assertTrue(own.any { it.expected == "NOT_ENOUGH" }, f.name)
            assertEquals(3, own.map { it.timestamp }.toSet().size, f.name)
        }
        assertTrue(vectors.count { it.binsCrossed >= 2 && it.aToB } >= 2)
        assertTrue(vectors.count { it.binsCrossed >= 2 && !it.aToB } >= 2)
        assertTrue(vectors.any { it.expected != "NOT_ENOUGH" && it.expected != "0" && it.amountIn < BigInteger.valueOf(10_000) })
        // the variable fee depends on the chain time: the same amount gives other outputs at other times
        val sameAmount = vectors.filter { it.pool == bs10.name && !it.aToB && it.amountIn == BigInteger.valueOf(100_000_000_000L) }
        assertTrue(sameAmount.map { it.expected }.toSet().size >= 2)
        // the pair with the bitmap extension: bin arrays above index 511
        assertTrue(vectors.any { it.pool == bs2.name && it.expected != "NOT_ENOUGH" && it.expected != "0" })
    }

    @Test
    fun `F-13 AC 8 a transfer fee mint changes the quote through SolanaPool`() {
        val fee = TransferFee(BigInteger.ZERO, BigInteger.valueOf(1_000_000_000_000_000L), 100) // 1 %
        val mintB = MintData(6, TransferFeeConfig(fee, fee), null)
        val v = vectors().first { it.pool == bs10.name && it.aToB && it.amountIn == BigInteger.valueOf(100_000_000_000L) }
        val plain = built(read(bs10), context(seconds = v.timestamp))
        val withFee = built(read(bs10), context(mintB, seconds = v.timestamp))
        val gross = BigInteger(v.expected)
        val expectedFee = (gross + BigInteger.valueOf(99)) / BigInteger.valueOf(100)
        assertEquals(QuoteResult.Filled(gross), plain.quote(plain.tokenA, v.amountIn))
        assertEquals(QuoteResult.Filled(gross - expectedFee), withFee.quote(withFee.tokenA, v.amountIn))
        // token B in: the input fee is taken first, so the pool gets less than the plain pool
        val w =
            vectors().first {
                it.pool == bs10.name && it.timestamp == v.timestamp && !it.aToB &&
                    it.amountIn == BigInteger.valueOf(1_000_000_000L)
            }
        val inFee = (w.amountIn + BigInteger.valueOf(99)) / BigInteger.valueOf(100)
        assertEquals(plain.quote(plain.tokenB, w.amountIn - inFee), withFee.quote(withFee.tokenB, w.amountIn))
    }

    // ---- not enough liquidity and bitmap safety ----

    @Test
    fun `F-13 AC 9 an input larger than the read bin arrays can take gives NotEnoughLiquidity`() {
        for (f in fixtures) {
            val pool = built(read(f))
            assertEquals(QuoteResult.NotEnoughLiquidity, pool.quote(pool.tokenB, BigInteger.TEN.pow(30)), f.name)
            assertEquals(QuoteResult.NotEnoughLiquidity, pool.quote(pool.tokenA, BigInteger.TEN.pow(30)), f.name)
        }
    }

    @Test
    fun `a bin array that the fresh bitmap marks but accounts lacks stops the swap before it`() {
        val full = built(read(bs4))
        val amount = 5_000_000_000_000L // crosses 234 bins down: through the arrays below the active one
        assertIs<QuoteResult.Filled>(quoteAtoB(full, amount))
        for (missing in listOf<SolanaAccount?>(null, SolanaAccount(owner, ByteArray(10)))) {
            val read = read(bs4)
            read.accounts[DlmmBinArrays.binArrayAddress(read.static.address, -87)] = missing
            val pool = built(read)
            assertEquals(QuoteResult.NotEnoughLiquidity, quoteAtoB(pool, amount))
            // an amount that the active array can take is not changed
            assertEquals(quoteAtoB(full, 1_000_000), quoteAtoB(pool, 1_000_000))
        }
        // the array is not in the map at all
        val read = read(bs4)
        read.accounts.remove(DlmmBinArrays.binArrayAddress(read.static.address, -87))
        assertEquals(QuoteResult.NotEnoughLiquidity, quoteAtoB(built(read), amount))
        // it never jumps over the missing array to the arrays behind it, even with a small gap input
        val big = quoteAtoB(built(read), 100_000_000_000_000L)
        assertEquals(QuoteResult.NotEnoughLiquidity, big)
    }

    @Test
    fun `the swap up stops before a missing bin array too`() {
        val read = read(bs10)
        val full = built(read(bs10))
        val amount = 300_000_000_000L
        assertIs<QuoteResult.Filled>(full.quote(full.tokenB, BigInteger.valueOf(amount)))
        // the active bin is in array -35; the swap up needs array -34 after it
        read.accounts.remove(DlmmBinArrays.binArrayAddress(read.static.address, -34))
        val pool = built(read)
        assertEquals(QuoteResult.NotEnoughLiquidity, pool.quote(pool.tokenB, BigInteger.valueOf(amount)))
    }

    @Test
    fun `a bin array of another pair, or at another address, is not used`() {
        val read = read(bs4)
        val amount = 5_000_000_000_000L
        read.accounts[DlmmBinArrays.binArrayAddress(read.static.address, -87)] = account(arrayFile(bs4, -88))
        assertEquals(QuoteResult.NotEnoughLiquidity, quoteAtoB(built(read), amount))
        val other = read(bs4)
        val data = fixture(arrayFile(bs4, -87)).copyOf()
        data[DlmmLayout.ARRAY_PAIR] = (data[DlmmLayout.ARRAY_PAIR] + 1).toByte()
        other.accounts[DlmmBinArrays.binArrayAddress(other.static.address, -87)] = SolanaAccount(owner, data)
        assertEquals(QuoteResult.NotEnoughLiquidity, quoteAtoB(built(other), amount))
    }

    @Test
    fun `an unread or invalid bitmap extension stops the swap where the pair bitmap ends, an absent one has no arrays`() {
        val pair = read(bs2)
        val extensionAddress = DlmmBinArrays.bitmapExtensionAddress(pair.static.address)
        val full = built(pair)
        assertIs<QuoteResult.Filled>(full.quote(full.tokenB, BigInteger.valueOf(1_000_000)))
        val unread = read(bs2)
        unread.accounts.remove(extensionAddress)
        val absent = read(bs2)
        absent.accounts[extensionAddress] = null
        val wrongPair = read(bs2)
        wrongPair.accounts[extensionAddress] = account("sol-usdc-bs10-extension")
        for (r in listOf(unread, absent, wrongPair)) {
            val pool = built(r)
            assertEquals(QuoteResult.NotEnoughLiquidity, pool.quote(pool.tokenB, BigInteger.valueOf(1_000_000)))
            assertEquals(QuoteResult.NotEnoughLiquidity, pool.quote(pool.tokenA, BigInteger.valueOf(1_000_000)))
        }
    }

    @Test
    fun `the bitmap of the pair decides which arrays are used, not the arrays in accounts`() {
        // clear the bitmap bit of the array below the active one: the swap cannot reach the array behind it
        val read = read(bs4, changed(bs4) { data -> clearBitmapBit(data, -87) })
        val pool = built(read)
        assertEquals(QuoteResult.NotEnoughLiquidity, quoteAtoB(pool, 5_000_000_000_000L))
        assertIs<QuoteResult.Filled>(quoteAtoB(pool, 1_000_000))
    }

    private fun clearBitmapBit(
        data: ByteArray,
        index: Int,
    ) {
        val bit = index + DlmmBinArrays.INTERNAL_BITMAP_SIZE
        val offset = DlmmLayout.PAIR_BIN_ARRAY_BITMAP + bit / 8
        data[offset] = (data[offset].toInt() and (1 shl (bit % 8)).inv()).toByte()
    }

    // ---- build failures ----

    @Test
    fun `F-11 AC 1 a pool is built from the real accounts`() {
        for (f in fixtures) {
            val pool = built(read(f))
            assertEquals("Meteora DLMM", pool.dex)
            assertEquals(f.address, pool.id.address)
            assertTrue(pool.dataTime != null)
        }
    }

    @Test
    fun `a pair that is disabled, not active yet, or not a pair is a build failure`() {
        val base = read(bs10)
        // not a pair account
        assertIs<BuildResult.Failed>(adapter.buildPool(base.static, SolanaAccount(owner, ByteArray(904)), base.accounts, context()))
        // disabled
        val disabled = changed(bs10) { it[DlmmLayout.PAIR_STATUS] = 1 }
        assertIs<BuildResult.Failed>(adapter.buildPool(base.static, disabled, base.accounts, context()))
        // a bin step of 0
        val noStep = changed(bs10) { it[DlmmLayout.PAIR_BIN_STEP] = 0 }
        assertIs<BuildResult.Failed>(adapter.buildPool(base.static, noStep, base.accounts, context()))
    }

    @Test
    fun `the activation point is checked against the chain time or the slot`() {
        val base = read(bs10)

        fun withPoint(
            type: Int,
            point: Long,
        ) = changed(bs10) {
            it[DlmmLayout.PAIR_ACTIVATION_TYPE] = type.toByte()
            for (i in 0 until 8) it[DlmmLayout.PAIR_ACTIVATION_POINT + i] = (point shr (8 * i)).toByte()
        }

        fun build(
            account: SolanaAccount,
            context: BuildContext,
        ) = adapter.buildPool(base.static, account, base.accounts, context)

        val now = 1_793_662_300L
        // time type: not reached, exactly reached, passed
        assertIs<BuildResult.Failed>(build(withPoint(1, now + 1), context(seconds = now)))
        assertIs<BuildResult.Built>(build(withPoint(1, now), context(seconds = now)))
        assertIs<BuildResult.Built>(build(withPoint(1, now - 1), context(seconds = now)))
        // time type ignores the slot
        assertIs<BuildResult.Built>(build(withPoint(1, now), context(seconds = now, slot = 1)))
        // slot type: not reached, exactly reached, passed, and no slot known
        assertIs<BuildResult.Failed>(build(withPoint(0, 1_001), context(seconds = now, slot = 1_000)))
        assertIs<BuildResult.Built>(build(withPoint(0, 1_000), context(seconds = now, slot = 1_000)))
        assertIs<BuildResult.Built>(build(withPoint(0, 999), context(seconds = now, slot = 1_000)))
        assertIs<BuildResult.Failed>(build(withPoint(0, 1), context(seconds = now, slot = null)))
        // slot type ignores the chain time
        assertIs<BuildResult.Failed>(build(withPoint(0, 1_001), context(seconds = Long.MAX_VALUE / 1_000_000, slot = 1_000)))
        // another type
        assertIs<BuildResult.Failed>(build(withPoint(2, 0), context(seconds = now, slot = 1_000)))
    }

    @Test
    fun `the volatility values are updated with the chain time of the context`() {
        val f = bs4
        val last = lastUpdate(f)
        val outputs =
            listOf(0L, 100L, 1_000L).map { offset ->
                val pool = built(read(f), context(seconds = last + offset))
                pool.quote(pool.tokenA, BigInteger.valueOf(100_000_000_000L))
            }
        assertEquals(3, outputs.toSet().size)
        // the same chain time always gives the same quote
        val a = built(read(f), context(seconds = last + 100))
        val b = built(read(f), context(seconds = last + 100))
        assertEquals(quoteAtoB(a, 100_000_000_000L), quoteAtoB(b, 100_000_000_000L))
    }
}
