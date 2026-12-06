package dexagg.solana.dex.meteora.dlmm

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

class MeteoraDlmmSwapTest {
    private val adapter = MeteoraDlmmAdapter(Network.MAINNET)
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

    /** A real mainnet pair whose `collect_fee_mode` is 1 ("only Y"), with its extension and live bin arrays. */
    private val onlyY =
        Fixture(
            "fee-mode-1-bs30",
            "8uwFMFCUDi61rgT1e6bUuDEfaUcN6roSoL7qHkp2NtHk",
            listOf(-14L, -13L, -12L, -11L, -15L, -16L, -17L),
            true,
        )
    private val fixtures = listOf(bs10, bs4, bs2)
    private val allFixtures = fixtures + onlyY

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
        val extension = DlmmBinArrays.bitmapExtensionAddress(static.address, owner)
        accounts[extension] = if (f.hasExtension) account("${f.name}-extension") else null
        for (index in f.arrayIndexes) accounts[DlmmBinArrays.binArrayAddress(static.address, index, owner)] = account(arrayFile(f, index))
        return Read(static, poolAccount, accounts)
    }

    private fun lastUpdate(f: Fixture): Long = DlmmDecoder.pair(account("${f.name}-pair"), owner)!!.variableParameters.lastUpdateTimestamp

    private fun context(
        mintDataB: MintData = noFee,
        seconds: Long = 1_793_662_300L,
        slot: Long? = 464_681_250L,
        mintDataA: MintData = noFee,
    ) = Instant.ofEpochSecond(seconds).let { BuildContext(5, it, it, mintDataA, mintDataB, slot) }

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

    /** The saved pair behind a vector's pool label: the chosen label, or a saved pair with byte 35 or 36 changed. */
    private fun fixtureFor(pool: String): Fixture =
        when {
            pool == onlyY.name -> onlyY
            pool.startsWith(bs10.name) -> bs10
            pool.startsWith(bs4.name) -> bs4
            pool.startsWith(bs2.name) -> bs2
            else -> error("No saved pair for the vector pool $pool.")
        }

    /**
     * The pair account of a vector: the saved one, the saved bs10 pair with byte 35 changed to 1 (liquidity mining),
     * or a saved pair with byte 36 changed to 1 (fee mode 1).
     */
    private fun pairAccountFor(vector: Vector): SolanaAccount {
        val f = fixtureFor(vector.pool)
        return when {
            vector.pool.endsWith(LIQUIDITY_MINING_SUFFIX) -> {
                changed(f) { it[DlmmLayout.PAIR_FUNCTION_TYPE] = FUNCTION_TYPE_LIQUIDITY_MINING.toByte() }
            }

            vector.pool.endsWith(FEE_MODE_ONLY_Y_SUFFIX) -> {
                changed(f) { it[DlmmLayout.PAIR_COLLECT_FEE_MODE] = COLLECT_FEE_MODE_ONLY_Y.toByte() }
            }

            else -> {
                account("${f.name}-pair")
            }
        }
    }

    @Test
    fun `F-13 AC 1 and AC 9 every vector gives exactly the expected output or not enough liquidity`() {
        val vectors = vectors()
        assertTrue(vectors.size >= 10)
        assertTrue(vectors.any { it.aToB } && vectors.any { !it.aToB })
        for (v in vectors) {
            val f = fixtureFor(v.pool)
            val pool = built(read(f, pairAccountFor(v)), context(seconds = v.timestamp))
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
        // the real fee mode 1 pair: both directions, three chain times, crossing bins, and the not enough case
        val onlyYVectors = vectors.filter { it.pool == onlyY.name }
        assertTrue(onlyYVectors.size >= 10)
        assertTrue(onlyYVectors.any { it.aToB } && onlyYVectors.any { !it.aToB })
        assertTrue(onlyYVectors.any { it.expected == "NOT_ENOUGH" })
        assertEquals(3, onlyYVectors.map { it.timestamp }.toSet().size)
        assertTrue(onlyYVectors.count { it.binsCrossed >= 2 } >= 2)
        // the three saved pairs with byte 36 set to 1 also have vectors in both directions
        for (f in fixtures) {
            val own = vectors.filter { it.pool == "${f.name}$FEE_MODE_ONLY_Y_SUFFIX" }
            assertTrue(own.any { it.aToB } && own.any { !it.aToB }, f.name)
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

    // ---- pair kinds and limit order liquidity ----

    private companion object {
        const val LIQUIDITY_MINING_SUFFIX = "-liquidity-mining"
        const val FEE_MODE_ONLY_Y_SUFFIX = "-fee-mode-1"
        const val FUNCTION_TYPE_LIQUIDITY_MINING = 1
        const val FUNCTION_TYPE_LIMIT_ORDER = 2
        const val COLLECT_FEE_MODE_ONLY_Y = 1

        /** The active bin of the bs10 pair: bin -2391 is bin 59 of bin array -35. */
        const val ACTIVE_BIN_OFFSET = 59
        const val ACTIVE_ARRAY_INDEX = -35L
    }

    private fun zeroU64(
        data: ByteArray,
        offset: Int,
    ) {
        for (i in 0 until 8) data[offset + i] = 0
    }

    private fun putU64(
        data: ByteArray,
        offset: Int,
        value: Long,
    ) {
        for (i in 0 until 8) data[offset + i] = (value shr (8 * i)).toByte()
    }

    /**
     * The bs10 read with every bin's market making amount and order state set to zero, then one bin (the active one)
     * with [open] of order liquidity on the side that [askSide] names: an open order, or, with [processed], the
     * remaining amount of processed orders. With [pairFunctionType] or [collectFeeMode] the pair account gets that
     * byte; otherwise it is the saved pair.
     */
    private fun orderOnlyRead(
        askSide: Int,
        open: Long = 1_000_000_000L,
        pairFunctionType: Int? = null,
        collectFeeMode: Int? = null,
        processed: Boolean = false,
    ): Read {
        val poolAccount =
            if (pairFunctionType == null && collectFeeMode == null) {
                account("${bs10.name}-pair")
            } else {
                changed(bs10) {
                    if (pairFunctionType != null) it[DlmmLayout.PAIR_FUNCTION_TYPE] = pairFunctionType.toByte()
                    if (collectFeeMode != null) it[DlmmLayout.PAIR_COLLECT_FEE_MODE] = collectFeeMode.toByte()
                }
            }
        val read = read(bs10, poolAccount)
        for (account in read.accounts.values) {
            if (account == null || account.data.size != DlmmLayout.BIN_ARRAY_SIZE) continue
            for (i in 0 until DlmmLayout.BINS_PER_ARRAY) {
                val base = DlmmLayout.ARRAY_BINS + i * DlmmLayout.BIN_SIZE
                zeroU64(account.data, base + DlmmLayout.BIN_AMOUNT_X)
                zeroU64(account.data, base + DlmmLayout.BIN_AMOUNT_Y)
                zeroU64(account.data, base + DlmmLayout.BIN_OPEN_ORDER_AMOUNT)
                zeroU64(account.data, base + DlmmLayout.BIN_PROCESSED_ORDER_REMAINING_AMOUNT)
                account.data[base + DlmmLayout.BIN_LIMIT_ORDER_ASK_SIDE] = 0
            }
        }
        val active = read.accounts.getValue(DlmmBinArrays.binArrayAddress(read.static.address, ACTIVE_ARRAY_INDEX, owner))!!
        val base = DlmmLayout.ARRAY_BINS + ACTIVE_BIN_OFFSET * DlmmLayout.BIN_SIZE
        val field = if (processed) DlmmLayout.BIN_PROCESSED_ORDER_REMAINING_AMOUNT else DlmmLayout.BIN_OPEN_ORDER_AMOUNT
        putU64(active.data, base + field, open)
        active.data[base + DlmmLayout.BIN_LIMIT_ORDER_ASK_SIDE] = askSide.toByte()
        return read
    }

    @Test
    fun `F-13 AC 1 a bin whose only liquidity is orders is used, on its side only`() {
        val bidOrders = built(orderOnlyRead(askSide = 0)) // orders selling Y, they count for X to Y
        val aToB = assertIs<QuoteResult.Filled>(quoteAtoB(bidOrders, 2_000_000_000L))
        assertTrue(aToB.amountOut.signum() > 0)
        // the same orders on the ask side sell X, so they do not count for X to Y
        assertEquals(QuoteResult.NotEnoughLiquidity, quoteAtoB(built(orderOnlyRead(askSide = 1)), 2_000_000_000L))
        // and the reverse: ask orders count for Y to X, bid orders do not (a small amount fits in the one bin)
        val reverseIn = BigInteger.valueOf(50_000_000L)
        val askOrders = built(orderOnlyRead(askSide = 1))
        val bToA = assertIs<QuoteResult.Filled>(askOrders.quote(askOrders.tokenB, reverseIn))
        assertTrue(bToA.amountOut.signum() > 0)
        val bid = built(orderOnlyRead(askSide = 0))
        assertEquals(QuoteResult.NotEnoughLiquidity, bid.quote(bid.tokenB, reverseIn))
    }

    @Test
    fun `F-13 AC 1 fee mode 1 X to Y takes the fee from the output of processed orders`() {
        val pool = built(orderOnlyRead(askSide = 0, collectFeeMode = COLLECT_FEE_MODE_ONLY_Y, processed = true))
        val filled = assertIs<QuoteResult.Filled>(quoteAtoB(pool, 2_000_000_000L))
        // The expected output of `swapQuote` of @meteora-ag/dlmm 1.9.14 on the same accounts at chain time 1,793,662,300.
        assertEquals(BigInteger("183111573"), filled.amountOut)
        // The same bin with fee mode 0 (fee from the input) gives another output.
        val inputFee = assertIs<QuoteResult.Filled>(quoteAtoB(built(orderOnlyRead(askSide = 0, processed = true)), 2_000_000_000L))
        assertTrue(inputFee.amountOut != filled.amountOut)
    }

    @Test
    fun `fee mode 1 takes the fee from the output only when X is swapped for Y`() {
        val amount = BigInteger.valueOf(1_000_000_000L)
        val mode0 = built(read(bs10))
        val mode1 = built(read(bs10, changed(bs10) { it[DlmmLayout.PAIR_COLLECT_FEE_MODE] = COLLECT_FEE_MODE_ONLY_Y.toByte() }))
        val a0 = assertIs<QuoteResult.Filled>(mode0.quote(mode0.tokenA, amount)).amountOut
        val a1 = assertIs<QuoteResult.Filled>(mode1.quote(mode1.tokenA, amount)).amountOut
        assertTrue(a0 != a1, "X to Y takes the fee from the output, so the output changes")
        // Y to X takes the fee from the input in both modes, so the output is exactly the same.
        val b0 = assertIs<QuoteResult.Filled>(mode0.quote(mode0.tokenB, amount)).amountOut
        val b1 = assertIs<QuoteResult.Filled>(mode1.quote(mode1.tokenB, amount)).amountOut
        assertEquals(b0, b1)
    }

    @Test
    fun `F-13 AC 8 with fee mode 1 the output transfer fee comes after the DEX fee`() {
        val fee = TransferFee(BigInteger.ZERO, BigInteger.valueOf(1_000_000_000_000_000L), 100) // 1 %
        val mintA = MintData(6, TransferFeeConfig(fee, fee), null)
        // Y to X: the output is token X (mint A), and the pair has fee mode 1.
        val v =
            vectors().first {
                it.pool == onlyY.name && !it.aToB && it.expected != "NOT_ENOUGH" && BigInteger(it.expected).signum() > 0
            }
        val plain = built(read(onlyY), context(seconds = v.timestamp))
        val withFee = built(read(onlyY), context(seconds = v.timestamp, mintDataA = mintA))
        val gross = BigInteger(v.expected)
        val expectedFee = (gross + BigInteger.valueOf(99)) / BigInteger.valueOf(100)
        assertEquals(QuoteResult.Filled(gross), plain.quote(plain.tokenB, v.amountIn))
        assertEquals(QuoteResult.Filled(gross - expectedFee), withFee.quote(withFee.tokenB, v.amountIn))
    }

    @Test
    fun `a liquidity mining pair ignores non-zero bin bytes 112 to 143`() {
        fun zeroOrders(read: Read): Read {
            for (account in read.accounts.values) {
                if (account == null || account.data.size != DlmmLayout.BIN_ARRAY_SIZE) continue
                for (i in 0 until DlmmLayout.BINS_PER_ARRAY) {
                    val base = DlmmLayout.ARRAY_BINS + i * DlmmLayout.BIN_SIZE
                    zeroU64(account.data, base + DlmmLayout.BIN_OPEN_ORDER_AMOUNT)
                    zeroU64(account.data, base + DlmmLayout.BIN_PROCESSED_ORDER_REMAINING_AMOUNT)
                    account.data[base + DlmmLayout.BIN_LIMIT_ORDER_ASK_SIDE] = 0
                }
            }
            return read
        }

        val lmPair = changed(bs10) { it[DlmmLayout.PAIR_FUNCTION_TYPE] = FUNCTION_TYPE_LIQUIDITY_MINING.toByte() }
        val savedOrders = read(bs10, lmPair)
        val noOrders = zeroOrders(read(bs10, lmPair))

        // the saved bs10 bins do carry non-zero order bytes: the two builds differ only in those bytes
        fun hasOrderBytes(read: Read): Boolean =
            read.accounts.values.any { account ->
                account != null &&
                    account.data.size == DlmmLayout.BIN_ARRAY_SIZE &&
                    (0 until DlmmLayout.BINS_PER_ARRAY).any { i ->
                        val base = DlmmLayout.ARRAY_BINS + i * DlmmLayout.BIN_SIZE
                        DlmmLayout.u64(account.data, base + DlmmLayout.BIN_OPEN_ORDER_AMOUNT).signum() > 0 ||
                            DlmmLayout.u64(account.data, base + DlmmLayout.BIN_PROCESSED_ORDER_REMAINING_AMOUNT).signum() > 0
                    }
            }
        assertTrue(hasOrderBytes(savedOrders), "the saved bs10 bins have non-zero order bytes")
        assertTrue(!hasOrderBytes(noOrders), "the copy has the order bytes cleared")
        for ((amount, aToB) in listOf(3_000_000_000_000L to true, 1_000_000_000_000L to false)) {
            val withOrders = built(savedOrders)
            val withoutOrders = built(noOrders)
            val a = if (aToB) quoteAtoB(withOrders, amount) else withOrders.quote(withOrders.tokenB, BigInteger.valueOf(amount))
            val b = if (aToB) quoteAtoB(withoutOrders, amount) else withoutOrders.quote(withoutOrders.tokenB, BigInteger.valueOf(amount))
            assertEquals(b, a, "amount $amount aToB $aToB")
        }
    }

    @Test
    fun `the pair function type and fee mode are checked at build time`() {
        val base = read(bs10)

        fun build(
            functionType: Int = 0,
            feeMode: Int = 0,
        ) = adapter.buildPool(
            base.static,
            changed(bs10) {
                it[DlmmLayout.PAIR_FUNCTION_TYPE] = functionType.toByte()
                it[DlmmLayout.PAIR_COLLECT_FEE_MODE] = feeMode.toByte()
            },
            base.accounts,
            context(),
        )

        // 0 (undetermined, no reward -> limit order), 1 (liquidity mining), and 2 (limit order) are built
        for (functionType in 0..FUNCTION_TYPE_LIMIT_ORDER) {
            assertIs<BuildResult.Built>(build(functionType = functionType), "function_type $functionType")
        }
        val badType = assertIs<BuildResult.Failed>(build(functionType = 3))
        assertTrue("function_type" in badType.reason && "3" in badType.reason, badType.reason)
        // 0 (fee from the input) and 1 ("only Y") are built; 2 is not a known value
        for (feeMode in 0..1) {
            assertIs<BuildResult.Built>(build(feeMode = feeMode), "collect_fee_mode $feeMode")
        }
        val badMode = assertIs<BuildResult.Failed>(build(feeMode = 2))
        assertTrue("collect_fee_mode" in badMode.reason && "2" in badMode.reason, badMode.reason)
    }

    // ---- not enough liquidity and bitmap safety ----

    @Test
    fun `F-13 AC 9 an input larger than the read bin arrays can take gives NotEnoughLiquidity`() {
        for (f in allFixtures) {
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
            read.accounts[DlmmBinArrays.binArrayAddress(read.static.address, -87, owner)] = missing
            val pool = built(read)
            assertEquals(QuoteResult.NotEnoughLiquidity, quoteAtoB(pool, amount))
            // an amount that the active array can take is not changed
            assertEquals(quoteAtoB(full, 1_000_000), quoteAtoB(pool, 1_000_000))
        }
        // the array is not in the map at all
        val read = read(bs4)
        read.accounts.remove(DlmmBinArrays.binArrayAddress(read.static.address, -87, owner))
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
        read.accounts.remove(DlmmBinArrays.binArrayAddress(read.static.address, -34, owner))
        val pool = built(read)
        assertEquals(QuoteResult.NotEnoughLiquidity, pool.quote(pool.tokenB, BigInteger.valueOf(amount)))
    }

    @Test
    fun `a bin array of another pair, or at another address, is not used`() {
        val read = read(bs4)
        val amount = 5_000_000_000_000L
        read.accounts[DlmmBinArrays.binArrayAddress(read.static.address, -87, owner)] = account(arrayFile(bs4, -88))
        assertEquals(QuoteResult.NotEnoughLiquidity, quoteAtoB(built(read), amount))
        val other = read(bs4)
        val data = fixture(arrayFile(bs4, -87)).copyOf()
        data[DlmmLayout.ARRAY_PAIR] = (data[DlmmLayout.ARRAY_PAIR] + 1).toByte()
        other.accounts[DlmmBinArrays.binArrayAddress(other.static.address, -87, owner)] = SolanaAccount(owner, data)
        assertEquals(QuoteResult.NotEnoughLiquidity, quoteAtoB(built(other), amount))
    }

    @Test
    fun `an unread or invalid bitmap extension stops the swap where the pair bitmap ends, an absent one has no arrays`() {
        val pair = read(bs2)
        val extensionAddress = DlmmBinArrays.bitmapExtensionAddress(pair.static.address, owner)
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
        for (f in allFixtures) {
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
