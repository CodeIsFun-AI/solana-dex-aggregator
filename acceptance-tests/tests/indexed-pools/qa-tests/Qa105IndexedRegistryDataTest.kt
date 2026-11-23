package dexagg.solana.indexer.qa105

import dexagg.solana.dex.keys.ProgramIds
import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.pool.BuildContext
import dexagg.solana.dex.pool.BuildResult
import dexagg.solana.dex.pool.DexAdapter
import dexagg.solana.dex.pool.DexMath
import dexagg.solana.dex.pool.DexMathResult
import dexagg.solana.dex.pool.PoolDiscovery
import dexagg.solana.dex.pool.PoolKeys
import dexagg.solana.dex.pool.PoolStatic
import dexagg.solana.dex.pool.PriceFraction
import dexagg.solana.dex.pool.SolanaAccount
import dexagg.solana.dex.pool.SolanaPool
import dexagg.solana.indexer.balance.TokenData
import dexagg.solana.indexer.indexed.IndexedPoolData
import dexagg.solana.indexer.indexed.IndexedPools
import dexagg.solana.indexer.indexed.LiveSessionSource
import dexagg.solana.indexer.price.IndexedSetListener
import dexagg.solana.indexer.price.PriceRunner
import dexagg.solana.indexer.read.CLOCK_SYSVAR_ADDRESS
import dexagg.solana.indexer.read.ReadQueue
import dexagg.solana.indexer.registry.PoolRegistry
import dexagg.solana.indexer.store.InMemoryIndexStore
import dexagg.solana.indexer.store.Saver
import dexagg.solana.indexer.store.StoredPool
import dexagg.solana.rpc.Account
import dexagg.solana.rpc.DataSlice
import dexagg.solana.rpc.MultipleAccountsResult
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
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * QA acceptance tests of SOLANADEXA-105: after each refresh of an indexed pool the registry holds the amounts of its
 * priced vaults from that refresh and, for a price source, its new spot price (architecture.md 7.4, 7.6, 7.10).
 * Scenario IDs Q-105-n are the first word of each test name.
 *
 * Everything goes through the indexed pools part's own contracts: `start`, `tick`, `onChange`, `onAccountChanged`,
 * `view`, and `stop`. The pool data comes from the fake RPC server, the clock is moved by hand, and the saved data
 * goes through the [Saver] with the in-memory `IndexStore`. The DEX is a fake adapter, as the task allows.
 */
class Qa105IndexedRegistryDataTest {
    private val now = Instant.parse("2026-11-23T10:00:00Z")
    private val clock = MovedClock(now)
    private val genesisSlot = 1_000L
    private val epoch = 7L

    private lateinit var server: FakeRpcServer
    private lateinit var client: SolanaRpcClient
    private lateinit var recording: RecordingRpc
    private lateinit var store: InMemoryIndexStore
    private lateinit var registry: PoolRegistry
    private lateinit var saver: Saver
    private lateinit var tokenData: TokenData
    private lateinit var adapter: QaAdapter
    private lateinit var queue: ReadQueue
    private var priceRunner: PriceRunner? = null
    private var indexer: IndexedPools? = null

    private var next = 1L

    @BeforeEach
    fun setUp() {
        server = FakeRpcServer.start()
        server.slot = genesisSlot
        client = SolanaRpcClient("fake", server.url, Duration.ofSeconds(30))
        recording = RecordingRpc(client)
        store = InMemoryIndexStore()
        registry = PoolRegistry()
        saver = Saver(registry, store, clock)
        tokenData = TokenData(saver, clock)
        adapter = QaAdapter()
        putClock()
    }

    @AfterEach
    fun tearDown() {
        indexer?.stop()
        if (::queue.isInitialized) queue.stop()
        priceRunner?.stop()
        if (::saver.isInitialized) saver.stop()
        if (::client.isInitialized) client.close()
        if (::server.isInitialized) server.stop()
    }

    // ---- Part under test ----

    private fun newPart(
        anchors: Set<Pubkey>,
        fullReadTime: Duration = Duration.ofMinutes(20),
        liquidityLimitUsd: BigDecimal = BigDecimal("100"),
    ): IndexedPools {
        queue = ReadQueue(recording, clock)
        queue.start()
        var forward: IndexedSetListener = IndexedSetListener.NONE
        val runner =
            PriceRunner(
                registry,
                saver,
                clock,
                anchors,
                liquidityLimitUsd,
                Duration.ofSeconds(60),
                tokenData,
                IndexedSetListener { joined, left -> forward.onChange(joined, left) },
            )
        val pools =
            IndexedPools(
                registry,
                queue,
                tokenData,
                saver,
                clock,
                listOf<DexAdapter>(adapter),
                fullReadTime,
                Duration.ofHours(1),
                LiveSessionSource.NONE,
                runner,
            )
        forward = pools
        priceRunner = runner
        indexer = pools
        return pools
    }

    // ---- Scenarios ----

    // Q-105-1: SOLANADEXA-11 AC 4 — an indexed pool whose priced vault amount falls below the limit on the fake
    // server, with a stream change of its pool account, leaves the indexed set at the next price round, and the
    // price round makes no priority-3 read for it.
    @Test
    fun `Q-105-1 SOLANADEXA-11 AC 4 a pool whose priced vault falls below the limit leaves the set with no liquidity check`() {
        val usdc = putMint(6)
        val other = putMint(6)
        val pools = newPart(anchors = setOf(usdc))
        // The balance reader's read (7.5) put 200 USD, above the 100 USD limit.
        val fixture = pool(usdc, other)
        putVault(fixture.vaultA, usdc, 200_000_000)
        putVault(fixture.vaultB, other, 0)
        register(fixture, indexed = false)
        registry.setAmounts(fixture.address, BigInteger.valueOf(200_000_000), null, now)

        // The price round adds the pool to the indexed set; the part then makes its catch-up read.
        priceRunner!!.runOnce()
        assertTrue(registry.get(fixture.address)!!.indexed, "the pool starts above the limit")
        assertTrue(indexedPools().isIndexed(fixture.address), "the pool joins the indexed set")
        waitFor("the catch-up build") { dataOf(fixture.address) is IndexedPoolData.Built }
        waitForQuiet()

        // The stream gives the changed pool account to the indexed pools part only (7.3); its refresh reads the
        // lowered vault amount.
        clock.moveBy(Duration.ofSeconds(5))
        server.slot = 2_000
        putVault(fixture.vaultA, usdc, 50_000_000)
        putPoolAccount(fixture, marker = 2)
        indexedPools().onAccountChanged(fixture.address, 2_000, changedAccount(fixture, marker = 2), clock.instant())
        waitFor("the change puts the lower amount") {
            registry.get(fixture.address)?.amountA == BigInteger.valueOf(50_000_000)
        }
        waitForQuiet()

        // The next price round takes the registry amount, makes no read, and removes the pool.
        recording.calls.clear()
        priceRunner!!.runOnce()
        assertTrue(recording.calls.isEmpty(), "the price round makes no read at all")
        assertFalse(registry.get(fixture.address)!!.indexed, "the pool is no longer indexed")
        assertFalse(indexedPools().isIndexed(fixture.address), "the pool leaves the indexed set")
    }

    // Q-105-2: technical — a change refresh puts both priced vault amounts and its read time, and makes no new read.
    @Test
    fun `Q-105-2 a change puts the priced vault amounts and the read time of its refresh`() {
        val mintA = putMint(6)
        val mintB = putMint(6)
        val pools = newPart(anchors = setOf(mintA, mintB))
        val fixture = pool(mintA, mintB)
        putVault(fixture.vaultA, mintA, 500)
        putVault(fixture.vaultB, mintB, 700)
        register(fixture)
        pools.start()
        pools.tick()
        waitFor("the catch-up puts both amounts") {
            registry.get(fixture.address)?.amountA == BigInteger.valueOf(500) &&
                registry.get(fixture.address)?.amountB == BigInteger.valueOf(700)
        }
        waitForQuiet()
        recording.calls.clear()

        clock.moveBy(Duration.ofSeconds(5))
        server.slot = 2_000
        putVault(fixture.vaultA, mintA, 600)
        putVault(fixture.vaultB, mintB, 800)
        putPoolAccount(fixture, marker = 2)
        indexedPools().onAccountChanged(fixture.address, 2_000, changedAccount(fixture, marker = 2), clock.instant())
        waitFor("the change puts the new amounts") {
            registry.get(fixture.address)?.amountA == BigInteger.valueOf(600) &&
                registry.get(fixture.address)?.amountB == BigInteger.valueOf(800)
        }

        val changed = assertNotNull(registry.get(fixture.address))
        assertEquals(BigInteger.valueOf(600), changed.amountA, "the amount of vault A of the change")
        assertEquals(BigInteger.valueOf(800), changed.amountB, "the amount of vault B of the change")
        assertEquals(clock.instant(), changed.amountsReadAt, "the read time of the change (5.4)")
        val requested = recording.calls.flatten().toSet()
        assertFalse(fixture.address.toBase58() in requested, "the change needs no second read of the pool account")
        assertEquals(
            setOf(fixture.vaultA.toBase58(), fixture.vaultB.toBase58(), CLOCK_SYSVAR_ADDRESS),
            requested,
            "the change reads only the live accounts it already read",
        )
    }

    // Q-105-3: technical — a catch-up refresh puts the priced vault amounts and its read time.
    @Test
    fun `Q-105-3 a catch-up puts the priced vault amounts and the read time of its refresh`() {
        val mintA = putMint(6)
        val mintB = putMint(6)
        val pools = newPart(anchors = setOf(mintA, mintB))
        val fixture = pool(mintA, mintB)
        putVault(fixture.vaultA, mintA, 500)
        putVault(fixture.vaultB, mintB, 700)
        register(fixture)

        pools.start()
        pools.tick()
        waitFor("the catch-up puts both amounts") {
            registry.get(fixture.address)?.amountA == BigInteger.valueOf(500) &&
                registry.get(fixture.address)?.amountB == BigInteger.valueOf(700)
        }
        val afterCatchUp = assertNotNull(registry.get(fixture.address))
        assertEquals(BigInteger.valueOf(500), afterCatchUp.amountA, "the amount of vault A of the catch-up")
        assertEquals(BigInteger.valueOf(700), afterCatchUp.amountB, "the amount of vault B of the catch-up")
        assertEquals(now, afterCatchUp.amountsReadAt, "the read time of the catch-up (5.4)")
    }

    // Q-105-4: technical — a full read puts the priced vault amounts and its read time.
    @Test
    fun `Q-105-4 a full read puts the priced vault amounts and the read time of its refresh`() {
        val mintA = putMint(6)
        val mintB = putMint(6)
        val pools = newPart(anchors = setOf(mintA, mintB), fullReadTime = Duration.ofSeconds(60))
        val fixture = pool(mintA, mintB)
        putVault(fixture.vaultA, mintA, 100)
        putVault(fixture.vaultB, mintB, 200)
        register(fixture)
        pools.start()
        pools.tick()
        waitFor("the catch-up puts the first amounts") {
            registry.get(fixture.address)?.amountA == BigInteger.valueOf(100)
        }
        waitForQuiet()

        // One full-read-time later, the full read reads the pool again and puts its own amounts.
        clock.moveBy(Duration.ofSeconds(60))
        server.slot = 3_000
        putVault(fixture.vaultA, mintA, 800)
        putVault(fixture.vaultB, mintB, 900)
        putPoolAccount(fixture, marker = 3)
        pools.tick()
        waitFor("the full read puts the new amounts") {
            registry.get(fixture.address)?.amountA == BigInteger.valueOf(800) &&
                registry.get(fixture.address)?.amountB == BigInteger.valueOf(900)
        }
        val afterFullRead = assertNotNull(registry.get(fixture.address))
        assertEquals(BigInteger.valueOf(800), afterFullRead.amountA, "the amount of vault A of the full read")
        assertEquals(BigInteger.valueOf(900), afterFullRead.amountB, "the amount of vault B of the full read")
        assertEquals(clock.instant(), afterFullRead.amountsReadAt, "the read time of the full read (5.4)")
    }

    // Q-105-5: technical — the amount of a vault whose token has no price is not put into the registry.
    @Test
    fun `Q-105-5 the amount of a vault whose token has no price is not put`() {
        val mintA = putMint(6)
        val mintB = putMint(6)
        val pools = newPart(anchors = setOf(mintA))
        val fixture = pool(mintA, mintB)
        putVault(fixture.vaultA, mintA, 500)
        putVault(fixture.vaultB, mintB, 700)
        register(fixture)

        pools.start()
        pools.tick()
        waitFor("the catch-up puts the priced vault amount") {
            registry.get(fixture.address)?.amountA == BigInteger.valueOf(500)
        }
        val afterCatchUp = assertNotNull(registry.get(fixture.address))
        assertEquals(BigInteger.valueOf(500), afterCatchUp.amountA, "the amount of the anchor-token vault is put")
        assertNull(afterCatchUp.amountB, "the amount of the vault of a token with no price is not put")
    }

    // Q-105-6: technical — a constant-product price source's spot price follows its last refresh, uses both vault
    // amounts of that refresh also for a token with no price, and a null result keeps the old price.
    @Test
    fun `Q-105-6 a constant-product price source follows its last refresh`() {
        val mintA = putMint(6)
        val mintB = putMint(6)
        val pools = newPart(anchors = setOf(mintA))
        val fixture = pool(mintA, mintB)
        // The pool is a price source with a sentinel spot price; an earlier balance read left an old amount for the
        // unpriced token.
        adapter.spotPriceOf = { _, _, amounts -> PriceFraction(amounts.second, amounts.first) }
        putVault(fixture.vaultA, mintA, 1_000)
        putVault(fixture.vaultB, mintB, 50)
        register(fixture)
        registry.setSpotPrice(fixture.address, PriceFraction(BigInteger.valueOf(7), BigInteger.ONE))
        registry.setAmounts(fixture.address, null, BigInteger.valueOf(5), now.minusSeconds(60))

        pools.start()
        pools.tick()
        waitFor("the catch-up puts the spot price from both live amounts") {
            registry.get(fixture.address)?.spotPrice ==
                PriceFraction(BigInteger.valueOf(50), BigInteger.valueOf(1_000))
        }
        assertEquals(
            BigInteger.valueOf(5),
            registry.get(fixture.address)?.amountB,
            "the amount of the unpriced vault is still not put by this refresh",
        )

        // The next refresh moves the price from the new vault amounts.
        clock.moveBy(Duration.ofSeconds(10))
        server.slot = 2_000
        putVault(fixture.vaultA, mintA, 2_000)
        putVault(fixture.vaultB, mintB, 50)
        putPoolAccount(fixture, marker = 2)
        indexedPools().onAccountChanged(fixture.address, 2_000, changedAccount(fixture, marker = 2), clock.instant())
        waitFor("the change puts the new spot price") {
            registry.get(fixture.address)?.spotPrice ==
                PriceFraction(BigInteger.valueOf(50), BigInteger.valueOf(2_000))
        }

        // A null result keeps the old spot price.
        val kept = assertNotNull(registry.get(fixture.address)?.spotPrice)
        adapter.spotPriceOf = { _, _, _ -> null }
        clock.moveBy(Duration.ofSeconds(10))
        server.slot = 3_000
        putPoolAccount(fixture, marker = 3)
        indexedPools().onAccountChanged(fixture.address, 3_000, changedAccount(fixture, marker = 3), clock.instant())
        waitFor("the change with a null spot price is applied") {
            registry.get(fixture.address)?.amountsReadAt == clock.instant()
        }
        assertEquals(kept, registry.get(fixture.address)?.spotPrice, "a null result keeps the old spot price")
    }

    // Q-105-7: technical — a concentrated price source's spot price follows the pool account of its last refresh.
    @Test
    fun `Q-105-7 a concentrated price source follows its last refresh`() {
        val mintA = putMint(6)
        val mintB = putMint(6)
        val pools = newPart(anchors = setOf(mintA, mintB))
        val fixture = pool(mintA, mintB)
        // A concentrated pool gives its price from the pool account, not from the vault amounts.
        adapter.spotPriceOf = { _, account, _ -> PriceFraction(BigInteger.valueOf(markerOf(account)), BigInteger.ONE) }
        putVault(fixture.vaultA, mintA, 10)
        putVault(fixture.vaultB, mintB, 20)
        register(fixture)
        registry.setSpotPrice(fixture.address, PriceFraction(BigInteger.valueOf(7), BigInteger.ONE))

        pools.start()
        pools.tick()
        waitFor("the catch-up puts the concentrated spot price") {
            registry.get(fixture.address)?.spotPrice == PriceFraction(BigInteger.ONE, BigInteger.ONE)
        }

        // The vault amounts stay; the pool account's price moves. The next refresh must put the new price.
        clock.moveBy(Duration.ofSeconds(10))
        server.slot = 2_000
        putPoolAccount(fixture, marker = 5)
        indexedPools().onAccountChanged(fixture.address, 2_000, changedAccount(fixture, marker = 5), clock.instant())
        waitFor("the change puts the new concentrated spot price") {
            registry.get(fixture.address)?.spotPrice == PriceFraction(BigInteger.valueOf(5), BigInteger.ONE)
        }
        assertEquals(BigInteger.valueOf(10), registry.get(fixture.address)?.amountA, "the vault amount stays")
        assertEquals(BigInteger.valueOf(20), registry.get(fixture.address)?.amountB, "the vault amount stays")
    }

    // Q-105-8: technical — a pool with no spot price gets none from this task.
    @Test
    fun `Q-105-8 a pool with no spot price gets none`() {
        val mintA = putMint(6)
        val mintB = putMint(6)
        val pools = newPart(anchors = setOf(mintA, mintB))
        val fixture = pool(mintA, mintB)
        adapter.spotPriceOf = { _, _, _ -> PriceFraction(BigInteger.ONE, BigInteger.ONE) }
        putVault(fixture.vaultA, mintA, 10)
        putVault(fixture.vaultB, mintB, 20)
        register(fixture)

        pools.start()
        pools.tick()
        waitFor("the catch-up puts the amounts") {
            registry.get(fixture.address)?.amountA == BigInteger.valueOf(10)
        }
        assertNull(registry.get(fixture.address)?.spotPrice, "a pool that is not a price source gets no spot price")
    }

    // Q-105-9: technical — a refresh whose build fails still puts its amounts.
    @Test
    fun `Q-105-9 a refresh whose build fails still puts its amounts`() {
        val mintA = putMint(6)
        val mintB = putMint(6)
        val pools = newPart(anchors = setOf(mintA, mintB))
        val fixture = pool(mintA, mintB, status = 1)
        putVault(fixture.vaultA, mintA, 777)
        putVault(fixture.vaultB, mintB, 888)
        register(fixture)

        pools.start()
        pools.tick()
        waitFor("the failed build") { dataOf(fixture.address) is IndexedPoolData.Failed }
        waitFor("the failed refresh puts its amounts") {
            registry.get(fixture.address)?.amountA == BigInteger.valueOf(777) &&
                registry.get(fixture.address)?.amountB == BigInteger.valueOf(888)
        }
        assertEquals(now, registry.get(fixture.address)?.amountsReadAt, "the read time of the failed refresh")
    }

    // Q-105-10: technical — after the saver's flush the store holds the new amounts, and the part writes nothing to
    // the store itself.
    @Test
    fun `Q-105-10 the saver writes the amounts after flush and the part writes nothing itself`() {
        val mintA = putMint(6)
        val mintB = putMint(6)
        val pools = newPart(anchors = setOf(mintA, mintB))
        val fixture = pool(mintA, mintB)
        putVault(fixture.vaultA, mintA, 111)
        putVault(fixture.vaultB, mintB, 222)
        register(fixture)
        assertTrue(saver.flush(), "the pool is saved before the refresh")
        assertNull(storedPools()[fixture.address]?.amountA, "the pool is saved without an amount")
        assertNull(storedPools()[fixture.address]?.amountB, "the pool is saved without an amount")

        pools.start()
        pools.tick()
        waitFor("the catch-up puts the amounts") {
            registry.get(fixture.address)?.amountA == BigInteger.valueOf(111)
        }
        waitForQuiet()

        assertNull(storedPools()[fixture.address]?.amountA, "the part writes nothing to the store itself")
        assertNull(storedPools()[fixture.address]?.amountB, "the part writes nothing to the store itself")
        assertTrue(saver.flush(), "the noted amounts are written")
        assertEquals(BigInteger.valueOf(111), storedPools()[fixture.address]?.amountA, "the store holds the new amount")
        assertEquals(BigInteger.valueOf(222), storedPools()[fixture.address]?.amountB, "the store holds the new amount")
        assertEquals(now, storedPools()[fixture.address]?.amountsReadAt, "the store holds the read time")
    }

    // Q-105-11: technical (7.6 "Registry data") — a missing vault account clears its amount.
    @Test
    fun `Q-105-11 a missing vault account clears its amount`() {
        val mintA = putMint(6)
        val mintB = putMint(6)
        val pools = newPart(anchors = setOf(mintA, mintB))
        val fixture = pool(mintA, mintB)
        putVault(fixture.vaultA, mintA, 500)
        putVault(fixture.vaultB, mintB, 700)
        register(fixture)
        pools.start()
        pools.tick()
        waitFor("the catch-up puts both amounts") {
            registry.get(fixture.address)?.amountB == BigInteger.valueOf(700)
        }
        waitForQuiet()

        // The vault account is gone; the change refresh clears its amount.
        clock.moveBy(Duration.ofSeconds(5))
        server.slot = 2_000
        putVault(fixture.vaultA, mintA, 600)
        server.removeAccount(fixture.vaultB.toBase58())
        putPoolAccount(fixture, marker = 2)
        indexedPools().onAccountChanged(fixture.address, 2_000, changedAccount(fixture, marker = 2), clock.instant())
        waitFor("the missing vault clears its amount") {
            registry.get(fixture.address)?.amountB == null &&
                registry.get(fixture.address)?.amountA == BigInteger.valueOf(600)
        }
        assertEquals(clock.instant(), registry.get(fixture.address)?.amountsReadAt, "the read time of the change")
    }

    // ---- Fixtures ----

    private class Fixture(
        val address: Pubkey,
        val mintA: Pubkey,
        val mintB: Pubkey,
        val vaultA: Pubkey,
        val vaultB: Pubkey,
    )

    private fun pool(
        mintA: Pubkey,
        mintB: Pubkey,
        status: Int = 0,
    ): Fixture {
        val address = key()
        val vaultA = key()
        val vaultB = key()
        val fixture = Fixture(address, mintA, mintB, vaultA, vaultB)
        putPoolAccount(fixture, marker = 1, status = status)
        putVault(fixture.vaultA, mintA, 0)
        putVault(fixture.vaultB, mintB, 0)
        return fixture
    }

    private fun register(
        fixture: Fixture,
        indexed: Boolean = true,
    ) {
        registry.add(
            PoolKeys(fixture.address, adapter.dexName, fixture.mintA, fixture.mintB, fixture.vaultA, fixture.vaultB),
        )
        saver.noteNewPools(listOf(fixture.address))
        if (indexed) registry.setIndexed(fixture.address, true)
    }

    private fun putPoolAccount(
        fixture: Fixture,
        marker: Long,
        status: Int = 0,
    ) {
        val data = QaAdapter.poolAccountData(fixture.mintA, fixture.mintB, fixture.vaultA, fixture.vaultB, marker, status)
        server.putAccount(FakeAccount(fixture.address.toBase58(), adapter.programId.toBase58(), 1, false, data))
    }

    private fun changedAccount(
        fixture: Fixture,
        marker: Long,
        status: Int = 0,
    ): Account =
        Account(
            adapter.programId.toBase58(),
            1,
            false,
            QaAdapter.poolAccountData(fixture.mintA, fixture.mintB, fixture.vaultA, fixture.vaultB, marker, status),
        )

    private fun putMint(decimals: Int): Pubkey {
        val mint = key()
        val data = ByteArray(82)
        data[44] = decimals.toByte()
        data[45] = 1
        server.putAccount(FakeAccount(mint.toBase58(), ProgramIds.SPL_TOKEN.toBase58(), 1, false, data))
        tokenData.put(mint, ProgramIds.SPL_TOKEN, decimals)
        return mint
    }

    /** Puts a token account whose amount (the `u64` at bytes 64 to 71) is [amount] (7.5). */
    private fun putVault(
        vault: Pubkey,
        mint: Pubkey,
        amount: Long,
    ) {
        val data = ByteArray(72)
        mint.toBytes().copyInto(data, 0)
        putU64(data, 64, amount)
        server.putAccount(FakeAccount(vault.toBase58(), ProgramIds.SPL_TOKEN.toBase58(), 1, false, data))
    }

    private fun putClock() {
        val data = ByteArray(40)
        putU64(data, 0, genesisSlot)
        putU64(data, 16, epoch)
        putU64(data, 32, now.epochSecond)
        server.putAccount(FakeAccount(CLOCK_SYSVAR_ADDRESS, CLOCK_SYSVAR_ADDRESS, 1, false, data))
    }

    private fun putU64(
        data: ByteArray,
        offset: Int,
        value: Long,
    ) {
        for (i in 0 until 8) data[offset + i] = (value ushr (8 * i)).toByte()
    }

    private fun key(): Pubkey {
        val bytes = ByteArray(Pubkey.LENGTH)
        Random(next++).nextBytes(bytes)
        return Pubkey.fromBytes(bytes)
    }

    // ---- Reading the result ----

    private fun indexedPools(): IndexedPools = assertNotNull(indexer)

    private fun dataOf(address: Pubkey): IndexedPoolData? =
        indexedPools().view().firstOrNull { it.address == address }?.data

    /** The pools the store holds now, by address. */
    private fun storedPools(): Map<Pubkey, StoredPool> {
        val pools = ArrayList<StoredPool>()
        store.loadPools { pools.add(it) }
        return pools.associateBy { it.address }
    }

    /** Waits until no read of the indexed pools waits for its answer: a quiet moment for the call log. */
    private fun waitForQuiet() {
        waitFor("no read of the indexed pools is in flight") { !indexedPools().hasPendingReads() }
    }

    private fun waitFor(
        what: String,
        condition: () -> Boolean,
    ) {
        val limit = System.nanoTime() + Duration.ofSeconds(20).toNanos()
        while (!condition()) {
            check(System.nanoTime() < limit) { "Waited too long for: $what" }
            Thread.onSpinWait()
            Thread.sleep(2)
        }
    }

    // ---- Test doubles ----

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

    /** An RPC that remembers every `getMultipleAccounts` call the indexed pools made. */
    private class RecordingRpc(
        private val inner: SolanaRpc,
    ) : SolanaRpc by inner {
        val calls = CopyOnWriteArrayList<List<String>>()

        override fun getMultipleAccounts(
            addresses: List<String>,
            dataSlice: DataSlice?,
        ): MultipleAccountsResult {
            calls.add(addresses.toList())
            return inner.getMultipleAccounts(addresses, dataSlice)
        }
    }

    private class QaPoolStatic(
        override val address: Pubkey,
        override val mintA: Pubkey,
        override val mintB: Pubkey,
        override val vaultA: Pubkey,
        override val vaultB: Pubkey,
        val status: Int,
        val marker: Long,
    ) : PoolStatic

    /**
     * A fake DEX adapter (the task allows one). The pool account holds the keys, a status byte, and a marker; the
     * live accounts are the two vaults; the spot price comes from a function the test gives, so one test uses the
     * pool account (a concentrated pool) and another the vault amounts (a constant-product pool).
     */
    private class QaAdapter : DexAdapter {
        override val dexName: String = "QA Fake DEX"
        override val programId: Pubkey = Pubkey.fromBytes(ByteArray(Pubkey.LENGTH) { 11 })
        override val discovery: PoolDiscovery = PoolDiscovery(POOL_SIZE, null, 0, 0)

        /** The spot price of a pool from its address, pool account, and vault amounts; `null` when not set. */
        @Volatile
        var spotPriceOf: ((Pubkey, SolanaAccount, Pair<BigInteger, BigInteger>) -> PriceFraction?)? = null

        override fun decodePool(
            address: Pubkey,
            account: SolanaAccount,
        ): PoolStatic? {
            val data = account.data
            if (account.owner != programId || data.size < POOL_SIZE) return null
            if (!data.copyOf(TAG_SIZE).contentEquals(TAG)) return null
            return QaPoolStatic(
                address,
                Pubkey.fromBytes(data.copyOfRange(MINT_A, MINT_A + Pubkey.LENGTH)),
                Pubkey.fromBytes(data.copyOfRange(MINT_B, MINT_B + Pubkey.LENGTH)),
                Pubkey.fromBytes(data.copyOfRange(VAULT_A, VAULT_A + Pubkey.LENGTH)),
                Pubkey.fromBytes(data.copyOfRange(VAULT_B, VAULT_B + Pubkey.LENGTH)),
                data[STATUS].toInt(),
                readU64(data, MARKER),
            )
        }

        override fun liveAccounts(
            static: PoolStatic,
            poolAccount: SolanaAccount,
            lastAccounts: Map<Pubkey, SolanaAccount?>,
        ): List<Pubkey> = listOf(static.vaultA, static.vaultB).distinct()

        override fun buildPool(
            static: PoolStatic,
            poolAccount: SolanaAccount,
            accounts: Map<Pubkey, SolanaAccount?>,
            context: BuildContext,
        ): BuildResult {
            val fake = static as QaPoolStatic
            if (fake.status != 0) return BuildResult.Failed("the fake pool cannot swap")
            return BuildResult.Built(
                SolanaPool(
                    address = fake.address,
                    dex = dexName,
                    mintA = fake.mintA,
                    mintB = fake.mintB,
                    mintDataA = context.mintDataA,
                    mintDataB = context.mintDataB,
                    dataTime = context.dataTime,
                    epoch = context.epoch,
                    math = OneMath,
                ),
            )
        }

        override fun decodeKeys(
            address: Pubkey,
            slice: ByteArray,
        ): PoolKeys? = null

        override fun spotPrice(
            static: PoolStatic,
            poolAccount: SolanaAccount,
            vaultAmounts: Pair<BigInteger, BigInteger>,
        ): PriceFraction? = spotPriceOf?.invoke(static.address, poolAccount, vaultAmounts)

        private object OneMath : DexMath {
            override fun swap(
                netAmountIn: BigInteger,
                aToB: Boolean,
            ): DexMathResult = DexMathResult.Gross(BigInteger.ONE)
        }

        companion object {
            private const val TAG_SIZE = 8
            private const val MINT_A = 8
            private const val MINT_B = 40
            private const val VAULT_A = 72
            private const val VAULT_B = 104
            private const val STATUS = 136
            private const val MARKER = 137
            private const val POOL_SIZE = MARKER + 8

            private val TAG: ByteArray = "QAPOOL11".toByteArray(Charsets.US_ASCII)

            /** The data of a fake pool account with the keys, a status byte, and a marker. */
            fun poolAccountData(
                mintA: Pubkey,
                mintB: Pubkey,
                vaultA: Pubkey,
                vaultB: Pubkey,
                marker: Long,
                status: Int,
            ): ByteArray {
                val data = ByteArray(POOL_SIZE)
                TAG.copyInto(data, 0)
                mintA.toBytes().copyInto(data, MINT_A)
                mintB.toBytes().copyInto(data, MINT_B)
                vaultA.toBytes().copyInto(data, VAULT_A)
                vaultB.toBytes().copyInto(data, VAULT_B)
                data[STATUS] = status.toByte()
                for (i in 0 until 8) data[MARKER + i] = (marker ushr (8 * i)).toByte()
                return data
            }

            private fun readU64(
                data: ByteArray,
                offset: Int,
            ): Long {
                var value = 0L
                for (i in 7 downTo 0) value = (value shl 8) or (data[offset + i].toLong() and 0xFF)
                return value
            }

            /** The marker of a fake pool account, as the concentrated spot price reads it. */
            fun readMarker(data: ByteArray): Long = readU64(data, MARKER)
        }
    }

    private companion object {
        /** The marker a fake pool account holds, as the concentrated spot price reads it. */
        fun markerOf(account: SolanaAccount): Long = QaAdapter.readMarker(account.data)
    }
}
