package dexagg.solana.indexer.balance

import dexagg.solana.dex.keys.Network
import dexagg.solana.dex.keys.NetworkAddresses
import dexagg.solana.dex.keys.ProgramIds
import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.pool.DexAdapter
import dexagg.solana.dex.pool.DexAdapters
import dexagg.solana.dex.pool.PoolKeys
import dexagg.solana.dex.raydium.amm.RaydiumAmmAdapter
import dexagg.solana.dex.raydium.clmm.RaydiumClmmAdapter
import dexagg.solana.dex.raydium.cpmm.RaydiumCpmmAdapter
import dexagg.solana.indexer.price.PriceRunner
import dexagg.solana.indexer.read.ReadQueue
import dexagg.solana.indexer.registry.PoolRegistry
import dexagg.solana.indexer.store.InMemoryIndexStore
import dexagg.solana.indexer.store.Saver
import dexagg.solana.indexer.store.StoredPool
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
import dexagg.testsupport.fakerpc.FakeRpcMode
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
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A clock the test moves by hand (technical standards 8). */
private class MovableClock(
    start: Instant,
) : Clock() {
    @Volatile
    var now: Instant = start

    override fun getZone(): ZoneId = ZoneOffset.UTC

    override fun withZone(zone: ZoneId?): Clock = this

    override fun instant(): Instant = now

    fun advance(by: Duration) {
        now = now.plus(by)
    }
}

/** An RPC that remembers which account reads the balance reader asked for. */
private class RecordingRpc(
    private val inner: SolanaRpc,
) : SolanaRpc by inner {
    val multipleAccounts = CopyOnWriteArrayList<List<String>>()
    val slices = CopyOnWriteArrayList<DataSlice?>()
    val vaultScans = CopyOnWriteArrayList<Pair<String, String>>()

    override fun getMultipleAccounts(
        addresses: List<String>,
        dataSlice: DataSlice?,
    ): MultipleAccountsResult {
        multipleAccounts.add(addresses)
        slices.add(dataSlice)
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

/**
 * Integration tests of the balance reader (SOLANADEXA-68): the fake RPC server (HTTP and stream), the in-memory
 * [InMemoryIndexStore] with the [Saver], and a moved clock.
 */
class BalanceReaderIntegrationTest {
    private val adapters: List<DexAdapter> =
        listOf(RaydiumAmmAdapter(Network.MAINNET), RaydiumCpmmAdapter(Network.MAINNET), RaydiumClmmAdapter(Network.MAINNET))
    private val now = Instant.parse("2026-11-03T12:00:00Z")
    private val clock = MovableClock(now)
    private lateinit var server: FakeRpcServer
    private lateinit var client: SolanaRpcClient
    private lateinit var recording: RecordingRpc
    private lateinit var store: InMemoryIndexStore
    private lateinit var registry: PoolRegistry
    private lateinit var saver: Saver
    private lateinit var tokenData: TokenData
    private lateinit var runner: PriceRunner
    private lateinit var queue: ReadQueue
    private var reader: BalanceReader? = null
    private var stream: StreamPool? = null
    private var next = 1L
    private val poolAccounts = HashMap<Pubkey, FakeAccount>()

    private val usdtMint = key()
    private val ammAuthority = Pubkey.fromBase58("5Q544fKrFoe6tsEbD7S8EmxGTJYAKtTVhAW5Q5pge4j1")
    private val cpmmAuthority = Pubkey.fromBase58("GpMZbSM2GgvTKHJirzeGfMFoaZ8UR2X7F4v8vHTvxFbL")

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

    private fun newReader(
        anchors: List<Pubkey>,
        limit: String = "10000",
        checkInterval: Duration = Duration.ofSeconds(60),
        sweepTime: Duration = Duration.ofHours(24),
        sweepTick: Duration = Duration.ofMillis(100),
        dexAdapters: List<DexAdapter> = adapters,
        network: Network = Network.MAINNET,
    ): BalanceReader {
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
            dexAdapters,
            anchors,
            sweepTime,
            checkInterval,
            sweepTick,
            network = network,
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
        // PoolState: vault 0 at 72, vault 1 at 104, mint 0 at 168, mint 1 at 200; fees and status 0.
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
        // A real mainnet CLMM PoolState fixture; only the keys are replaced with the test keys.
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

    private class TestPool(
        val address: Pubkey,
        val mintA: Pubkey,
        val mintB: Pubkey,
        val vaultA: Pubkey,
        val vaultB: Pubkey,
    )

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
        poolAccounts[address] = account
        putVault(vaultA, mintA, ammAuthority, amountA)
        putVault(vaultB, mintB, ammAuthority, amountB)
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
        poolAccounts[address] = account
        putVault(vaultA, mintA, cpmmAuthority, amountA)
        putVault(vaultB, mintB, cpmmAuthority, amountB)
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
        poolAccounts[address] = account
        // A CLMM pool owns its vaults, so they come from getMultipleAccounts (architecture.md 7.5).
        putVault(vaultA, mintA, address, amountA)
        putVault(vaultB, mintB, address, amountB)
        registry.add(PoolKeys(address, RaydiumClmmAdapter(Network.MAINNET).dexName, mintA, mintB, vaultA, vaultB))
        saver.noteNewPools(listOf(address))
        return TestPool(address, mintA, mintB, vaultA, vaultB)
    }

    /** Moves the clock over one whole sweep time, in [SWEEP_TICKS] steps, and steps the sweep each time. */
    private fun runSweep(
        reader: BalanceReader,
        sweepTime: Duration,
    ) {
        val tick = sweepTime.dividedBy(SWEEP_TICKS.toLong())
        repeat(SWEEP_TICKS) {
            clock.advance(tick)
            reader.sweepTick()
        }
    }

    private fun waitFor(
        what: String,
        condition: () -> Boolean,
    ) {
        val limit = System.nanoTime() + Duration.ofSeconds(15).toNanos()
        while (!condition()) {
            check(System.nanoTime() < limit) { "Waited too long for: $what" }
            Thread.onSpinWait()
            Thread.sleep(2)
        }
    }

    // ---- Tests ----

    @Test
    fun `F-11 AC 2 F-11 AC 7 the first pass indexes exactly the pools above the limit and reads no unpriced vault`() {
        val usdc = mint(6)
        putMint(BalanceReader.WRAPPED_SOL, 9)
        val unknown = mint(6)
        val unknown2 = mint(6)
        val unknown3 = mint(6)

        val p1 = ammPool(usdc, BalanceReader.WRAPPED_SOL, 20_000_000_000L, 200_000_000_000L)
        val p2 = ammPool(usdc, BalanceReader.WRAPPED_SOL, 5_000_000_000L, 50_000_000_000L)
        val p3 = ammPool(usdc, unknown, 15_000_000_000L, 1_000_000L)
        val p4 = ammPool(unknown2, unknown3, 1_000_000L, 2_000_000L)
        val p5 = cpmmPool(usdc, BalanceReader.WRAPPED_SOL, 8_000_000_000L, 100_000_000_000L)

        val reader = newReader(listOf(usdc, usdtMint))
        reader.runFirstPass()

        assertTrue(reader.isFirstPassEnded)
        assertTrue(registry.get(p1.address)!!.indexed, "P1 is above the limit")
        assertFalse(registry.get(p2.address)!!.indexed, "P2 is at the limit")
        assertTrue(registry.get(p3.address)!!.indexed, "P3 holds 15,000 USD of USDC")
        assertFalse(registry.get(p4.address)!!.indexed, "P4 has no priced token")
        assertTrue(registry.get(p5.address)!!.indexed, "P5 is above the limit")

        val saved = registry.get(p1.address)!!
        assertEquals(BigInteger.valueOf(20_000_000_000L), saved.amountA)
        assertEquals(BigInteger.valueOf(200_000_000_000L), saved.amountB)
        assertEquals(now, saved.amountsReadAt)
        assertNotNull(saved.spotPrice, "P1 is a price source")
        assertNull(registry.get(p3.address)!!.amountB, "the vault of the unpriced token is not read")

        val asked = recording.multipleAccounts.flatten().toSet()
        assertFalse(p3.vaultB.toBase58() in asked, "F-11 AC 7: the unpriced vault of P3 is never read")
        assertFalse(p4.vaultA.toBase58() in asked, "F-11 AC 7: the unpriced vault of P4 is never read")
        assertFalse(p4.vaultB.toBase58() in asked, "F-11 AC 7: the unpriced vault of P4 is never read")

        // The first pass scans the token accounts of wrapped SOL and the given anchors for the two authorities.
        assertEquals(
            setOf(usdc, usdtMint, BalanceReader.WRAPPED_SOL).map { it.toBase58() }.toSet(),
            recording.vaultScans.map { it.second }.toSet(),
        )
        assertEquals(setOf(ammAuthority.toBase58(), cpmmAuthority.toBase58()), recording.vaultScans.map { it.first }.toSet())
        assertEquals(6, recording.vaultScans.size)

        // F-11 AC 11: only RPC provider calls.
        assertEquals(setOf("getMultipleAccounts", "getTokenAccountsByOwner"), server.requestCounts().keys)

        // The reader wrote nothing to the store itself; the saver writes the amounts and the mint data.
        assertEquals(0, mutableListOf<Any>().also { list -> store.loadPools { list.add(it) } }.size)
        assertTrue(saver.flush())
        val tokens = store.loadTokens().associateBy { it.mint }
        assertEquals(6, tokens.getValue(usdc).decimals)
        assertEquals(ProgramIds.SPL_TOKEN, tokens.getValue(usdc).tokenProgram)
        assertEquals(9, tokens.getValue(BalanceReader.WRAPPED_SOL).decimals)
        val savedPools = mutableListOf<StoredPool>()
        store.loadPools { savedPools.add(it) }
        val storedP1 = savedPools.single { it.address == p1.address }
        assertEquals(saved.amountA, storedP1.amountA)
        assertEquals(saved.amountB, storedP1.amountB)
        assertEquals(now, storedP1.amountsReadAt)
        assertTrue(storedP1.indexed)
    }

    @Test
    fun `F-11 AC 4 a stream change of the pool account adds a pool above the limit and removes it below`() {
        val usdc = mint(6)
        putMint(BalanceReader.WRAPPED_SOL, 9)
        val p1 = ammPool(usdc, BalanceReader.WRAPPED_SOL, 20_000_000_000L, 200_000_000_000L)
        val p2 = ammPool(usdc, BalanceReader.WRAPPED_SOL, 5_000_000_000L, 50_000_000_000L)

        val reader = newReader(listOf(usdc, usdtMint))
        reader.runFirstPass()
        assertTrue(registry.get(p1.address)!!.indexed)
        assertFalse(registry.get(p2.address)!!.indexed)

        startStream(reader)
        server.setSlotTicks(20)
        waitFor("the stream is live") { stream!!.status(Instant.now()).isNotEmpty() }

        // The vault is raised above the limit, and the pool account changes on the stream.
        putVault(p2.vaultA, usdc, ammAuthority, 50_000_000_000L)
        server.slot = 500
        server.putAccount(ammAccount(p2.address, usdc, BalanceReader.WRAPPED_SOL, p2.vaultA, p2.vaultB))
        waitFor("the stream change is due") { reader.isCheckDue(p2.address) }
        clock.advance(Duration.ofSeconds(5))
        reader.sendChecks()
        waitFor("the check read the raised amount") {
            registry.get(p2.address)!!.amountA == BigInteger.valueOf(50_000_000_000L)
        }
        runner.runOnce()
        assertTrue(registry.get(p2.address)!!.indexed, "the pool joined the indexed set")

        // One check gap later the vault falls below the limit, and the pool account changes again.
        clock.advance(Duration.ofSeconds(60))
        putVault(p2.vaultA, usdc, ammAuthority, 1_000_000_000L)
        server.slot = 600
        server.putAccount(ammAccount(p2.address, usdc, BalanceReader.WRAPPED_SOL, p2.vaultA, p2.vaultB))
        waitFor("the stream change is due again") { reader.isCheckDue(p2.address) }
        clock.advance(Duration.ofSeconds(5))
        reader.sendChecks()
        waitFor("the check read the lower amount") {
            registry.get(p2.address)!!.amountA == BigInteger.valueOf(1_000_000_000L)
        }
        runner.runOnce()
        assertFalse(registry.get(p2.address)!!.indexed, "the pool left the indexed set")
    }

    @Test
    fun `a pool gets at most one liquidity check per 60 s however many changes come`() {
        val usdc = mint(6)
        putMint(BalanceReader.WRAPPED_SOL, 9)
        val p1 = ammPool(usdc, BalanceReader.WRAPPED_SOL, 20_000_000_000L, 200_000_000_000L)
        val reader = newReader(listOf(usdc, usdtMint))
        reader.runFirstPass()
        recording.multipleAccounts.clear()

        val poolAccount = streamAccountOf(p1.address)
        putVault(p1.vaultA, usdc, ammAuthority, 21_000_000_000L)
        repeat(3) { reader.onPoolChanged(p1.address, poolAccount) }
        clock.advance(Duration.ofSeconds(5))
        reader.sendChecks()
        waitFor("the first check") { registry.get(p1.address)!!.amountA == BigInteger.valueOf(21_000_000_000L) }
        assertEquals(1, countVaultReads(p1.vaultA), "one check in the 60 s gap")

        // More changes inside the 60 s gap keep the one check, and none goes out.
        repeat(3) {
            clock.advance(Duration.ofSeconds(16))
            reader.onPoolChanged(p1.address, poolAccount)
            reader.sendChecks()
        }
        assertEquals(1, countVaultReads(p1.vaultA), "the kept check is not sent before the gap ends")

        clock.advance(Duration.ofSeconds(60))
        putVault(p1.vaultA, usdc, ammAuthority, 22_000_000_000L)
        reader.onPoolChanged(p1.address, poolAccount)
        clock.advance(Duration.ofSeconds(5))
        reader.sendChecks()
        waitFor("the second check") { registry.get(p1.address)!!.amountA == BigInteger.valueOf(22_000_000_000L) }
        assertEquals(2, countVaultReads(p1.vaultA), "a change after the gap gives one more check")
    }

    @Test
    fun `F-11 AC 4 a kept check of a stream change is made at 60 s and the next price round indexes the pool`() {
        val usdc = mint(6)
        putMint(BalanceReader.WRAPPED_SOL, 9)
        // Below the limit: 5,000 USD of USDC.
        val p = ammPool(usdc, BalanceReader.WRAPPED_SOL, 5_000_000_000L, 50_000_000_000L)

        val reader = newReader(listOf(usdc, usdtMint))
        reader.runFirstPass()
        assertFalse(registry.get(p.address)!!.indexed)
        recording.multipleAccounts.clear()

        // A check at t = 0 s sets the pool's last check.
        putVault(p.vaultA, usdc, ammAuthority, 4_000_000_000L)
        reader.onPoolChanged(p.address, streamAccountOf(p.address))
        assertEquals(1, reader.sendChecks(), "the first check is due")
        waitFor("the check at t = 0 s is applied") {
            registry.get(p.address)!!.amountA == BigInteger.valueOf(4_000_000_000L)
        }
        assertEquals(now, clock.instant())
        recording.multipleAccounts.clear()

        startStream(reader)
        server.setSlotTicks(20)
        waitFor("the stream is live") { stream!!.status(Instant.now()).isNotEmpty() }

        // At t = 30 s the vault is raised above the limit and the pool account changes on the stream.
        clock.advance(Duration.ofSeconds(30))
        putVault(p.vaultA, usdc, ammAuthority, 50_000_000_000L)
        server.slot = 500
        server.putAccount(ammAccount(p.address, usdc, BalanceReader.WRAPPED_SOL, p.vaultA, p.vaultB))
        waitFor("the stream change is due") { reader.isCheckDue(p.address) }

        // No read goes out before t = 60 s.
        while (clock.instant().isBefore(now.plusSeconds(55))) {
            clock.advance(Duration.ofSeconds(5))
            assertEquals(0, reader.sendChecks(), "no check before the 60 s end")
        }
        clock.advance(Duration.ofSeconds(5))
        assertEquals(now.plusSeconds(60), clock.instant())
        assertEquals(0, recording.multipleAccounts.size, "no check read went out before the 60 s end")

        // The kept check goes out at t = 60 s, and the next price round indexes the pool.
        assertEquals(1, reader.sendChecks(), "the kept check is sent at t = 60 s")
        waitFor("the kept check is made") { registry.get(p.address)!!.amountA == BigInteger.valueOf(50_000_000_000L) }
        waitFor("exactly one check after the 60 s end") { countVaultReads(p.vaultA) == 1 }
        runner.runOnce()
        assertTrue(registry.get(p.address)!!.indexed, "the next price round adds the pool")
    }

    @Test
    fun `7_5 changes at 10 s and 30 s give no read before 60 s and exactly one in 60 to 65 s`() {
        val usdc = mint(6)
        putMint(BalanceReader.WRAPPED_SOL, 9)
        val p = ammPool(usdc, BalanceReader.WRAPPED_SOL, 5_000_000_000L, 50_000_000_000L)

        val reader = newReader(listOf(usdc, usdtMint))
        reader.runFirstPass()
        // A check at t = 0 s. Its sentinel amount proves that the read of this check is done before the vault changes.
        putVault(p.vaultA, usdc, ammAuthority, 4_000_000_000L)
        reader.onPoolChanged(p.address, streamAccountOf(p.address))
        assertEquals(1, reader.sendChecks(), "the first check is due")
        waitFor("the check at t = 0 s is applied") {
            registry.get(p.address)!!.amountA == BigInteger.valueOf(4_000_000_000L)
        }
        recording.multipleAccounts.clear()

        clock.advance(Duration.ofSeconds(10))
        putVault(p.vaultA, usdc, ammAuthority, 2_000_000_000L)
        reader.onPoolChanged(p.address, streamAccountOf(p.address))
        assertEquals(0, reader.sendChecks(), "no read at t = 10 s")

        clock.advance(Duration.ofSeconds(20))
        putVault(p.vaultA, usdc, ammAuthority, 3_000_000_000L)
        reader.onPoolChanged(p.address, streamAccountOf(p.address))
        assertEquals(0, reader.sendChecks(), "no read at t = 30 s")

        clock.advance(Duration.ofSeconds(25))
        assertEquals(0, reader.sendChecks(), "no read at t = 55 s")
        assertEquals(0, recording.multipleAccounts.size, "no call went out before the 60 s end")

        clock.advance(Duration.ofSeconds(5))
        assertEquals(1, reader.sendChecks(), "the kept check is sent at t = 60 s")
        waitFor("the kept check is made at t = 60 s") {
            registry.get(p.address)!!.amountA == BigInteger.valueOf(3_000_000_000L)
        }
        waitFor("exactly one read between t = 60 s and t = 65 s") { countVaultReads(p.vaultA) == 1 }

        clock.advance(Duration.ofSeconds(5))
        assertEquals(0, reader.sendChecks(), "no read at t = 65 s without a new change")

        // No new change: no new read, however long the reader runs.
        clock.advance(Duration.ofMinutes(5))
        assertEquals(0, reader.sendChecks(), "no read follows without a new change")
        assertEquals(1, countVaultReads(p.vaultA))
    }

    @Test
    fun `7_5 the first change after a quiet time gives its read within 5 s`() {
        val usdc = mint(6)
        putMint(BalanceReader.WRAPPED_SOL, 9)
        val p = ammPool(usdc, BalanceReader.WRAPPED_SOL, 20_000_000_000L, 200_000_000_000L)

        val reader = newReader(listOf(usdc, usdtMint))
        reader.runFirstPass()
        recording.multipleAccounts.clear()

        putVault(p.vaultA, usdc, ammAuthority, 21_000_000_000L)
        reader.onPoolChanged(p.address, streamAccountOf(p.address))
        assertEquals(0, countVaultReads(p.vaultA), "nothing goes out between the 5 s sends")

        clock.advance(Duration.ofSeconds(5))
        reader.sendChecks()
        waitFor("the check within 5 s") { registry.get(p.address)!!.amountA == BigInteger.valueOf(21_000_000_000L) }
        assertEquals(1, countVaultReads(p.vaultA))
    }

    @Test
    fun `7_5 changes of 30 pools within 5 s give one getMultipleAccounts call of 60 addresses`() {
        val usdc = mint(6)
        putMint(BalanceReader.WRAPPED_SOL, 9)
        val pools = (1..30).map { ammPool(usdc, BalanceReader.WRAPPED_SOL, 20_000_000_000L, 200_000_000_000L) }

        val reader = newReader(listOf(usdc, usdtMint))
        reader.runFirstPass()
        recording.multipleAccounts.clear()

        for (pool in pools) reader.onPoolChanged(pool.address, streamAccountOf(pool.address))
        clock.advance(Duration.ofSeconds(5))
        reader.sendChecks()

        val vaults = pools.flatMap { listOf(it.vaultA.toBase58(), it.vaultB.toBase58()) }.toSet()
        waitFor("the checks went out together") {
            recording.multipleAccounts
                .flatten()
                .toSet()
                .containsAll(vaults)
        }
        assertEquals(1, recording.multipleAccounts.size, "one call for the 30 pools, not 30")
        assertEquals(60, recording.multipleAccounts.single().size, "the call holds the priced vaults of all 30 pools")
    }

    @Test
    fun `the sweep spreads its calls over the sweep time and scans the token accounts once per sweep`() {
        val usdc = mint(6)
        putMint(BalanceReader.WRAPPED_SOL, 9)
        val source1 = ammPool(usdc, BalanceReader.WRAPPED_SOL, 20_000_000_000L, 200_000_000_000L)
        val source2 = ammPool(usdc, BalanceReader.WRAPPED_SOL, 5_000_000_000L, 50_000_000_000L)
        val reader = newReader(listOf(usdc, usdtMint), sweepTime = Duration.ofSeconds(8), sweepTick = Duration.ofMillis(100))
        reader.runFirstPass()
        recording.vaultScans.clear()
        recording.multipleAccounts.clear()

        // The AMM v4 vaults come from the token-account scans, so the sweep has one call: the two price source accounts.
        repeat(39) {
            clock.advance(Duration.ofMillis(100))
            assertTrue(reader.sweepTick() <= 1, "no tick sends more than the even rate plus one")
        }
        assertEquals(6, recording.vaultScans.size, "the token-account calls of the first pass run once per sweep")
        waitFor("the pool accounts of the price sources are read") {
            recording.multipleAccounts.flatten().contains(source1.address.toBase58()) &&
                recording.multipleAccounts.flatten().contains(source2.address.toBase58())
        }
        assertEquals(listOf(2), recording.multipleAccounts.map { it.size }, "one call holds the two price source accounts")

        // A full sweep time later the next sweep scans the token accounts again.
        repeat(50) {
            clock.advance(Duration.ofMillis(100))
            reader.sweepTick()
        }
        assertEquals(12, recording.vaultScans.size)
    }

    @Test
    fun `7_5 the sweep reads each vault once and leaves the AMM and CPMM anchor vaults to the token-account calls`() {
        val usdc = mint(6)
        putMint(BalanceReader.WRAPPED_SOL, 9)
        val tokenX = mint(6)
        // Two concentrated pools price wrapped SOL and tokenX.
        val clmmAnchor = clmmPool(usdc, BalanceReader.WRAPPED_SOL, 30_000_000_000L, 30_000_000_000L)
        clmmPool(usdc, tokenX, 30_000_000_000L, 1_000_000L)
        val ammAnchor = ammPool(usdc, BalanceReader.WRAPPED_SOL, 20_000_000_000L, 200_000_000_000L)
        val cpmmAnchor = cpmmPool(usdc, BalanceReader.WRAPPED_SOL, 20_000_000_000L, 200_000_000_000L)
        val ammX = ammPool(tokenX, BalanceReader.WRAPPED_SOL, 5_000_000_000L, 3_000_000_000L)

        val reader = newReader(listOf(usdc, usdtMint), sweepTime = Duration.ofHours(1))
        reader.runFirstPass()
        assertNotNull(registry.get(ammX.address)!!.amountA, "tokenX has a price in the first pass")
        recording.multipleAccounts.clear()
        recording.vaultScans.clear()

        clock.advance(Duration.ofHours(1))
        runSweep(reader, Duration.ofHours(1))

        waitFor("the sweep's getMultipleAccounts calls went out") {
            recording.multipleAccounts.flatten().contains(clmmAnchor.vaultA.toBase58())
        }
        val readBySweep = recording.multipleAccounts.flatten().toSet()
        for (vault in listOf(ammAnchor.vaultA, ammAnchor.vaultB, cpmmAnchor.vaultA, cpmmAnchor.vaultB)) {
            assertFalse(readBySweep.contains(vault.toBase58()), "an AMM or CPMM anchor vault is not read with gMA in the sweep")
        }
        assertTrue(readBySweep.contains(clmmAnchor.vaultA.toBase58()), "a CLMM vault of wrapped SOL is read with gMA")
        assertTrue(readBySweep.contains(clmmAnchor.vaultB.toBase58()), "a CLMM vault of the anchor is read with gMA")
        assertTrue(readBySweep.contains(ammX.vaultA.toBase58()), "an AMM v4 vault of another priced token is read with gMA")
        assertFalse(readBySweep.contains(ammX.vaultB.toBase58()), "the AMM v4 vault of wrapped SOL is not read with gMA")

        // Each left-out vault is read once by the sweep's token-account calls, with the sweep's read time.
        assertEquals(6, recording.vaultScans.size, "one token-account call per authority and mint")
        waitFor("the token-account calls applied their amounts") {
            registry.get(ammAnchor.address)!!.amountsReadAt?.isAfter(now) == true &&
                registry.get(cpmmAnchor.address)!!.amountsReadAt?.isAfter(now) == true
        }
        assertEquals(BigInteger.valueOf(200_000_000_000L), registry.get(ammAnchor.address)!!.amountB)
        assertEquals(BigInteger.valueOf(200_000_000_000L), registry.get(cpmmAnchor.address)!!.amountB)
    }

    @Test
    fun `7_6 the sweep sends full calls of 100 addresses at the even rate`() {
        val usdc = mint(6)
        putMint(BalanceReader.WRAPPED_SOL, 9)
        val tokenX = mint(6)
        repeat(110) { clmmPool(usdc, tokenX, 30_000_000_000L, 1_000_000L) }

        val sweepTime = Duration.ofSeconds(1)
        val tick = Duration.ofMillis(20)
        val reader = newReader(listOf(usdc, usdtMint), sweepTime = sweepTime, sweepTick = tick)
        reader.runFirstPass()
        assertEquals(110, registry.priceSourceCount, "every concentrated pool is a price source")
        recording.multipleAccounts.clear()
        recording.slices.clear()

        // 220 vault reads and 110 pool accounts: 3 vault calls and 2 pool-account calls.
        val plannedCalls = 5
        var sent = 0
        repeat(50) { index ->
            clock.advance(tick)
            sent += reader.sweepTick()
            val even = plannedCalls.toDouble() * (index * tick.toMillis()).toDouble() / sweepTime.toMillis().toDouble()
            val allowed = kotlin.math.floor(even).toInt() + 1
            assertTrue(sent <= allowed, "tick $index sent $sent calls, more than one above the even rate ($allowed)")
        }
        assertEquals(plannedCalls, sent, "the sweep sent every planned call")
        waitFor("the sweep's calls went out") { recording.multipleAccounts.size >= plannedCalls }

        val calls = recording.multipleAccounts.zip(recording.slices)
        val vaultCalls = calls.filter { it.second == DataSlice(64, 8) }.map { it.first.size }
        val accountCalls = calls.filter { it.second == null }.map { it.first.size }
        assertEquals(listOf(100, 100, 20), vaultCalls, "only the last vault call of the sweep holds fewer")
        assertEquals(listOf(100, 10), accountCalls, "only the last pool-account call of the sweep holds fewer")
    }

    @Test
    fun `7_5 a failed token-account call is tried again after one minute of the clock`() {
        val usdc = mint(6)
        putMint(BalanceReader.WRAPPED_SOL, 9)
        ammPool(usdc, BalanceReader.WRAPPED_SOL, 20_000_000_000L, 200_000_000_000L)
        server.mode = FakeRpcMode.DOWN

        val reader = newReader(listOf(usdc, usdtMint))
        val firstPass = Thread { reader.runFirstPass() }
        firstPass.start()
        waitFor("the first token-account call was tried") { server.requestCount("getTokenAccountsByOwner") >= 1 }
        server.mode = FakeRpcMode.UP
        val attempts = server.requestCount("getTokenAccountsByOwner")

        // The retry comes from the moved clock, not from real time: it waits while the clock stands still.
        Thread.sleep(300)
        assertEquals(attempts, server.requestCount("getTokenAccountsByOwner"), "no retry before the clock moved")
        assertFalse(reader.isFirstPassEnded, "the first pass waits for its call")

        clock.advance(Duration.ofSeconds(59))
        Thread.sleep(300)
        assertEquals(attempts, server.requestCount("getTokenAccountsByOwner"), "no retry before one minute passed")

        clock.advance(Duration.ofSeconds(1))
        firstPass.join(15_000)
        assertFalse(firstPass.isAlive, "the first pass ends once its call worked")
        assertTrue(reader.isFirstPassEnded)
        assertTrue(server.requestCount("getTokenAccountsByOwner") > attempts, "the failed call was tried again")
    }

    @Test
    fun `7_5 stop during the retry wait lets the first pass return`() {
        val usdc = mint(6)
        putMint(BalanceReader.WRAPPED_SOL, 9)
        ammPool(usdc, BalanceReader.WRAPPED_SOL, 20_000_000_000L, 200_000_000_000L)
        server.mode = FakeRpcMode.DOWN

        val reader = newReader(listOf(usdc, usdtMint))
        val firstPass = Thread { reader.runFirstPass() }
        firstPass.start()
        waitFor("the first token-account call was tried") { server.requestCount("getTokenAccountsByOwner") >= 1 }

        reader.stop()
        firstPass.join(5_000)
        assertFalse(firstPass.isAlive, "stop ends the wait of the first pass")
        assertFalse(reader.isFirstPassEnded, "a stopped first pass does not count as ended")
    }

    @Test
    fun `7_5 stop during the sweep's scan retry sends no getMultipleAccounts call`() {
        val usdc = mint(6)
        putMint(BalanceReader.WRAPPED_SOL, 9)
        ammPool(usdc, BalanceReader.WRAPPED_SOL, 20_000_000_000L, 200_000_000_000L)
        // A CLMM vault of wrapped SOL: the sweep reads it with gMA, so the tick has a call to send after its scans.
        clmmPool(usdc, BalanceReader.WRAPPED_SOL, 30_000_000_000L, 30_000_000_000L)
        server.mode = FakeRpcMode.DOWN

        val reader = newReader(listOf(usdc, usdtMint))
        recording.multipleAccounts.clear()
        var result: Int? = null
        val sweep = Thread { result = reader.sweepTick() }
        sweep.start()
        waitFor("the sweep's token-account call was tried") { server.requestCount("getTokenAccountsByOwner") >= 1 }
        val before = recording.multipleAccounts.size

        reader.stop()
        sweep.join(5_000)
        assertFalse(sweep.isAlive, "stop ends the sweep's retry wait")
        assertEquals(0, result, "a sweep tick stopped during its scans returns 0")
        assertEquals(before, recording.multipleAccounts.size, "no getMultipleAccounts call goes out after stop")
    }

    @Test
    fun `the first pass and the sweep take their mints from the anchor list they are given`() {
        val custom = mint(6)
        val usdc = mint(6)
        putMint(BalanceReader.WRAPPED_SOL, 9)
        val customPool = ammPool(custom, BalanceReader.WRAPPED_SOL, 20_000_000_000L, 200_000_000_000L)
        val usdcPool = ammPool(usdc, BalanceReader.WRAPPED_SOL, 30_000_000_000L, 50_000_000_000L)

        val reader = newReader(listOf(custom))
        reader.runFirstPass()

        assertEquals(
            setOf(custom.toBase58(), BalanceReader.WRAPPED_SOL.toBase58()),
            recording.vaultScans.map { it.second }.toSet(),
            "no fixed USDC or USDT mint is used",
        )
        assertTrue(registry.get(customPool.address)!!.indexed)
        // USDC is not an anchor here, so its vault is never read and it counts 0 USD.
        assertFalse(recording.multipleAccounts.flatten().contains(usdcPool.vaultA.toBase58()))
        assertNull(registry.get(usdcPool.address)!!.amountA)
        assertFalse(registry.get(usdcPool.address)!!.indexed)

        // The sweep scans the same mints, not a fixed USDC or USDT.
        recording.vaultScans.clear()
        clock.advance(Duration.ofHours(25))
        reader.sweepTick()
        assertEquals(
            setOf(custom.toBase58(), BalanceReader.WRAPPED_SOL.toBase58()),
            recording.vaultScans.map { it.second }.toSet(),
        )
    }

    @Test
    fun `13_2 the balance reader takes the vault authorities of the network it is given`() {
        val devnet = NetworkAddresses.DEVNET
        putMint(BalanceReader.WRAPPED_SOL, 9)

        val reader = newReader(emptyList(), dexAdapters = DexAdapters.of(Network.DEVNET), network = Network.DEVNET)
        reader.runFirstPass()

        assertEquals(
            setOf(
                devnet.raydiumAmmVaultAuthority.toBase58(),
                devnet.raydiumCpmmVaultAuthority.toBase58(),
            ),
            recording.vaultScans.map { it.first }.toSet(),
            "the token-account calls go to the devnet authorities, not the mainnet ones (architecture.md 13.2)",
        )
    }

    @Test
    fun `a token that gets a price for the first time has its vaults read in all pools`() {
        val usdc = mint(6)
        putMint(BalanceReader.WRAPPED_SOL, 9)
        val newToken = mint(6)
        // A concentrated pool prices the new token from its pool account alone.
        val source = clmmPool(usdc, newToken, 30_000_000_000L, 1_000_000L)
        // This AMM pool holds the new token too; its vault is read only after the token has a price.
        val amm = ammPool(usdc, newToken, 20_000_000_000L, 5_000_000_000L)

        val reader = newReader(listOf(usdc, usdtMint))
        reader.runFirstPass()

        assertNotNull(registry.get(source.address)!!.spotPrice, "the CLMM pool gives the spot price")
        assertEquals(BigInteger.valueOf(5_000_000_000L), registry.get(amm.address)!!.amountB)
        assertTrue(
            recording.multipleAccounts.flatten().contains(amm.vaultB.toBase58()),
            "the vault of the newly priced token is read in all pools",
        )
    }

    // ---- Helpers of the tests above ----

    private fun streamAccountOf(address: Pubkey): Account {
        val fake = checkNotNull(poolAccounts[address]) { "The pool account of $address is not known." }
        return Account(fake.owner, fake.lamports, fake.executable, fake.data)
    }

    private fun countVaultReads(vault: Pubkey): Int =
        recording.multipleAccounts.sumOf { addresses -> addresses.count { it == vault.toBase58() } }

    private fun startStream(reader: BalanceReader) {
        stream =
            StreamPool(
                listOf(StreamProvider("fake", RpcProviderKind.FREE, server.wsUrl)),
                listOf(ProgramSubscription(RaydiumAmmAdapter(Network.MAINNET).programId.toBase58(), listOf(AccountFilter.DataSize(752)))),
                { event ->
                    if (event is StreamEvent.AccountChanged) {
                        reader.onPoolChanged(Pubkey.fromBase58(event.address), event.account)
                    }
                },
                Clock.systemUTC(),
                Duration.ofSeconds(1),
                Duration.ofSeconds(30),
            ).also { it.start() }
    }

    private companion object {
        const val SWEEP_TICKS = 50
        val CPMM_TAG: ByteArray =
            byteArrayOf(0xf7.toByte(), 0xed.toByte(), 0xe3.toByte(), 0xf5.toByte(), 0xd7.toByte(), 0xc3.toByte(), 0xde.toByte(), 0x46)
        const val CLMM_MINT_0 = 73
        const val CLMM_MINT_1 = 105
        const val CLMM_VAULT_0 = 137
        const val CLMM_VAULT_1 = 169
    }
}
