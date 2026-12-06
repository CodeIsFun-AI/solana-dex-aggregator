package dexagg.solana.indexer.qa104

import dexagg.solana.dex.keys.ProgramIds
import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.pool.DexAdapter
import dexagg.solana.dex.pool.PoolKeys
import dexagg.solana.dex.pool.PriceFraction
import dexagg.solana.dex.raydium.amm.RaydiumAmmAdapter
import dexagg.solana.dex.raydium.clmm.RaydiumClmmAdapter
import dexagg.solana.dex.raydium.cpmm.RaydiumCpmmAdapter
import dexagg.solana.indexer.balance.BalanceReader
import dexagg.solana.indexer.balance.TokenData
import dexagg.solana.indexer.price.MintDecimals
import dexagg.solana.indexer.price.PriceRoundListener
import dexagg.solana.indexer.price.PriceRoundSummary
import dexagg.solana.indexer.price.PriceRunner
import dexagg.solana.indexer.read.ReadQueue
import dexagg.solana.indexer.registry.PoolRegistry
import dexagg.solana.indexer.registry.RegistryPool
import dexagg.solana.indexer.store.AmountUpdate
import dexagg.solana.indexer.store.IndexStore
import dexagg.solana.indexer.store.InMemoryIndexStore
import dexagg.solana.indexer.store.Saver
import dexagg.solana.rpc.Account
import dexagg.solana.rpc.DataSlice
import dexagg.solana.rpc.MultipleAccountsResult
import dexagg.solana.rpc.RpcProviderKind
import dexagg.solana.rpc.SolanaRpc
import dexagg.solana.rpc.SolanaRpcClient
import dexagg.testsupport.fakerpc.FakeAccount
import dexagg.testsupport.fakerpc.FakeRpcServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.math.BigInteger
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Random
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import dexagg.solana.dex.keys.Network

/**
 * QA acceptance tests of SOLANADEXA-104: a liquidity check is kept and the due checks are sent together every 5 s
 * (architecture.md 7.3, 7.5, 7.9). Scenario IDs Q-104-n are the first word of each test name.
 *
 * Everything goes through the reader's contract: `runFirstPass`, `onPoolChanged`, `onNewPools`, `stop`, the
 * registry, the price runner, the read queue and the RPC fake server. The tests drive the 5 s send by moving the
 * clock by 5 s and calling the send, as the sweep tests drive the sweep; no test sleeps.
 */
class Qa104LiquidityChecksTest {
    private val now = Instant.parse("2026-11-17T10:00:00Z")
    private val clock = MovedClock(now)
    private val adapters: List<DexAdapter> = listOf(RaydiumAmmAdapter(Network.MAINNET), RaydiumCpmmAdapter(Network.MAINNET), RaydiumClmmAdapter(Network.MAINNET))

    private lateinit var server: FakeRpcServer
    private lateinit var client: SolanaRpcClient
    private lateinit var recording: RecordingRpc
    private lateinit var store: InMemoryIndexStore
    private lateinit var recordingStore: RecordingStore
    private lateinit var registry: PoolRegistry
    private lateinit var saver: Saver
    private lateinit var tokenData: TokenData

    private lateinit var queue: ReadQueue
    private lateinit var runner: PriceRunner
    private var reader: BalanceReader? = null

    private var next = 1L
    private val accounts = HashMap<Pubkey, FakeAccount>()

    @BeforeEach
    fun setUp() {
        server = FakeRpcServer.start()
        client = SolanaRpcClient("fake", server.url, Duration.ofSeconds(30))
        recording = RecordingRpc(client)
        store = InMemoryIndexStore()
        recordingStore = RecordingStore(store)
        registry = PoolRegistry()
        saver = Saver(registry, recordingStore, clock)
        tokenData = TokenData(saver, clock)
    }

    @AfterEach
    fun tearDown() {
        reader?.stop()
        if (::queue.isInitialized) queue.stop()
        if (::runner.isInitialized) runner.stop()
        if (::saver.isInitialized) saver.stop()
        client.close()
        server.stop()
    }

    // ---- Reader under test ----

    private fun newReader(
        anchors: List<Pubkey>,
        limit: String = "10000",
    ): BalanceReader {
        saver = Saver(registry, recordingStore, clock)
        tokenData = TokenData(saver, clock)
        queue = ReadQueue(recording, clock)
        queue.start()
        runner =
            PriceRunner(
                registry,
                saver,
                clock,
                anchors.toSet(),
                BigDecimal(limit),
                Duration.ofSeconds(60),
                tokenData,
            )
        return BalanceReader(
            recording,
            registry,
            queue,
            runner,
            tokenData,
            saver,
            clock,
            adapters,
            anchors,
            Duration.ofHours(24),
            network = Network.MAINNET,
        ).also { reader = it }
    }

    // ---- Fixtures ----

    private fun key(): Pubkey {
        val bytes = ByteArray(Pubkey.LENGTH)
        Random(next++).nextBytes(bytes)
        return Pubkey.fromBytes(bytes)
    }

    private fun mint(decimals: Int): Pubkey {
        val mint = key()
        putMint(mint, decimals)
        return mint
    }

    private fun putMint(
        mint: Pubkey,
        decimals: Int,
    ) {
        val data = ByteArray(82)
        data[44] = decimals.toByte()
        data[45] = 1
        server.putAccount(FakeAccount(mint.toBase58(), ProgramIds.SPL_TOKEN.toBase58(), 1, false, data))
    }

    private fun putVault(
        vault: Pubkey,
        mint: Pubkey,
        owner: Pubkey,
        amount: Long,
    ) {
        val data = ByteArray(165)
        mint.toBytes().copyInto(data, 0)
        owner.toBytes().copyInto(data, 32)
        putU64(data, 64, amount)
        server.putAccount(FakeAccount(vault.toBase58(), ProgramIds.SPL_TOKEN.toBase58(), 1, false, data))
    }

    private fun ammAccount(
        address: Pubkey,
        coinMint: Pubkey,
        pcMint: Pubkey,
        coinVault: Pubkey,
        pcVault: Pubkey,
    ): FakeAccount {
        // AmmInfo: status u64 at 0, coin vault at 336, pc vault at 368, coin mint at 400, pc mint at 432.
        val data = ByteArray(752)
        data[0] = 6 // SwapOnly
        coinVault.toBytes().copyInto(data, 336)
        pcVault.toBytes().copyInto(data, 368)
        coinMint.toBytes().copyInto(data, 400)
        pcMint.toBytes().copyInto(data, 432)
        return FakeAccount(address.toBase58(), RaydiumAmmAdapter(Network.MAINNET).programId.toBase58(), 1, false, data)
    }

    private fun putU64(
        data: ByteArray,
        offset: Int,
        value: Long,
    ) {
        for (i in 0 until 8) data[offset + i] = (value ushr (8 * i)).toByte()
    }

    /** One test pool, with its vault addresses. */
    private class TestPool(
        val address: Pubkey,
        val mintA: Pubkey,
        val mintB: Pubkey,
        val vaultA: Pubkey,
        val vaultB: Pubkey,
    )

    /** A Raydium AMM v4 pool of the two mints, with both vaults on the fake server. */
    private fun ammPool(
        mintA: Pubkey,
        mintB: Pubkey,
        amountA: Long,
        amountB: Long,
    ): TestPool {
        val address = key()
        val vaultA = key()
        val vaultB = key()
        val account = ammAccount(address, mintA, mintB, vaultA, vaultB)
        server.putAccount(account)
        accounts[address] = account
        putVault(vaultA, mintA, AMM_AUTHORITY, amountA)
        putVault(vaultB, mintB, AMM_AUTHORITY, amountB)
        registry.add(PoolKeys(address, RaydiumAmmAdapter(Network.MAINNET).dexName, mintA, mintB, vaultA, vaultB))
        return TestPool(address, mintA, mintB, vaultA, vaultB)
    }

    /** A pool in the registry only: no account and no vault on the fake server, for the price book scenarios. */
    private fun pricePool(
        target: PoolRegistry,
        mintA: Pubkey,
        mintB: Pubkey,
        amountA: BigInteger?,
        amountB: BigInteger?,
        spot: PriceFraction? = null,
    ): Pubkey {
        val address = key()
        target.add(PoolKeys(address, RaydiumAmmAdapter(Network.MAINNET).dexName, mintA, mintB, key(), key()))
        target.setAmounts(address, amountA, amountB, now)
        if (spot != null) target.setSpotPrice(address, spot)
        return address
    }

    private fun units(
        whole: Long,
        decimals: Int,
    ): BigInteger = BigInteger.valueOf(whole).multiply(BigInteger.TEN.pow(decimals))

    // ---- Reading helpers ----

    private fun requestedAddresses(): List<String> = recording.multipleAccounts.flatten()

    private fun countRequested(address: Pubkey): Int = requestedAddresses().count { it == address.toBase58() }

    private fun accountOf(address: Pubkey): Account {
        val fake = checkNotNull(accounts[address]) { "The account of $address is not known." }
        return Account(fake.owner, fake.lamports, fake.executable, fake.data)
    }

    private fun waitFor(
        what: String,
        condition: () -> Boolean,
    ) {
        val limit = System.nanoTime() + Duration.ofSeconds(20).toNanos()
        while (!condition()) {
            check(System.nanoTime() < limit) { "Waited too long for: $what" }
            Thread.sleep(2)
        }
    }

    /** One 5 s send of the due checks, as the reader's own thread does it. */
    private fun sendAfterFiveSeconds(target: BalanceReader): Int {
        clock.moveBy(Duration.ofSeconds(5))
        return target.sendChecks()
    }

    // ---- Scenarios ----

    // Q-104-1: SOLANADEXA-11 AC 4 — a check kept for a change at t = 30 s is made between t = 60 s and t = 65 s,
    // and the next price round adds the pool to the indexed set.
    @Test
    fun `Q-104-1 F-11 AC 4 a kept check of a stream change is made at 60 s and the next price round indexes the pool`() {
        val usdc = mint(6)
        putMint(BalanceReader.WRAPPED_SOL, 9)
        // The deepest pool to USDC sets the wrapped SOL price at 100 USD.
        ammPool(usdc, BalanceReader.WRAPPED_SOL, 20_000_000_000L, 200_000_000_000L)
        // 5,000 USDC + 50 SOL * 100 USD = exactly 10,000 USD: at the limit, so not above it.
        val pool = ammPool(usdc, BalanceReader.WRAPPED_SOL, 5_000_000_000L, 50_000_000_000L)

        val target = newReader(listOf(usdc))
        target.runFirstPass()
        assertFalse(registry.get(pool.address)!!.indexed, "the pool starts at the limit")

        // A check at t = 0 s.
        putVault(pool.vaultA, usdc, AMM_AUTHORITY, 4_000_000_000L)
        target.onPoolChanged(pool.address, accountOf(pool.address))
        assertEquals(1, target.sendChecks(), "the check at t = 0 s is due")
        waitFor("the check at t = 0 s is applied") {
            registry.get(pool.address)!!.amountA == BigInteger.valueOf(4_000_000_000L)
        }
        recording.multipleAccounts.clear()

        // At t = 30 s the USDC vault is raised above the limit and the pool account changes on the stream.
        clock.moveBy(Duration.ofSeconds(30))
        putVault(pool.vaultA, usdc, AMM_AUTHORITY, 50_000_000_000L)
        target.onPoolChanged(pool.address, accountOf(pool.address))

        // No read goes out before t = 60 s.
        while (clock.instant().isBefore(now.plusSeconds(55))) {
            clock.moveBy(Duration.ofSeconds(5))
            assertEquals(0, target.sendChecks(), "no check before the 60 s end")
        }
        assertEquals(now.plusSeconds(55), clock.instant())
        assertEquals(0, recording.multipleAccounts.size, "no check read went out before the 60 s end")

        // The kept check goes out at t = 60 s: between t = 60 s and t = 65 s.
        assertEquals(1, sendAfterFiveSeconds(target), "the kept check is sent at t = 60 s")
        waitFor("the kept check is made at t = 60 s") {
            registry.get(pool.address)!!.amountA == BigInteger.valueOf(50_000_000_000L)
        }
        waitFor("exactly one vault read for the kept check") { countRequested(pool.vaultA) == 1 }

        runner.runOnce()
        assertTrue(registry.get(pool.address)!!.indexed, "the next price round adds the pool to the indexed set")
    }

    // Q-104-2: technical — changes at t = 10 s and t = 30 s give no read before t = 60 s, exactly one between
    // t = 60 s and t = 65 s, and none later without a new change.
    @Test
    fun `Q-104-2 changes at 10 s and 30 s give no read before 60 s and exactly one in 60 to 65 s`() {
        val usdc = mint(6)
        putMint(BalanceReader.WRAPPED_SOL, 9)
        val pool = ammPool(usdc, BalanceReader.WRAPPED_SOL, 20_000_000_000L, 200_000_000_000L)
        val target = newReader(listOf(usdc))

        // A check at t = 0 s.
        putVault(pool.vaultA, usdc, AMM_AUTHORITY, 4_000_000_000L)
        target.onPoolChanged(pool.address, accountOf(pool.address))
        assertEquals(1, target.sendChecks(), "the check at t = 0 s is due")
        waitFor("the check at t = 0 s is applied") {
            registry.get(pool.address)!!.amountA == BigInteger.valueOf(4_000_000_000L)
        }
        recording.multipleAccounts.clear()

        // A change at t = 10 s: the next send at t = 15 s gives no read.
        clock.moveBy(Duration.ofSeconds(10))
        putVault(pool.vaultA, usdc, AMM_AUTHORITY, 2_000_000_000L)
        target.onPoolChanged(pool.address, accountOf(pool.address))
        assertEquals(0, sendAfterFiveSeconds(target), "no read at t = 15 s")

        // A change at t = 30 s: the sends at t = 35 s and t = 55 s give no read.
        clock.moveBy(Duration.ofSeconds(15))
        putVault(pool.vaultA, usdc, AMM_AUTHORITY, 3_000_000_000L)
        target.onPoolChanged(pool.address, accountOf(pool.address))
        assertEquals(0, sendAfterFiveSeconds(target), "no read at t = 35 s")
        clock.moveBy(Duration.ofSeconds(20))
        assertEquals(0, target.sendChecks(), "no read at t = 55 s")
        assertEquals(0, recording.multipleAccounts.size, "no call went out before the 60 s end")

        // At t = 60 s the kept check is sent once, and the last change's amount is read.
        assertEquals(1, sendAfterFiveSeconds(target), "the kept check is sent at t = 60 s")
        waitFor("the kept check is made at t = 60 s") {
            registry.get(pool.address)!!.amountA == BigInteger.valueOf(3_000_000_000L)
        }
        waitFor("exactly one read between t = 60 s and t = 65 s") { countRequested(pool.vaultA) == 1 }

        // No new change: no read follows.
        clock.moveBy(Duration.ofSeconds(5))
        assertEquals(0, target.sendChecks(), "no read at t = 65 s without a new change")
        clock.moveBy(Duration.ofMinutes(5))
        assertEquals(0, target.sendChecks(), "no read follows without a new change")
        assertEquals(1, countRequested(pool.vaultA), "the pool was read exactly once after the first check")
    }

    // Q-104-3: technical — the first change after a quiet time gives its read within 5 s.
    @Test
    fun `Q-104-3 the first change after a quiet time gives its read within 5 s`() {
        val usdc = mint(6)
        putMint(BalanceReader.WRAPPED_SOL, 9)
        val pool = ammPool(usdc, BalanceReader.WRAPPED_SOL, 20_000_000_000L, 200_000_000_000L)
        val target = newReader(listOf(usdc))
        recording.multipleAccounts.clear()

        putVault(pool.vaultA, usdc, AMM_AUTHORITY, 21_000_000_000L)
        target.onPoolChanged(pool.address, accountOf(pool.address))
        assertEquals(0, recording.multipleAccounts.size, "nothing goes out between the 5 s sends")

        assertEquals(1, sendAfterFiveSeconds(target), "the first change is sent at the next 5 s send")
        waitFor("the read within 5 s") {
            registry.get(pool.address)!!.amountA == BigInteger.valueOf(21_000_000_000L)
        }
        assertEquals(1, countRequested(pool.vaultA), "the change gave exactly one vault read")
    }

    // Q-104-4: technical — changes of 30 pools within 5 s give one getMultipleAccounts call, not 30.
    @Test
    fun `Q-104-4 changes of 30 pools within 5 s give one getMultipleAccounts call`() {
        val usdc = mint(6)
        putMint(BalanceReader.WRAPPED_SOL, 9)
        val pools = (1..30).map { ammPool(usdc, BalanceReader.WRAPPED_SOL, 20_000_000_000L, 200_000_000_000L) }
        val target = newReader(listOf(usdc))
        recording.multipleAccounts.clear()

        for (pool in pools) target.onPoolChanged(pool.address, accountOf(pool.address))
        assertEquals(30, sendAfterFiveSeconds(target), "all 30 checks are due")

        val vaults = pools.flatMap { listOf(it.vaultA.toBase58(), it.vaultB.toBase58()) }.toSet()
        waitFor("the checks went out together") {
            recording.multipleAccounts.flatten().toSet().containsAll(vaults)
        }
        assertEquals(1, recording.multipleAccounts.size, "one call for the 30 pools, not 30")
        assertEquals(60, recording.multipleAccounts.single().size, "the call holds the priced vaults of all 30 pools")
    }

    // Q-104-5: technical — a pool gets at most one check per 60 s, however many changes come.
    @Test
    fun `Q-104-5 a pool gets at most one liquidity check per 60 s however many changes come`() {
        val usdc = mint(6)
        putMint(BalanceReader.WRAPPED_SOL, 9)
        val pool = ammPool(usdc, BalanceReader.WRAPPED_SOL, 20_000_000_000L, 200_000_000_000L)
        val target = newReader(listOf(usdc))

        // t = 0 s: one change, one check.
        putVault(pool.vaultA, usdc, AMM_AUTHORITY, 21_000_000_000L)
        repeat(5) { target.onPoolChanged(pool.address, accountOf(pool.address)) }
        target.onNewPools(listOf(PoolKeys(pool.address, RaydiumAmmAdapter(Network.MAINNET).dexName, pool.mintA, pool.mintB, pool.vaultA, pool.vaultB)))
        assertEquals(1, target.sendChecks(), "the first check is due")
        waitFor("the first check reads the raised amount") {
            registry.get(pool.address)!!.amountA == BigInteger.valueOf(21_000_000_000L)
        }
        assertEquals(1, countRequested(pool.vaultA), "one check at t = 0 s")

        // More changes inside the 60 s gap, with a send every 5 s, give no read.
        for (second in 5..55 step 5) {
            clock.moveBy(Duration.ofSeconds(5))
            if (second <= 50) target.onPoolChanged(pool.address, accountOf(pool.address))
            assertEquals(0, target.sendChecks(), "no check before the 60 s end (t = ${second}s)")
        }
        assertEquals(1, countRequested(pool.vaultA), "the kept checks are not sent before the gap ends")

        // t = 60 s: the kept check goes out once. A new amount waits on the fake server before the send, and the
        // test waits for it in the registry: a call in the request log is not the end of a read (technical
        // standards 8), so only its answer shows that the t = 60 s check ended. Only then may the vault change.
        putVault(pool.vaultA, usdc, AMM_AUTHORITY, 22_000_000_000L)
        assertEquals(1, sendAfterFiveSeconds(target), "the kept check is sent at t = 60 s")
        waitFor("the answer of the kept check at t = 60 s is applied") {
            registry.get(pool.address)!!.amountA == BigInteger.valueOf(22_000_000_000L)
        }
        assertEquals(2, countRequested(pool.vaultA), "the kept check reads the vault once")

        // A change 1 s after the check is kept; the sends up to t = 70 s give no read.
        clock.moveBy(Duration.ofSeconds(1))
        putVault(pool.vaultA, usdc, AMM_AUTHORITY, 23_000_000_000L)
        target.onPoolChanged(pool.address, accountOf(pool.address))
        for (tick in 1..2) {
            clock.moveBy(Duration.ofSeconds(5))
            assertEquals(0, target.sendChecks(), "no second check within the next 60 s (send $tick)")
        }
        assertEquals(2, countRequested(pool.vaultA), "no second check within the next 60 s")

        // t = 120 s: the kept check is made once.
        clock.moveBy(Duration.ofSeconds(49))
        assertEquals(now.plusSeconds(120), clock.instant())
        assertEquals(1, target.sendChecks(), "the kept check is sent when the 60 s end comes")
        // Wait for the answer in the registry, not only for the call: the amount is put after the call is logged,
        // on the read queue's own thread (technical standards 8).
        waitFor("the kept check reads the vault's current amount") {
            registry.get(pool.address)!!.amountA == BigInteger.valueOf(23_000_000_000L)
        }
        assertEquals(
            BigInteger.valueOf(23_000_000_000L),
            registry.get(pool.address)!!.amountA,
            "the kept check reads the vault's current amount",
        )
        assertEquals(3, countRequested(pool.vaultA), "one check per 60 s, whatever changes came")
    }

    // Q-104-6: technical — a pool with a spot price is no source candidate; a pool without one, whose other-token
    // vault is worth at least 1,000 USD, still is.
    @Test
    fun `Q-104-6 only a pool with no spot price yet is a source candidate of a price round`() {
        val usdc = key()
        val withSpot = key()
        val withoutSpot = key()
        val priceRegistry = PoolRegistry()
        // A pool with a spot price and a 5,000 USD USDC vault: it prices its token now and needs no read.
        val hasSpot =
            pricePool(
                priceRegistry,
                usdc,
                withSpot,
                units(5_000, 6),
                units(5_000, 6),
                PriceFraction(units(5_000, 6), units(5_000, 6)),
            )
        // A pool with no spot price yet and a 5,000 USD USDC vault: its pool account must be read.
        val noSpot = pricePool(priceRegistry, usdc, withoutSpot, units(5_000, 6), units(5_000, 6))

        val summaries = CopyOnWriteArrayList<PriceRoundSummary>()
        val priceSaver = Saver(priceRegistry, InMemoryIndexStore(), clock)
        val priceRunner =
            PriceRunner(
                priceRegistry,
                priceSaver,
                clock,
                setOf(usdc),
                BigDecimal(10_000),
                Duration.ofSeconds(60),
                MintDecimals { 6 },
            )
        priceRunner.setRoundListener(PriceRoundListener { summaries += it })
        try {
            priceRunner.runOnce()
            val summary = summaries.single()
            assertTrue(withSpot in summary.pricedTokens, "the pool with a spot price priced its token in this round")
            assertFalse(withoutSpot in summary.pricedTokens, "the pool without a spot price cannot price its token yet")
            assertFalse(hasSpot in summary.sourceCandidates, "a pool with a spot price is no source candidate")
            assertTrue(noSpot in summary.sourceCandidates, "a pool without a spot price is a source candidate")
        } finally {
            priceRunner.close()
            priceSaver.close()
        }
    }

    // Q-104-7: technical — the 1,000 USD limit of a source candidate: at the limit it is a candidate, below it not.
    @Test
    fun `Q-104-7 a source candidate at exactly 1000 USD is named and one below is not`() {
        val usdc = key()
        val priceRegistry = PoolRegistry()
        // Exactly 1,000.000000 USD in the other-token (USDC) vault: "at least 1,000 USD".
        val atLimit = pricePool(priceRegistry, usdc, key(), units(1_000, 6), units(1, 6))
        // One smallest unit below 1,000 USD.
        val below = pricePool(priceRegistry, usdc, key(), units(1_000, 6) - BigInteger.ONE, units(1, 6))

        val summaries = CopyOnWriteArrayList<PriceRoundSummary>()
        val priceSaver = Saver(priceRegistry, InMemoryIndexStore(), clock)
        val priceRunner =
            PriceRunner(
                priceRegistry,
                priceSaver,
                clock,
                setOf(usdc),
                BigDecimal(10_000),
                Duration.ofSeconds(60),
                MintDecimals { 6 },
            )
        priceRunner.setRoundListener(PriceRoundListener { summaries += it })
        try {
            priceRunner.runOnce()
            val candidates = summaries.single().sourceCandidates.toSet()
            assertTrue(atLimit in candidates, "a source candidate worth exactly the limit is named")
            assertFalse(below in candidates, "a source candidate below the limit is not named")
        } finally {
            priceRunner.close()
            priceSaver.close()
        }
    }

    // Q-104-8: architecture.md 7.5 — the spot price of a price source is updated at once from the stream's pool
    // account; it does not wait for the liquidity check.
    @Test
    fun `Q-104-8 the spot price of a price source is updated at once without waiting for the check`() {
        val usdc = mint(6)
        putMint(BalanceReader.WRAPPED_SOL, 9)
        val pool = ammPool(usdc, BalanceReader.WRAPPED_SOL, 20_000_000_000L, 200_000_000_000L)
        val target = newReader(listOf(usdc))
        // The pool is a price source with an old, sentinel spot price.
        val sentinel = PriceFraction(BigInteger.ONE, BigInteger.ONE)
        registry.setSpotPrice(pool.address, sentinel)
        registry.setAmounts(
            pool.address,
            units(20_000, 6),
            units(200, 9),
            now,
        )
        recording.multipleAccounts.clear()

        // The stream's pool account comes, and the reader must set the spot price now.
        target.onPoolChanged(pool.address, accountOf(pool.address))

        val spot = registry.get(pool.address)!!.spotPrice
        assertNotNull(spot, "the price source keeps a spot price")
        assertFalse(sentinel == spot, "the spot price is updated at once from the stream's pool account")
        assertEquals(0, recording.multipleAccounts.size, "the spot price needs no vault read; the check waits")
    }

    // Q-104-9: architecture.md 7.5, 7.6 — the due checks go out in calls of at most 100 addresses.
    @Test
    fun `Q-104-9 the due checks go out in calls of at most 100 addresses`() {
        val usdc = mint(6)
        putMint(BalanceReader.WRAPPED_SOL, 9)
        // Every pool has one priced vault (USDC) and one vault of an unpriced token, so there is one address a pool.
        val unpricedMint = mint(6)
        val pools = (1..101).map { ammPool(usdc, unpricedMint, 20_000_000_000L, 200_000_000_000L) }
        val target = newReader(listOf(usdc))
        recording.multipleAccounts.clear()

        for (pool in pools) target.onPoolChanged(pool.address, accountOf(pool.address))
        assertEquals(101, sendAfterFiveSeconds(target), "all 101 checks are due")

        val vaults = pools.map { it.vaultA.toBase58() }.toSet()
        waitFor("all 101 priced vaults were read") {
            recording.multipleAccounts.flatten().toSet().containsAll(vaults)
        }
        assertEquals(2, recording.multipleAccounts.size, "101 addresses go out in two calls")
        assertTrue(
            recording.multipleAccounts.all { it.size <= 100 },
            "no call holds more than 100 addresses: ${recording.multipleAccounts.map { it.size }}",
        )
        assertEquals(
            listOf(100, 1),
            recording.multipleAccounts.map { it.size },
            "the first call is full and the last holds the rest",
        )
        // The reader notes the saver only after it has put every amount of an answer (architecture.md 7.6). A check
        // that a value was not put must first see the end of the step (technical standards 8), so wait until the
        // saver writes the note of the first pool: its answer would have put every amount by then, also amount B.
        waitFor("the end of the first pool's check") {
            saver.flush()
            pools.first().address in recordingStore.savedAmounts
        }
        assertFalse(countRequested(pools.first().vaultB) > 0, "the unpriced token's vault is never read")
        assertNull(registry.get(pools.first().address)!!.amountB, "the unpriced token's amount stays unknown")
    }

    // ---- Helpers of the scenarios ----

    /** A clock the test moves by hand (technical standards 8: no wall clock, no fixed sleep). */
    private class MovedClock(
        @Volatile private var time: Instant,
    ) : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId?): Clock = this

        override fun instant(): Instant = time

        fun moveBy(duration: Duration) {
            time = time.plus(duration)
        }
    }

    /** An RPC that remembers every account read the reader asked for. */
    private class RecordingRpc(
        private val inner: SolanaRpc,
    ) : SolanaRpc by inner {
        val multipleAccounts = CopyOnWriteArrayList<List<String>>()

        override fun getMultipleAccounts(
            addresses: List<String>,
            dataSlice: DataSlice?,
        ): MultipleAccountsResult {
            multipleAccounts.add(addresses.toList())
            return inner.getMultipleAccounts(addresses, dataSlice)
        }
    }

    /**
     * A store that remembers every pool whose amounts the saver wrote. The balance reader notes the saver only after
     * it has put every amount of an answer, so a written note of a pool marks the end of that answer (7.6).
     */
    private class RecordingStore(
        private val inner: IndexStore,
    ) : IndexStore by inner {
        val savedAmounts = CopyOnWriteArrayList<Pubkey>()

        override fun saveAmounts(updates: Collection<AmountUpdate>) {
            updates.forEach { savedAmounts.add(it.address) }
            inner.saveAmounts(updates)
        }
    }

    private companion object {
        val AMM_AUTHORITY: Pubkey = Pubkey.fromBase58("5Q544fKrFoe6tsEbD7S8EmxGTJYAKtTVhAW5Q5pge4j1")
    }
}
