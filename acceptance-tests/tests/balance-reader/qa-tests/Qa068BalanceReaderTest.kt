package dexagg.solana.indexer.qa068

import dexagg.solana.dex.keys.ProgramIds
import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.pool.DexAdapter
import dexagg.solana.dex.pool.PoolKeys
import dexagg.solana.dex.raydium.amm.RaydiumAmmAdapter
import dexagg.solana.dex.raydium.clmm.RaydiumClmmAdapter
import dexagg.solana.dex.raydium.cpmm.RaydiumCpmmAdapter
import dexagg.solana.indexer.balance.BalanceReader
import dexagg.solana.indexer.balance.FirstPassListener
import dexagg.solana.indexer.balance.TokenData
import dexagg.solana.indexer.price.PriceRunner
import dexagg.solana.indexer.read.ReadQueue
import dexagg.solana.indexer.registry.PoolRegistry
import dexagg.solana.indexer.registry.RegistryPool
import dexagg.solana.indexer.store.AmountUpdate
import dexagg.solana.indexer.store.InMemoryIndexStore
import dexagg.solana.indexer.store.IndexStore
import dexagg.solana.indexer.store.Saver
import dexagg.solana.indexer.store.StoredPool
import dexagg.solana.indexer.store.StoredToken
import dexagg.solana.rpc.Account
import dexagg.solana.rpc.AccountFilter
import dexagg.solana.rpc.DataSlice
import dexagg.solana.rpc.MultipleAccountsResult
import dexagg.solana.rpc.ProgramSubscription
import dexagg.solana.rpc.RpcProviderKind
import dexagg.solana.rpc.ScanConsumer
import dexagg.solana.rpc.SolanaRpc
import dexagg.solana.rpc.SolanaRpcClient
import dexagg.solana.rpc.StreamEvent
import dexagg.solana.rpc.StreamPool
import dexagg.solana.rpc.StreamProvider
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
import java.util.Base64
import java.util.Random
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import dexagg.solana.dex.keys.Network

/**
 * QA acceptance tests of SOLANADEXA-68: the balance reader (architecture.md 7.5).
 * Scenario IDs Q-068-n are the first word of each test name.
 *
 * Everything goes through the reader's public contract: the constructor, `runFirstPass`, `isFirstPassEnded`,
 * `FirstPassListener`, `onNewPools`, `onPoolChanged`, `start`/`stop`, the registry, the saver's `flush()` and the
 * `IndexStore` behind it. The RPC calls go to the fake RPC server (HTTP and stream), and the clock is moved by hand.
 */
class Qa068BalanceReaderTest {
    private val now = Instant.parse("2026-11-17T10:00:00Z")
    private val clock = MovedClock(now)
    private val adapters: List<DexAdapter> = listOf(RaydiumAmmAdapter(Network.MAINNET), RaydiumCpmmAdapter(Network.MAINNET), RaydiumClmmAdapter(Network.MAINNET))

    private lateinit var server: FakeRpcServer
    private lateinit var client: SolanaRpcClient
    private lateinit var recording: RecordingRpc
    private lateinit var store: InMemoryIndexStore
    private lateinit var registry: PoolRegistry
    private lateinit var saver: Saver
    private lateinit var tokenData: TokenData

    private lateinit var queue: ReadQueue
    private lateinit var runner: PriceRunner
    private var reader: BalanceReader? = null
    private var stream: StreamPool? = null

    private var next = 1L
    private val accounts = HashMap<Pubkey, FakeAccount>()

    @BeforeEach
    fun setUp() {
        server = FakeRpcServer.start()
        client = SolanaRpcClient("fake", server.url, Duration.ofSeconds(30))
        recording = RecordingRpc(client)
        store = InMemoryIndexStore()
        registry = PoolRegistry()
        saver = Saver(registry, store, clock)
        tokenData = TokenData(saver, clock)
    }

    @AfterEach
    fun tearDown() {
        stream?.close()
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
        target: IndexStore = store,
        limit: String = "10000",
        sweepTime: Duration = Duration.ofHours(24),
        sweepTick: Duration = Duration.ofMillis(100),
        firstPassListener: FirstPassListener = FirstPassListener.NONE,
    ): BalanceReader {
        saver = Saver(registry, target, clock)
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
            sweepTime,
            Duration.ofSeconds(60),
            sweepTick,
            firstPassListener,
            Network.MAINNET,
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

    private fun cpmmAccount(
        address: Pubkey,
        mint0: Pubkey,
        mint1: Pubkey,
        vault0: Pubkey,
        vault1: Pubkey,
    ): FakeAccount {
        // PoolState: vault 0 at 72, vault 1 at 104, mint 0 at 168, mint 1 at 200.
        val data = ByteArray(637)
        CPMM_TAG.copyInto(data, 0)
        vault0.toBytes().copyInto(data, 72)
        vault1.toBytes().copyInto(data, 104)
        mint0.toBytes().copyInto(data, 168)
        mint1.toBytes().copyInto(data, 200)
        return FakeAccount(address.toBase58(), RaydiumCpmmAdapter(Network.MAINNET).programId.toBase58(), 1, false, data)
    }

    private fun clmmAccount(
        address: Pubkey,
        mintA: Pubkey,
        mintB: Pubkey,
        vaultA: Pubkey,
        vaultB: Pubkey,
    ): FakeAccount {
        // A mainnet CLMM PoolState fixture (see its source comment); only the keys are replaced.
        val data = fixture("raydium-clmm-sol-usdc-ts1-pool")
        mintA.toBytes().copyInto(data, CLMM_MINT_0)
        mintB.toBytes().copyInto(data, CLMM_MINT_1)
        vaultA.toBytes().copyInto(data, CLMM_VAULT_0)
        vaultB.toBytes().copyInto(data, CLMM_VAULT_1)
        return FakeAccount(address.toBase58(), RaydiumClmmAdapter(Network.MAINNET).programId.toBase58(), 1, false, data)
    }

    private fun fixture(name: String): ByteArray {
        val text =
            checkNotNull(javaClass.getResourceAsStream("/balance/$name.b64")) { "fixture $name is missing" }
                .bufferedReader()
                .readText()
        val base64 =
            text
                .lines()
                .filter { !it.startsWith("#") }
                .joinToString("")
                .trim()
        return Base64.getDecoder().decode(base64)
    }

    private fun putU64(
        data: ByteArray,
        offset: Int,
        value: Long,
    ) {
        for (i in 0 until 8) data[offset + i] = (value ushr (8 * i)).toByte()
    }

    /** One test pool, with its account data and vault addresses. */
    private class TestPool(
        val address: Pubkey,
        val mintA: Pubkey,
        val mintB: Pubkey,
        val vaultA: Pubkey,
        val vaultB: Pubkey,
    ) {
        fun keys(dex: String): PoolKeys = PoolKeys(address, dex, mintA, mintB, vaultA, vaultB)
    }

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
        saver.noteNewPools(listOf(address))
        return TestPool(address, mintA, mintB, vaultA, vaultB)
    }

    private fun cpmmPool(
        mintA: Pubkey,
        mintB: Pubkey,
        amountA: Long,
        amountB: Long,
    ): TestPool {
        val address = key()
        val vaultA = key()
        val vaultB = key()
        val account = cpmmAccount(address, mintA, mintB, vaultA, vaultB)
        server.putAccount(account)
        accounts[address] = account
        putVault(vaultA, mintA, CPMM_AUTHORITY, amountA)
        putVault(vaultB, mintB, CPMM_AUTHORITY, amountB)
        registry.add(PoolKeys(address, RaydiumCpmmAdapter(Network.MAINNET).dexName, mintA, mintB, vaultA, vaultB))
        saver.noteNewPools(listOf(address))
        return TestPool(address, mintA, mintB, vaultA, vaultB)
    }

    private fun clmmPool(
        mintA: Pubkey,
        mintB: Pubkey,
        amountA: Long,
        amountB: Long,
    ): TestPool {
        val address = key()
        val vaultA = key()
        val vaultB = key()
        val account = clmmAccount(address, mintA, mintB, vaultA, vaultB)
        server.putAccount(account)
        accounts[address] = account
        // A CLMM pool owns its vaults, so they come from getMultipleAccounts (architecture.md 7.5).
        putVault(vaultA, mintA, address, amountA)
        putVault(vaultB, mintB, address, amountB)
        registry.add(PoolKeys(address, RaydiumClmmAdapter(Network.MAINNET).dexName, mintA, mintB, vaultA, vaultB))
        saver.noteNewPools(listOf(address))
        return TestPool(address, mintA, mintB, vaultA, vaultB)
    }

    // ---- Reading helpers ----

    private fun indexedAddresses(): Set<Pubkey> {
        val out = HashSet<Pubkey>()
        registry.forEach { if (it.indexed) out.add(it.address) }
        return out
    }

    private fun amountsRead(address: Pubkey): RegistryPool = checkNotNull(registry.get(address))

    private fun requestedAddresses(): List<String> = recording.multipleAccounts.flatten()

    private fun countRequested(address: Pubkey): Int = requestedAddresses().count { it == address.toBase58() }

    private fun scannedMints(): Set<String> = recording.vaultScans.map { it.second }.toSet()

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

    private fun startStream(target: BalanceReader) {
        stream =
            StreamPool(
                listOf(StreamProvider("fake", RpcProviderKind.FREE, server.wsUrl)),
                listOf(ProgramSubscription(RaydiumAmmAdapter(Network.MAINNET).programId.toBase58(), listOf(AccountFilter.DataSize(752)))),
                { event ->
                    if (event is StreamEvent.AccountChanged) {
                        target.onPoolChanged(Pubkey.fromBase58(event.address), event.account)
                    }
                },
                Clock.systemUTC(),
                Duration.ofSeconds(1),
                Duration.ofSeconds(30),
            ).also { it.start() }
    }

    private fun accountOf(address: Pubkey): Account {
        val fake = checkNotNull(accounts[address]) { "The account of $address is not known." }
        return Account(fake.owner, fake.lamports, fake.executable, fake.data)
    }

    // ---- Scenarios ----

    // Q-068-1: SOLANADEXA-11 AC 2 — after the first pass the indexed set holds exactly the pools above the limit.
    @Test
    fun `Q-068-1 F-11 AC 2 the first pass indexes exactly the pools above the limit`() {
        val usdc = mint(6)
        putMint(BalanceReader.WRAPPED_SOL, 9)
        // The deepest pool to USDC sets the wrapped SOL price at 100 USD.
        val deep = ammPool(usdc, BalanceReader.WRAPPED_SOL, 20_000_000_000L, 200_000_000_000L)
        // 5,000 USDC + 50 SOL * 100 USD = exactly 10,000 USD: at the limit, so not above it.
        val exact = ammPool(usdc, BalanceReader.WRAPPED_SOL, 5_000_000_000L, 50_000_000_000L)
        // One lamport of SOL more: 10,000.0000001 USD.
        val above = ammPool(usdc, BalanceReader.WRAPPED_SOL, 5_000_000_000L, 50_000_000_001L)
        val low = ammPool(usdc, BalanceReader.WRAPPED_SOL, 4_999_000_000L, 49_900_000_000L)
        val noPrice = ammPool(mint(6), mint(6), 900_000_000_000L, 900_000_000_000L)
        // 8,000 USDC + 100 SOL * 100 USD = 18,000 USD on the other vault authority.
        val cpmm = cpmmPool(usdc, BalanceReader.WRAPPED_SOL, 8_000_000_000L, 100_000_000_000L)

        val target = newReader(listOf(usdc))
        target.runFirstPass()

        assertTrue(target.isFirstPassEnded, "the first pass must report that it ended")
        assertEquals(
            setOf(deep.address, above.address, cpmm.address),
            indexedAddresses(),
            "only the pools strictly above the limit are indexed",
        )
        assertFalse(amountsRead(exact.address).indexed, "a pool at exactly the limit is not above it")
        assertFalse(amountsRead(low.address).indexed, "a pool below the limit is not indexed")
        assertFalse(amountsRead(noPrice.address).indexed, "a pool where no token has a price is not indexed")
    }

    // Q-068-2: SOLANADEXA-11 AC 4 — a stream change of the pool account adds and removes a pool at the limit.
    @Test
    fun `Q-068-2 F-11 AC 4 a stream change of the pool account adds a pool above the limit and removes it below`() {
        val usdc = mint(6)
        putMint(BalanceReader.WRAPPED_SOL, 9)
        ammPool(usdc, BalanceReader.WRAPPED_SOL, 20_000_000_000L, 200_000_000_000L)
        val p2 = ammPool(usdc, BalanceReader.WRAPPED_SOL, 5_000_000_000L, 50_000_000_000L)

        val target = newReader(listOf(usdc))
        target.runFirstPass()
        assertFalse(amountsRead(p2.address).indexed, "the pool starts at the limit")

        startStream(target)
        server.setSlotTicks(20)
        waitFor("the stream is live") { stream!!.status(Instant.now()).isNotEmpty() }

        // The USDC vault is raised, and the pool account comes on the stream.
        putVault(p2.vaultA, usdc, AMM_AUTHORITY, 15_000_000_000L)
        server.slot = 500
        server.putAccount(ammAccount(p2.address, usdc, BalanceReader.WRAPPED_SOL, p2.vaultA, p2.vaultB))
        // SOLANADEXA-104: a change gives a kept check; the next 5 s send makes it (architecture.md 7.5).
        waitFor("the stream change is due") { target.isCheckDue(p2.address) }
        clock.moveBy(Duration.ofSeconds(5))
        target.sendChecks()
        waitFor("the stream change gave a liquidity check") {
            amountsRead(p2.address).amountA == BigInteger.valueOf(15_000_000_000L)
        }
        runner.runOnce()
        assertTrue(amountsRead(p2.address).indexed, "the pool joins the indexed set after one check and one price round")

        // One check gap later the pool falls below the limit, and the pool account changes again.
        clock.moveBy(Duration.ofSeconds(60))
        putVault(p2.vaultA, usdc, AMM_AUTHORITY, 1_000_000_000L)
        server.slot = 600
        server.putAccount(ammAccount(p2.address, usdc, BalanceReader.WRAPPED_SOL, p2.vaultA, p2.vaultB))
        waitFor("the second stream change is due") { target.isCheckDue(p2.address) }
        clock.moveBy(Duration.ofSeconds(5))
        target.sendChecks()
        waitFor("the second stream change gave another check") {
            amountsRead(p2.address).amountA == BigInteger.valueOf(1_000_000_000L)
        }
        runner.runOnce()
        assertFalse(amountsRead(p2.address).indexed, "the pool leaves the indexed set")
    }

    // Q-068-3: SOLANADEXA-11 AC 7 — vaults of tokens with no price are never read.
    @Test
    fun `Q-068-3 F-11 AC 7 vaults of tokens with no price are never read`() {
        val usdc = mint(6)
        putMint(BalanceReader.WRAPPED_SOL, 9)
        val unknown1 = mint(6)
        val unknown2 = mint(6)
        val unknown3 = mint(6)
        ammPool(usdc, BalanceReader.WRAPPED_SOL, 20_000_000_000L, 200_000_000_000L)
        val mixed = ammPool(usdc, unknown1, 50_000_000_000L, 900_000_000_000L)
        val unpriced = ammPool(unknown2, unknown3, 900_000_000_000L, 800_000_000_000L)

        val target = newReader(listOf(usdc))
        target.runFirstPass()

        val requested = requestedAddresses().toSet()
        assertFalse(mixed.vaultB.toBase58() in requested, "the unknown token vault of a mixed pool is never read")
        assertFalse(unpriced.vaultA.toBase58() in requested, "no vault of a pool with no priced token is read")
        assertFalse(unpriced.vaultB.toBase58() in requested, "no vault of a pool with no priced token is read")
        assertEquals(
            setOf(usdc.toBase58(), BalanceReader.WRAPPED_SOL.toBase58()),
            scannedMints(),
            "no token account scan asks for an unpriced mint",
        )
        assertEquals(BigInteger.valueOf(50_000_000_000L), amountsRead(mixed.address).amountA)
        assertNull(amountsRead(mixed.address).amountB, "the unpriced side of the mixed pool stays unread")
        assertNull(amountsRead(unpriced.address).amountA, "the unpriced vault is not read")
        assertNull(amountsRead(unpriced.address).amountB, "the unpriced vault is not read")
    }

    // Q-068-4: SOLANADEXA-11 AC 11 — only the RPC providers are called.
    @Test
    fun `Q-068-4 F-11 AC 11 the balance reader calls only the RPC provider`() {
        val usdc = mint(6)
        putMint(BalanceReader.WRAPPED_SOL, 9)
        ammPool(usdc, BalanceReader.WRAPPED_SOL, 20_000_000_000L, 200_000_000_000L)
        ammPool(usdc, BalanceReader.WRAPPED_SOL, 8_000_000_000L, 100_000_000_000L)
        val target = newReader(listOf(usdc), sweepTime = Duration.ofSeconds(2))

        target.runFirstPass()
        clock.moveBy(Duration.ofSeconds(3))
        target.sweepTick()

        val methods = server.requestCounts().keys
        assertEquals(
            setOf("getMultipleAccounts", "getTokenAccountsByOwner"),
            methods,
            "the reader used only the chain RPC methods, with no DEX web API call",
        )
        assertTrue(server.requestCount("getMultipleAccounts") > 0, "vault reads went through the RPC provider")
        assertTrue(server.requestCount("getTokenAccountsByOwner") > 0, "token account scans went through the RPC provider")
    }

    // Q-068-5: technical — one liquidity check per pool in 60 s, however many changes come.
    @Test
    fun `Q-068-5 Technical a pool gets at most one liquidity check per 60 s however many changes come`() {
        val usdc = mint(6)
        putMint(BalanceReader.WRAPPED_SOL, 9)
        val pool = ammPool(usdc, BalanceReader.WRAPPED_SOL, 20_000_000_000L, 200_000_000_000L)
        val target = newReader(listOf(usdc))
        target.runFirstPass()
        recording.multipleAccounts.clear()

        val account = accountOf(pool.address)
        putVault(pool.vaultA, usdc, AMM_AUTHORITY, 21_000_000_000L)
        repeat(5) { target.onPoolChanged(pool.address, account) }
        target.onNewPools(listOf(pool.keys(RaydiumAmmAdapter(Network.MAINNET).dexName)))
        // SOLANADEXA-104: the check is kept and goes out with the next 5 s send (architecture.md 7.5).
        waitFor("the first check is due") { target.isCheckDue(pool.address) }
        clock.moveBy(Duration.ofSeconds(5))
        target.sendChecks()
        waitFor("the first check reads the raised amount") {
            amountsRead(pool.address).amountA == BigInteger.valueOf(21_000_000_000L)
        }
        assertEquals(1, countRequested(pool.vaultA), "one check in the 60 s gap, however many changes came")
        assertEquals(1, countRequested(pool.vaultB), "the check read both priced vaults once")

        clock.moveBy(Duration.ofSeconds(60))
        putVault(pool.vaultA, usdc, AMM_AUTHORITY, 22_000_000_000L)
        target.onPoolChanged(pool.address, account)
        waitFor("the second check is due") { target.isCheckDue(pool.address) }
        clock.moveBy(Duration.ofSeconds(5))
        target.sendChecks()
        waitFor("the second check reads the new amount") {
            amountsRead(pool.address).amountA == BigInteger.valueOf(22_000_000_000L)
        }
        assertEquals(2, countRequested(pool.vaultA), "a change after the gap gives one more check")
    }

    // Q-068-6: technical — the sweep scans the token accounts once per sweep and starts again after the sweep time.
    // SOLANADEXA-103 changed the sweep to full calls of 100 addresses, so this scenario no longer checks a read per
    // tick (the even rate and the full calls are Q-103-4 and Q-103-5).
    @Test
    fun `Q-068-6 Technical the sweep scans the token accounts once per sweep and starts again after the sweep time`() {
        val usdc = mint(6)
        putMint(BalanceReader.WRAPPED_SOL, 9)
        ammPool(usdc, BalanceReader.WRAPPED_SOL, 20_000_000_000L, 200_000_000_000L)
        ammPool(usdc, BalanceReader.WRAPPED_SOL, 8_000_000_000L, 100_000_000_000L)
        val target =
            newReader(
                listOf(usdc),
                sweepTime = Duration.ofSeconds(6),
                sweepTick = Duration.ofMillis(100),
            )
        target.runFirstPass()
        recording.multipleAccounts.clear()
        recording.vaultScans.clear()

        // The first tick of a sweep scans the token accounts: two mints times the two vault authorities.
        clock.moveBy(Duration.ofMillis(100))
        target.sweepTick()
        assertEquals(4, recording.vaultScans.size, "the token account scans run once per sweep")

        // The rest of the sweep time brings no new scan.
        clock.moveBy(Duration.ofSeconds(5))
        target.sweepTick()
        assertEquals(4, recording.vaultScans.size, "no token account scan within the same sweep")

        // After the sweep time the next sweep starts; the first tick past it marks the old sweep as done, the next
        // tick starts the new sweep and scans the token accounts again.
        clock.moveBy(Duration.ofSeconds(1))
        target.sweepTick()
        clock.moveBy(Duration.ofMillis(100))
        target.sweepTick()
        assertEquals(8, recording.vaultScans.size, "the next sweep scans the token accounts again")
    }

    // Q-068-7: technical — no IndexStore write from the reader; flush saves the read amounts and mint data.
    @Test
    fun `Q-068-7 Technical the balance reader writes no IndexStore data and flush saves the amounts and mint data`() {
        val usdc = mint(6)
        putMint(BalanceReader.WRAPPED_SOL, 9)
        val pool = ammPool(usdc, BalanceReader.WRAPPED_SOL, 20_000_000_000L, 200_000_000_000L)
        val writing = RecordingStore()
        val target = newReader(listOf(usdc), target = writing)

        target.runFirstPass()

        assertTrue(writing.writes.isEmpty(), "the reader wrote to the IndexStore: ${writing.writes}")
        assertEquals(0, savedPools(writing).size, "the store holds nothing before the saver writes")
        assertTrue(writing.loadTokens().isEmpty(), "the store holds no token before the saver writes")

        assertTrue(saver.flush(), "flush writes the waiting changes")

        val stored = savedPools(writing).single { it.address == pool.address }
        assertEquals(BigInteger.valueOf(20_000_000_000L), stored.amountA)
        assertEquals(BigInteger.valueOf(200_000_000_000L), stored.amountB)
        assertEquals(now, stored.amountsReadAt, "the saved read time is the moved clock time")
        val tokens = writing.loadTokens().associateBy { it.mint }
        assertEquals(6, tokens.getValue(usdc).decimals)
        assertEquals(ProgramIds.SPL_TOKEN, tokens.getValue(usdc).tokenProgram)
        assertEquals(9, tokens.getValue(BalanceReader.WRAPPED_SOL).decimals)
        assertEquals(ProgramIds.SPL_TOKEN, tokens.getValue(BalanceReader.WRAPPED_SOL).tokenProgram)
    }

    // Q-068-8: technical — the first pass and the sweep take their mints from the given anchor list.
    @Test
    fun `Q-068-8 Technical the first pass and the sweep take their mints from the anchor list they are given`() {
        val custom = mint(6)
        val usdc = mint(6)
        putMint(BalanceReader.WRAPPED_SOL, 9)
        val customPool = ammPool(custom, BalanceReader.WRAPPED_SOL, 20_000_000_000L, 200_000_000_000L)
        val usdcPool = ammPool(usdc, BalanceReader.WRAPPED_SOL, 50_000_000_000L, 100_000_000_000L)

        val target =
            newReader(
                listOf(custom),
                sweepTime = Duration.ofSeconds(1),
                sweepTick = Duration.ofMillis(100),
            )
        target.runFirstPass()

        assertEquals(
            setOf(custom.toBase58(), BalanceReader.WRAPPED_SOL.toBase58()),
            scannedMints(),
            "the first pass uses only wrapped SOL and the anchor list, with no fixed USDC or USDT mint",
        )
        assertFalse(countRequested(usdcPool.vaultA) > 0, "the vault of a non-anchor token is never read")
        assertNull(amountsRead(usdcPool.address).amountA, "USDC is not an anchor here, so it has no price and is not read")
        assertEquals(BigInteger.valueOf(200_000_000_000L), amountsRead(customPool.address).amountB)
        assertFalse(amountsRead(usdcPool.address).indexed, "the pool has no priced token of its own")

        recording.vaultScans.clear()
        clock.moveBy(Duration.ofSeconds(2))
        target.sweepTick()
        assertEquals(
            setOf(custom.toBase58(), BalanceReader.WRAPPED_SOL.toBase58()),
            scannedMints(),
            "the sweep uses the same anchor list, with no fixed USDC or USDT mint",
        )
    }

    // Q-068-9: architecture.md 7.5 — a token priced for the first time has its vaults read in all pools.
    @Test
    fun `Q-068-9 7_5 a token that gets a price for the first time has its vaults read in all pools`() {
        val usdc = mint(6)
        putMint(BalanceReader.WRAPPED_SOL, 9)
        val newToken = mint(6)
        // A concentrated pool prices the new token from its pool account alone.
        val concentrated = clmmPool(usdc, newToken, 1_500_000_000L, 1_000_000L)
        // This AMM pool holds the new token too; its vault is read only after the token has a price.
        val amm = ammPool(usdc, newToken, 2_000_000_000L, 5_000_000_000L)

        val target = newReader(listOf(usdc))
        target.runFirstPass()

        assertNotNull(amountsRead(concentrated.address).spotPrice, "the concentrated pool gives a spot price")
        assertTrue(
            countRequested(amm.vaultB) > 0,
            "the new token's vault is read in the AMM pool after the token got a price",
        )
        assertTrue(
            countRequested(concentrated.vaultB) > 0,
            "the new token's vault is read in the concentrated pool as well",
        )
        assertEquals(BigInteger.valueOf(5_000_000_000L), amountsRead(amm.address).amountB)
        assertFalse(
            scannedMints().contains(newToken.toBase58()),
            "the new token's mint was never a token account scan mint; its price comes from the pool account",
        )
    }

    // Q-068-10: architecture.md 7.5 — the first pass tells when it ended and runs once.
    @Test
    fun `Q-068-10 7_5 the first pass tells when it ended and runs once`() {
        val usdc = mint(6)
        putMint(BalanceReader.WRAPPED_SOL, 9)
        ammPool(usdc, BalanceReader.WRAPPED_SOL, 20_000_000_000L, 200_000_000_000L)
        val calls = AtomicInteger()
        val target = newReader(listOf(usdc), firstPassListener = FirstPassListener { calls.incrementAndGet() })

        assertFalse(target.isFirstPassEnded, "the first pass did not run yet")
        target.runFirstPass()
        assertTrue(target.isFirstPassEnded, "the first pass ended")
        assertEquals(1, calls.get(), "the listener was told once")

        target.runFirstPass()
        assertEquals(1, calls.get(), "a second call runs nothing and tells nobody again")
    }

    // Q-068-11: architecture.md 7.5 — a token account that is not a known vault is ignored.
    @Test
    fun `Q-068-11 7_5 a token account from getTokenAccountsByOwner that is not a known vault is ignored`() {
        val usdc = mint(6)
        putMint(BalanceReader.WRAPPED_SOL, 9)
        val pool = ammPool(usdc, BalanceReader.WRAPPED_SOL, 20_000_000_000L, 200_000_000_000L)
        // One more token account of the AMM vault authority and USDC that belongs to no registry pool.
        val stranger = key()
        putVault(stranger, usdc, AMM_AUTHORITY, 777_000_000_000L)

        val target = newReader(listOf(usdc))
        target.runFirstPass()

        assertTrue(recording.vaultScans.any { it.first == AMM_AUTHORITY.toBase58() && it.second == usdc.toBase58() })
        assertFalse(countRequested(stranger) > 0, "an unknown token account is never read through getMultipleAccounts")
        assertFalse(registry.contains(stranger), "an unknown token account is not added to the registry")
        assertEquals(BigInteger.valueOf(20_000_000_000L), amountsRead(pool.address).amountA)
        assertEquals(BigInteger.valueOf(200_000_000_000L), amountsRead(pool.address).amountB)
    }

    // Q-068-12: architecture.md 7.5 — mint data is read once per token, when a price first needs it.
    @Test
    fun `Q-068-12 7_5 mint data is read once per token when first needed`() {
        val usdc = mint(6)
        putMint(BalanceReader.WRAPPED_SOL, 9)
        ammPool(usdc, BalanceReader.WRAPPED_SOL, 20_000_000_000L, 200_000_000_000L)
        ammPool(usdc, BalanceReader.WRAPPED_SOL, 8_000_000_000L, 100_000_000_000L)

        val target = newReader(listOf(usdc))
        target.runFirstPass()

        assertEquals(1, countRequested(usdc), "the mint data of the anchor token is read once")
        assertEquals(1, countRequested(BalanceReader.WRAPPED_SOL), "the mint data of wrapped SOL is read once")
        assertTrue(tokenData.isKnown(usdc))
        assertTrue(tokenData.isKnown(BalanceReader.WRAPPED_SOL))
        assertEquals(6, tokenData.decimalsOf(usdc))
        assertEquals(9, tokenData.decimalsOf(BalanceReader.WRAPPED_SOL))
    }

    // Q-068-13: architecture.md 7.3 step 4, 7.5 — a new pool gets a liquidity check.
    @Test
    fun `Q-068-13 7_3 a new pool gets a liquidity check`() {
        val usdc = mint(6)
        putMint(BalanceReader.WRAPPED_SOL, 9)
        ammPool(usdc, BalanceReader.WRAPPED_SOL, 20_000_000_000L, 200_000_000_000L)
        val target = newReader(listOf(usdc))
        target.runFirstPass()

        // Discovery finds a new pool after the first pass and gives it to the reader.
        val newPool = ammPool(usdc, BalanceReader.WRAPPED_SOL, 50_000_000_000L, 100_000_000_000L)
        recording.multipleAccounts.clear()
        target.onNewPools(listOf(newPool.keys(RaydiumAmmAdapter(Network.MAINNET).dexName)))
        // SOLANADEXA-104: the new pool's check is kept and sent with the next 5 s send (architecture.md 7.5).
        waitFor("the new pool's check is due") { target.isCheckDue(newPool.address) }
        clock.moveBy(Duration.ofSeconds(5))
        target.sendChecks()

        waitFor("the check reads the new pool's priced vaults") {
            amountsRead(newPool.address).amountA == BigInteger.valueOf(50_000_000_000L)
        }
        assertTrue(countRequested(newPool.vaultA) > 0, "the new pool's priced vault is read")
        assertTrue(countRequested(newPool.vaultB) > 0, "the new pool's other priced vault is read")
        assertEquals(BigInteger.valueOf(100_000_000_000L), amountsRead(newPool.address).amountB)
    }

    // ---- Helpers of the scenarios ----

    private fun savedPools(target: IndexStore): List<StoredPool> {
        val out = ArrayList<StoredPool>()
        target.loadPools { out.add(it) }
        return out
    }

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
        val vaultScans = CopyOnWriteArrayList<Pair<String, String>>()

        override fun getMultipleAccounts(
            addresses: List<String>,
            dataSlice: DataSlice?,
        ): MultipleAccountsResult {
            multipleAccounts.add(addresses.toList())
            return inner.getMultipleAccounts(addresses, dataSlice)
        }

        override fun getTokenAccountsByOwner(
            owner: String,
            mint: String,
            dataSlice: DataSlice?,
            consumer: ScanConsumer,
        ): Long {
            vaultScans.add(owner to mint)
            return inner.getTokenAccountsByOwner(owner, mint, dataSlice, consumer)
        }
    }

    /** An in-memory store that records every write call the saver makes. */
    private class RecordingStore : IndexStore {
        private val inner = InMemoryIndexStore()
        val writes = CopyOnWriteArrayList<String>()

        override fun loadPools(consumer: (StoredPool) -> Unit) = inner.loadPools(consumer)

        override fun loadTokens(): List<StoredToken> = inner.loadTokens()

        override fun savePools(pools: Collection<StoredPool>) {
            writes.add("savePools")
            inner.savePools(pools)
        }

        override fun removePools(addresses: Collection<Pubkey>) {
            writes.add("removePools")
            inner.removePools(addresses)
        }

        override fun saveAmounts(updates: Collection<AmountUpdate>) {
            writes.add("saveAmounts")
            inner.saveAmounts(updates)
        }

        override fun setIndexed(
            addresses: Collection<Pubkey>,
            indexed: Boolean,
        ) {
            writes.add("setIndexed")
            inner.setIndexed(addresses, indexed)
        }

        override fun saveTokens(tokens: Collection<StoredToken>) {
            writes.add("saveTokens")
            inner.saveTokens(tokens)
        }

        override fun getState(key: String): String? = inner.getState(key)

        override fun setState(
            key: String,
            value: String,
        ) {
            writes.add("setState")
            inner.setState(key, value)
        }
    }

    private companion object {
        val AMM_AUTHORITY: Pubkey = Pubkey.fromBase58("5Q544fKrFoe6tsEbD7S8EmxGTJYAKtTVhAW5Q5pge4j1")
        val CPMM_AUTHORITY: Pubkey = Pubkey.fromBase58("GpMZbSM2GgvTKHJirzeGfMFoaZ8UR2X7F4v8vHTvxFbL")

        val CPMM_TAG: ByteArray =
            byteArrayOf(0xf7.toByte(), 0xed.toByte(), 0xe3.toByte(), 0xf5.toByte(), 0xd7.toByte(), 0xc3.toByte(), 0xde.toByte(), 0x46)

        const val CLMM_MINT_0 = 73
        const val CLMM_MINT_1 = 105
        const val CLMM_VAULT_0 = 137
        const val CLMM_VAULT_1 = 169
    }
}
