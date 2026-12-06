package dexagg.solana.indexer.qa103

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
import dexagg.solana.indexer.price.PriceRunner
import dexagg.solana.indexer.read.ReadQueue
import dexagg.solana.indexer.registry.PoolRegistry
import dexagg.solana.indexer.registry.RegistryPool
import dexagg.solana.indexer.store.InMemoryIndexStore
import dexagg.solana.indexer.store.Saver
import dexagg.solana.rpc.Account
import dexagg.solana.rpc.DataSlice
import dexagg.solana.rpc.MultipleAccountsResult
import dexagg.solana.rpc.ScanConsumer
import dexagg.solana.rpc.SolanaRpc
import dexagg.solana.rpc.SolanaRpcClient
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
import kotlin.math.floor
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import dexagg.solana.dex.keys.Network

/**
 * QA acceptance tests of SOLANADEXA-103: the sweep reads each vault once, in full calls (architecture.md 7.5, 7.6).
 * Scenario IDs Q-103-n are the first word of each test name.
 *
 * Everything goes through the reader's public contract: the constructor, `runFirstPass`, `start`/`stop`, `sweepTick`,
 * the registry, and the `SolanaRpc` it is given. The RPC calls go to the fake RPC server; a recording wrapper around
 * the given `SolanaRpc` keeps the calls the reader made (the fake server's request log), and the clock is moved by hand.
 */
class Qa103BalanceReaderTest {
    private val now = Instant.parse("2026-11-17T10:00:00Z")
    private val clock = MovedClock(now)
    private val adapters: List<DexAdapter> = listOf(RaydiumAmmAdapter(Network.MAINNET), RaydiumCpmmAdapter(Network.MAINNET), RaydiumClmmAdapter(Network.MAINNET))

    private lateinit var server: FakeRpcServer
    private lateinit var client: SolanaRpcClient
    private lateinit var recording: RecordingRpc
    private lateinit var registry: PoolRegistry
    private lateinit var saver: Saver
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
        registry = PoolRegistry()
        saver = Saver(registry, InMemoryIndexStore(), clock)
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
        sweepTime: Duration = Duration.ofHours(24),
        sweepTick: Duration = Duration.ofMillis(100),
    ): BalanceReader {
        val saver = Saver(registry, InMemoryIndexStore(), clock)
        this.saver = saver
        val tokenData = TokenData(saver, clock)
        queue = ReadQueue(recording, clock)
        queue.start()
        runner =
            PriceRunner(
                registry,
                saver,
                clock,
                anchors.toSet(),
                BigDecimal("10000"),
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

    private fun readablePool(address: Pubkey): RegistryPool = checkNotNull(registry.get(address))

    private fun requestedAddresses(): List<String> = recording.multipleAccounts.flatMap { it.first }

    private fun callsFor(addresses: Int): Int = if (addresses <= 0) 0 else (addresses + 99) / 100

    /**
     * Moves the clock by [tick] and runs one sweep step until the sweep sent [plannedCalls] calls. The even rate
     * sends all its calls before the sweep time ends.
     */
    private fun driveSweep(
        target: BalanceReader,
        plannedCalls: Int,
        sweepTime: Duration,
        tick: Duration,
    ) {
        var sent = 0
        var elapsed = Duration.ZERO
        while (sent < plannedCalls) {
            check(elapsed < sweepTime) { "the sweep did not send its $plannedCalls calls within $sweepTime" }
            clock.moveBy(tick)
            elapsed = elapsed.plus(tick)
            sent += target.sweepTick()
        }
        assertEquals(plannedCalls, sent, "the sweep sends exactly its planned calls")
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

    /** Fails if the reader makes one more token-account call within [millis] of real time. */
    private fun assertStaysAt(
        attempts: Int,
        millis: Long,
        what: String,
    ) {
        val limit = System.nanoTime() + Duration.ofMillis(millis).toNanos()
        while (System.nanoTime() < limit) {
            check(recording.vaultScans.size == attempts) {
                "$what: a token-account call came without the clock moving one minute"
            }
            Thread.sleep(5)
        }
    }

    // ---- Q-103-1: each AMM v4 and CPMM vault of wrapped SOL and an anchor mint, once per sweep ----

    // Technical: in one sweep no AMM v4 or CPMM vault of wrapped SOL or an anchor mint is in a getMultipleAccounts
    // request, and each is read by the sweep's getTokenAccountsByOwner calls. A CLMM vault of wrapped SOL and an
    // AMM v4 vault of another priced token are read with gMA (architecture.md 7.5 "Each vault once per sweep").
    @Test
    fun `Q-103-1 Technical the sweep reads each anchored AMM and CPMM vault once, through the token-account calls`() {
        val usdc = mint(6)
        putMint(BalanceReader.WRAPPED_SOL, 9)
        val newToken = mint(6)
        // The CLMM pool prices wrapped SOL from USDC; the second CLMM pool prices the new token from its pool account.
        val clmmSol = clmmPool(usdc, BalanceReader.WRAPPED_SOL, 20_000_000_000L, 200_000_000_000L)
        val clmmNew = clmmPool(usdc, newToken, 1_500_000_000L, 1_000_000L)
        // AMM v4 and CPMM pools of the anchor mint and wrapped SOL: their vaults come from the token-account calls.
        val amm = ammPool(usdc, BalanceReader.WRAPPED_SOL, 5_000_000_000L, 50_000_000_000L)
        val cpmm = cpmmPool(usdc, BalanceReader.WRAPPED_SOL, 8_000_000_000L, 100_000_000_000L)
        // An AMM v4 pool of the anchor and another priced token: only the other token's vault comes from gMA.
        val ammNew = ammPool(usdc, newToken, 2_000_000_000L, 5_000_000_000L)

        val target = newReader(listOf(usdc), sweepTime = Duration.ofSeconds(1), sweepTick = Duration.ofMillis(10))
        target.runFirstPass()
        // Every pool is a price source here, so the sweep has one full call of pool accounts as well.
        registry.forEach { registry.setSpotPrice(it.address, PriceFraction(BigInteger.ONE, BigInteger.ONE)) }
        recording.multipleAccounts.clear()
        recording.vaultScans.clear()

        // Change the vault amounts after the first pass: only the sweep's token-account calls can see them now.
        putVault(amm.vaultA, usdc, AMM_AUTHORITY, 7_000_000_000L)
        putVault(amm.vaultB, BalanceReader.WRAPPED_SOL, AMM_AUTHORITY, 70_000_000_000L)
        putVault(cpmm.vaultA, usdc, CPMM_AUTHORITY, 9_000_000_000L)
        putVault(cpmm.vaultB, BalanceReader.WRAPPED_SOL, CPMM_AUTHORITY, 90_000_000_000L)

        // Five gMA vault reads (two CLMM vaults of each CLMM pool and one vault of the AMM pool of the new token)
        // and five pool-account reads: one call of each kind.
        val plannedCalls = callsFor(5) + callsFor(5)
        driveSweep(target, plannedCalls, Duration.ofSeconds(1), Duration.ofMillis(10))
        waitFor("the sweep's calls reached the fake server") {
            recording.multipleAccounts.size >= plannedCalls
        }

        val requested = requestedAddresses()
        for ((name, vault) in listOf("AMM USDC" to amm.vaultA, "AMM wrapped SOL" to amm.vaultB, "CPMM USDC" to cpmm.vaultA, "CPMM wrapped SOL" to cpmm.vaultB)) {
            assertFalse(
                vault.toBase58() in requested,
                "$name vault is in a sweep getMultipleAccounts request; the token-account calls read it (7.5)",
            )
        }
        assertTrue(
            clmmSol.vaultA.toBase58() in requested && clmmSol.vaultB.toBase58() in requested,
            "the CLMM vaults of wrapped SOL and the anchor are read with getMultipleAccounts",
        )
        assertTrue(ammNew.vaultB.toBase58() in requested, "the AMM v4 vault of another priced token is read with gMA")
        assertFalse(ammNew.vaultA.toBase58() in requested, "the AMM v4 vault of the anchor is left to the token-account calls")

        // The sweep's token-account calls read every anchored AMM v4 and CPMM vault: their new amounts are in.
        assertEquals(BigInteger.valueOf(7_000_000_000L), readablePool(amm.address).amountA)
        assertEquals(BigInteger.valueOf(70_000_000_000L), readablePool(amm.address).amountB)
        assertEquals(BigInteger.valueOf(9_000_000_000L), readablePool(cpmm.address).amountA)
        assertEquals(BigInteger.valueOf(90_000_000_000L), readablePool(cpmm.address).amountB)
        assertEquals(4, recording.vaultScans.size, "the sweep scans the two vault authorities once per mint")
    }

    // ---- Q-103-2: a failed token-account call is tried again one minute later ----

    // Technical: a getTokenAccountsByOwner call that fails is tried again only after the clock moves 1 minute, and
    // the first pass ends only after the call worked (architecture.md 7.5 "Token-account calls").
    @Test
    fun `Q-103-2 Technical a failed token-account call is tried again after the clock moves one minute`() {
        val usdc = mint(6)
        putMint(BalanceReader.WRAPPED_SOL, 9)
        server.mode = FakeRpcMode.DOWN

        val target = newReader(listOf(usdc))
        val firstPass = Thread { target.runFirstPass() }
        firstPass.start()
        waitFor("the first token-account call was tried") { recording.vaultScans.size >= 1 }
        val attempts = recording.vaultScans.size

        assertStaysAt(attempts, 400, "before the clock moved")
        assertFalse(target.isFirstPassEnded, "the first pass waits for its token-account call")

        clock.moveBy(Duration.ofSeconds(59))
        assertStaysAt(attempts, 400, "before one minute passed")

        // The provider works again; the call must still wait for the clock to move the last second.
        server.mode = FakeRpcMode.UP
        assertStaysAt(attempts, 200, "before the last second of the minute")
        clock.moveBy(Duration.ofSeconds(1))
        firstPass.join(15_000)
        assertFalse(firstPass.isAlive, "the first pass ends once its call worked")
        assertTrue(target.isFirstPassEnded, "the first pass ends after every one of its calls worked")
        assertTrue(recording.vaultScans.size > attempts, "the failed call was tried again")
    }

    // ---- Q-103-3: stop() during the retry wait lets the first pass return ----

    // Technical (architecture.md 7.5 "Token-account calls"): stop() ends the wait of the first pass.
    @Test
    fun `Q-103-3 Technical stop during the retry wait lets the first pass return`() {
        val usdc = mint(6)
        putMint(BalanceReader.WRAPPED_SOL, 9)
        server.mode = FakeRpcMode.DOWN

        val target = newReader(listOf(usdc))
        val firstPass = Thread { target.runFirstPass() }
        firstPass.start()
        waitFor("the first token-account call was tried") { recording.vaultScans.size >= 1 }

        target.stop()
        firstPass.join(5_000)
        assertFalse(firstPass.isAlive, "stop ends the wait of the first pass")
        assertFalse(target.isFirstPassEnded, "a stopped first pass does not count as ended")
    }

    // ---- Q-103-4: full calls of 100 addresses ----

    // Technical: with more than 200 planned reads, every sweep call holds 100 addresses, except the last call of
    // each kind in the sweep; vault amounts and pool accounts go in separate calls (architecture.md 7.5, 7.6).
    @Test
    fun `Q-103-4 Technical every sweep call holds 100 addresses except the last call of each kind`() {
        val usdc = mint(6)
        putMint(BalanceReader.WRAPPED_SOL, 9)
        // 110 CLMM pools of the anchor and wrapped SOL: 220 vault reads, all of them through getMultipleAccounts.
        val pools = (1..110).map { clmmPool(usdc, BalanceReader.WRAPPED_SOL, 1_000_000_000L, 100_000_000_000L) }
        pools.forEach { registry.setSpotPrice(it.address, PriceFraction(BigInteger.ONE, BigInteger.ONE)) }

        val target = newReader(listOf(usdc), sweepTime = Duration.ofSeconds(5), sweepTick = Duration.ofMillis(100))
        recording.multipleAccounts.clear()
        recording.vaultScans.clear()

        // 220 vault reads and 110 pool-account reads: three vault calls and two account calls, 330 planned reads.
        val plannedCalls = callsFor(220) + callsFor(110)
        driveSweep(target, plannedCalls, Duration.ofSeconds(5), Duration.ofMillis(100))
        waitFor("the sweep's calls reached the fake server") { recording.multipleAccounts.size >= plannedCalls }

        val vaultCalls = recording.multipleAccounts.filter { it.second == AMOUNT_SLICE }
        val accountCalls = recording.multipleAccounts.filter { it.second == null }
        assertEquals(3, vaultCalls.size, "220 vault reads are three calls")
        assertEquals(listOf(20, 100, 100), vaultCalls.map { it.first.size }.sorted(), "only the last vault call may be smaller")
        assertEquals(2, accountCalls.size, "110 pool accounts are two calls")
        assertEquals(listOf(10, 100), accountCalls.map { it.first.size }.sorted(), "only the last account call may be smaller")
        assertTrue(
            vaultCalls.all { it.first.size == 100 || it == vaultCalls.last() },
            "no vault call before the last one holds fewer than 100 addresses",
        )
    }

    // ---- Q-103-5: at most one call above the even rate ----

    // Technical: at any moment the sweep has sent at most one call more than an even rate would have sent
    // (architecture.md 7.5 "Full calls").
    @Test
    fun `Q-103-5 Technical the sweep sends at most one call above the even rate at any moment`() {
        val usdc = mint(6)
        putMint(BalanceReader.WRAPPED_SOL, 9)
        val pools = (1..110).map { clmmPool(usdc, BalanceReader.WRAPPED_SOL, 1_000_000_000L, 100_000_000_000L) }
        pools.forEach { registry.setSpotPrice(it.address, PriceFraction(BigInteger.ONE, BigInteger.ONE)) }

        val sweepTime = Duration.ofSeconds(5)
        val target = newReader(listOf(usdc), sweepTime = sweepTime, sweepTick = Duration.ofMillis(100))
        recording.multipleAccounts.clear()
        recording.vaultScans.clear()

        val plannedCalls = callsFor(220) + callsFor(110)
        var sent = 0
        var elapsedMs = 0L
        while (sent < plannedCalls && elapsedMs < sweepTime.toMillis()) {
            elapsedMs += 100
            clock.moveBy(Duration.ofMillis(100))
            sent += target.sweepTick()
            val evenRate = floor(plannedCalls.toDouble() * elapsedMs / sweepTime.toMillis().toDouble()).toInt()
            assertTrue(
                sent <= evenRate + 1,
                "at $elapsedMs ms the sweep had sent $sent calls; the even rate allows $evenRate plus one",
            )
        }
        assertEquals(plannedCalls, sent, "the sweep sent every planned call within the sweep time")
    }

    // ---- Q-103-6: the token-account calls once per sweep, and the next sweep after the sweep time ----

    // Technical (architecture.md 7.5): the sweep makes the token-account calls once per sweep and starts again
    // after registry-sweep-time.
    @Test
    fun `Q-103-6 Technical the sweep scans the token accounts once per sweep and starts again after the sweep time`() {
        val usdc = mint(6)
        putMint(BalanceReader.WRAPPED_SOL, 9)
        ammPool(usdc, BalanceReader.WRAPPED_SOL, 20_000_000_000L, 200_000_000_000L)
        ammPool(usdc, BalanceReader.WRAPPED_SOL, 8_000_000_000L, 100_000_000_000L)

        val target = newReader(listOf(usdc), sweepTime = Duration.ofSeconds(6), sweepTick = Duration.ofMillis(100))
        target.runFirstPass()
        registry.forEach { registry.setSpotPrice(it.address, PriceFraction(BigInteger.ONE, BigInteger.ONE)) }
        recording.vaultScans.clear()
        recording.multipleAccounts.clear()

        // The first tick of a sweep scans the token accounts: two mints times the two vault authorities.
        clock.moveBy(Duration.ofMillis(100))
        target.sweepTick()
        assertEquals(4, recording.vaultScans.size, "the token-account calls run once per sweep")

        // The rest of the sweep time brings no new scan.
        clock.moveBy(Duration.ofSeconds(5))
        target.sweepTick()
        assertEquals(4, recording.vaultScans.size, "no token-account call within the same sweep")

        // After the sweep time the next sweep starts and scans again. The first tick past the sweep time marks the
        // old sweep as done; the tick after it starts the new one.
        clock.moveBy(Duration.ofSeconds(1))
        target.sweepTick()
        clock.moveBy(Duration.ofMillis(100))
        target.sweepTick()
        assertEquals(8, recording.vaultScans.size, "the next sweep scans the token accounts again")
    }

    // ---- Helpers of the scenarios ----

    /** A clock the test moves by hand (technical standards 8: no wall clock, no fixed sleep for a moved time). */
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

    /** An RPC that remembers every account read the reader asked for: the fake server's request log. */
    private class RecordingRpc(
        private val inner: SolanaRpc,
    ) : SolanaRpc by inner {
        val multipleAccounts = CopyOnWriteArrayList<Pair<List<String>, DataSlice?>>()
        val vaultScans = CopyOnWriteArrayList<Pair<String, String>>()

        override fun getMultipleAccounts(
            addresses: List<String>,
            dataSlice: DataSlice?,
        ): MultipleAccountsResult {
            multipleAccounts.add(addresses.toList() to dataSlice)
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

    private companion object {
        val AMM_AUTHORITY: Pubkey = Pubkey.fromBase58("5Q544fKrFoe6tsEbD7S8EmxGTJYAKtTVhAW5Q5pge4j1")
        val CPMM_AUTHORITY: Pubkey = Pubkey.fromBase58("GpMZbSM2GgvTKHJirzeGfMFoaZ8UR2X7F4v8vHTvxFbL")

        val CPMM_TAG: ByteArray =
            byteArrayOf(0xf7.toByte(), 0xed.toByte(), 0xe3.toByte(), 0xf5.toByte(), 0xd7.toByte(), 0xc3.toByte(), 0xde.toByte(), 0x46)

        val AMOUNT_SLICE: DataSlice = DataSlice(64, 8)

        const val CLMM_MINT_0 = 73
        const val CLMM_MINT_1 = 105
        const val CLMM_VAULT_0 = 137
        const val CLMM_VAULT_1 = 169
    }
}
