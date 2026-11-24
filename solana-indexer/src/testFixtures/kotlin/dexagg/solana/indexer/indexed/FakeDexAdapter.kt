package dexagg.solana.indexer.indexed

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
import java.math.BigInteger
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The fixed data of a fake pool: the keys, a status byte (0 = can swap), a marker that the build puts into the swap
 * math, and the live accounts the pool account names.
 */
class FakePoolStatic(
    override val address: Pubkey,
    override val mintA: Pubkey,
    override val mintB: Pubkey,
    override val vaultA: Pubkey,
    override val vaultB: Pubkey,
    val status: Int,
    val marker: Long,
    val live: List<Pubkey>,
) : PoolStatic

/** One build the fake adapter made, with the context and the live accounts it got. */
class FakeBuild(
    val address: Pubkey,
    val context: BuildContext,
    val accounts: Map<Pubkey, SolanaAccount?>,
)

/**
 * A fake DEX adapter for the indexed-pool tests. The pool account holds the keys, a status byte, a marker, and the
 * live account addresses; the build returns a pool whose swap gives the marker. It remembers the `lastAccounts` of
 * every `liveAccounts` call and every build, so the tests can check them.
 */
class FakeDexAdapter(
    override val dexName: String = "Fake DEX",
    override val programId: Pubkey = Pubkey.fromBytes(ByteArray(Pubkey.LENGTH) { 7 }),
) : DexAdapter {
    /** Every build, in order. */
    val builds = CopyOnWriteArrayList<FakeBuild>()

    /** The `lastAccounts` maps given to `liveAccounts`, by pool address, in order. */
    val lastAccountsSeen = ConcurrentHashMap<Pubkey, MutableList<Map<Pubkey, SolanaAccount?>>>()

    /** Pools whose `liveAccounts` call throws, to test the warning line of a handled adapter failure. */
    val failingLiveAccounts = ConcurrentHashMap.newKeySet<Pubkey>()

    /** The spot price of a pool, by its address and the vault amounts given; `null` when the test sets none. */
    @Volatile
    var spotPriceOf: ((Pubkey, Pair<BigInteger, BigInteger>) -> PriceFraction?)? = null

    override val discovery: PoolDiscovery = PoolDiscovery(POOL_ACCOUNT_SIZE, null, MINT_A, KEYS_LENGTH)

    override fun decodePool(
        address: Pubkey,
        account: SolanaAccount,
    ): PoolStatic? {
        val data = account.data
        if (account.owner != programId || data.size < HEADER_SIZE) return null
        if (!data.copyOf(TAG_SIZE).contentEquals(TAG)) return null
        val mintA = Pubkey.fromBytes(data.copyOfRange(MINT_A, MINT_A + 32))
        val mintB = Pubkey.fromBytes(data.copyOfRange(MINT_B, MINT_B + 32))
        val vaultA = Pubkey.fromBytes(data.copyOfRange(VAULT_A, VAULT_A + 32))
        val vaultB = Pubkey.fromBytes(data.copyOfRange(VAULT_B, VAULT_B + 32))
        val status = data[STATUS].toInt()
        val marker = readU64(data, MARKER)
        val count = data[LIVE_COUNT].toInt()
        val live =
            (0 until count).map { index ->
                Pubkey.fromBytes(data.copyOfRange(LIVE_START + index * 32, LIVE_START + index * 32 + 32))
            }
        return FakePoolStatic(address, mintA, mintB, vaultA, vaultB, status, marker, live)
    }

    override fun liveAccounts(
        static: PoolStatic,
        poolAccount: SolanaAccount,
        lastAccounts: Map<Pubkey, SolanaAccount?>,
    ): List<Pubkey> {
        if (static.address in failingLiveAccounts) throw IllegalStateException("the fake adapter cannot read them")
        lastAccountsSeen.computeIfAbsent(static.address) { CopyOnWriteArrayList() }.add(lastAccounts)
        return (static as FakePoolStatic).live
    }

    override fun buildPool(
        static: PoolStatic,
        poolAccount: SolanaAccount,
        accounts: Map<Pubkey, SolanaAccount?>,
        context: BuildContext,
    ): BuildResult {
        val fake = static as FakePoolStatic
        builds.add(FakeBuild(fake.address, context, accounts))
        if (fake.status != 0) return BuildResult.Failed("the pool cannot swap")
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
                math = MarkerMath(BigInteger.valueOf(fake.marker)),
            ),
        )
    }

    /** The keys from the discovery slice: mint A, mint B, vault A, vault B. */
    override fun decodeKeys(
        address: Pubkey,
        slice: ByteArray,
    ): PoolKeys? {
        if (slice.size < KEYS_LENGTH) return null
        val mintA = Pubkey.fromBytes(slice.copyOfRange(0, 32))
        val mintB = Pubkey.fromBytes(slice.copyOfRange(32, 64))
        val vaultA = Pubkey.fromBytes(slice.copyOfRange(64, 96))
        val vaultB = Pubkey.fromBytes(slice.copyOfRange(96, 128))
        return PoolKeys(address, dexName, mintA, mintB, vaultA, vaultB)
    }

    override fun spotPrice(
        static: PoolStatic,
        poolAccount: SolanaAccount,
        vaultAmounts: Pair<BigInteger, BigInteger>,
    ): PriceFraction? {
        val address = (static as? FakePoolStatic)?.address ?: return null
        return spotPriceOf?.invoke(address, vaultAmounts)
    }

    /** The swap gives [out], whatever its input: the tests read the marker of the pool built last. */
    private class MarkerMath(
        private val out: BigInteger,
    ) : DexMath {
        override fun swap(
            netAmountIn: BigInteger,
            aToB: Boolean,
        ): DexMathResult = DexMathResult.Gross(out)
    }

    companion object {
        private const val TAG_SIZE = 8
        private const val MINT_A = 8
        private const val MINT_B = 40
        private const val VAULT_A = 72
        private const val VAULT_B = 104
        private const val STATUS = 136
        private const val MARKER = 137
        private const val LIVE_COUNT = 145
        private const val LIVE_START = 146

        /** The size of a pool account with two live accounts. */
        const val POOL_ACCOUNT_SIZE = LIVE_START + 2 * 32

        /** The discovery slice holds mint A, mint B, vault A, and vault B. */
        const val KEYS_LENGTH = 4 * 32

        /** The tag at the start of a fake pool account. */
        val TAG: ByteArray = "FAKEPOOL".toByteArray(Charsets.US_ASCII)

        private const val HEADER_SIZE = LIVE_START

        /** The data of a pool account that names [live] as its live accounts. */
        fun poolAccountData(
            mintA: Pubkey,
            mintB: Pubkey,
            vaultA: Pubkey,
            vaultB: Pubkey,
            marker: Long,
            live: List<Pubkey>,
            status: Int = 0,
        ): ByteArray {
            val data = ByteArray(LIVE_START + live.size * 32)
            TAG.copyInto(data, 0)
            mintA.toBytes().copyInto(data, MINT_A)
            mintB.toBytes().copyInto(data, MINT_B)
            vaultA.toBytes().copyInto(data, VAULT_A)
            vaultB.toBytes().copyInto(data, VAULT_B)
            data[STATUS] = status.toByte()
            for (i in 0 until 8) data[MARKER + i] = (marker ushr (8 * i)).toByte()
            data[LIVE_COUNT] = live.size.toByte()
            live.forEachIndexed { index, address -> address.toBytes().copyInto(data, LIVE_START + index * 32) }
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
    }
}
