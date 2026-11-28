package dexagg.solana.dex.raydium.amm

import dexagg.solana.dex.keys.NetworkAddresses
import dexagg.solana.dex.keys.ProgramIds
import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.pool.BuildContext
import dexagg.solana.dex.pool.BuildResult
import dexagg.solana.dex.pool.DexAdapter
import dexagg.solana.dex.pool.PoolDiscovery
import dexagg.solana.dex.pool.PoolKeys
import dexagg.solana.dex.pool.PoolStatic
import dexagg.solana.dex.pool.PriceFraction
import dexagg.solana.dex.pool.SolanaAccount
import dexagg.solana.dex.pool.SolanaPool
import java.math.BigInteger

/** The fixed data of a Raydium AMM v4 pool: the common keys only (the live numbers are read each refresh). */
data class RaydiumAmmStatic(
    override val address: Pubkey,
    override val mintA: Pubkey,
    override val mintB: Pubkey,
    override val vaultA: Pubkey,
    override val vaultB: Pubkey,
) : PoolStatic

/**
 * The adapter of Raydium AMM v4 (architecture.md 6.4 and 6.5). Mint A is the coin of the program, mint B is the pc.
 * Reserves are the vault amounts minus the `need_take_pnl` amounts. Every function gives `null` or a failure for
 * broken data; none of them throws for bad chain data.
 */
internal class RaydiumAmmNetworkAdapter(
    private val addresses: NetworkAddresses,
) : DexAdapter {
    override val dexName: String = "Raydium AMM v4"
    override val programId: Pubkey = addresses.raydiumAmmV4
    override val discovery: PoolDiscovery =
        PoolDiscovery(AmmInfoLayout.SIZE, null, AmmInfoLayout.KEYS_OFFSET, AmmInfoLayout.KEYS_LENGTH)

    private companion object {
        const val STATUS_INITIALIZED = 1L
        const val STATUS_SWAP_ONLY = 6L
        const val STATUS_WAITING_TRADE = 7L
    }

    override fun decodePool(
        address: Pubkey,
        account: SolanaAccount,
    ): PoolStatic? {
        if (account.owner != programId || account.data.size != AmmInfoLayout.SIZE) return null
        val status = AmmInfoLayout.u64(account.data, AmmInfoLayout.STATUS)
        if (!status.canSwap()) return null
        val keys =
            decodeKeys(
                address,
                account.data.copyOfRange(
                    AmmInfoLayout.KEYS_OFFSET,
                    AmmInfoLayout.KEYS_OFFSET + AmmInfoLayout.KEYS_LENGTH,
                ),
            )
        return keys?.let { RaydiumAmmStatic(address, it.mintA, it.mintB, it.vaultA, it.vaultB) }
    }

    /** The program lets a swap run in the states Initialized, SwapOnly, and WaitingTrade (`swap_permission`). */
    private fun BigInteger.canSwap(): Boolean =
        bitLength() <= 8 && toLong().let { it == STATUS_INITIALIZED || it == STATUS_SWAP_ONLY || it == STATUS_WAITING_TRADE }

    override fun liveAccounts(
        static: PoolStatic,
        poolAccount: SolanaAccount,
        lastAccounts: Map<Pubkey, SolanaAccount?>,
    ): List<Pubkey> = listOf(static.vaultA, static.vaultB)

    override fun buildPool(
        static: PoolStatic,
        poolAccount: SolanaAccount,
        accounts: Map<Pubkey, SolanaAccount?>,
        context: BuildContext,
    ): BuildResult {
        val data = poolAccount.data
        if (poolAccount.owner != programId || data.size != AmmInfoLayout.SIZE) {
            return BuildResult.Failed("The pool account is not a Raydium AMM v4 pool account.")
        }
        val status = AmmInfoLayout.u64(data, AmmInfoLayout.STATUS)
        if (!status.canSwap()) return BuildResult.Failed("The pool status $status does not allow swaps.")
        if (status.toLong() == STATUS_WAITING_TRADE) {
            val openTime = AmmInfoLayout.u64(data, AmmInfoLayout.POOL_OPEN_TIME)
            if (BigInteger.valueOf(context.chainTime.epochSecond) < openTime) {
                return BuildResult.Failed("The pool opens at $openTime (seconds) and is not open yet.")
            }
        }
        val feeNumerator = AmmInfoLayout.u64(data, AmmInfoLayout.SWAP_FEE_NUMERATOR)
        val feeDenominator = AmmInfoLayout.u64(data, AmmInfoLayout.SWAP_FEE_DENOMINATOR)
        if (feeDenominator.signum() == 0 || feeNumerator >= feeDenominator) {
            return BuildResult.Failed("The swap fee $feeNumerator/$feeDenominator is not valid.")
        }
        val vaultA = vaultAmount(accounts[static.vaultA], static.mintA) ?: return failVault("vault A")
        val vaultB = vaultAmount(accounts[static.vaultB], static.mintB) ?: return failVault("vault B")
        val coinReserve = vaultA - AmmInfoLayout.u64(data, AmmInfoLayout.NEED_TAKE_PNL_COIN)
        val pcReserve = vaultB - AmmInfoLayout.u64(data, AmmInfoLayout.NEED_TAKE_PNL_PC)
        if (coinReserve.signum() <= 0 || pcReserve.signum() <= 0) {
            return BuildResult.Failed("The pool has no reserves to swap: coin $coinReserve, pc $pcReserve.")
        }
        val math = RaydiumAmmMath(coinReserve, pcReserve, feeNumerator, feeDenominator)
        val pool =
            SolanaPool(
                static.address,
                dexName,
                static.mintA,
                static.mintB,
                context.mintDataA,
                context.mintDataB,
                context.dataTime,
                context.epoch,
                math,
            )
        return BuildResult.Built(pool)
    }

    private fun failVault(name: String) = BuildResult.Failed("The $name account is missing or is not a token account of the pool mint.")

    /** The amount of a token account of either token program, or `null` if the account is not usable. */
    private fun vaultAmount(
        account: SolanaAccount?,
        mint: Pubkey,
    ): BigInteger? {
        if (account == null) return null
        if (account.owner != ProgramIds.SPL_TOKEN && account.owner != ProgramIds.TOKEN_2022) return null
        if (account.data.size < AmmInfoLayout.TOKEN_ACCOUNT_MIN_SIZE) return null
        if (AmmInfoLayout.key(account.data, AmmInfoLayout.TOKEN_ACCOUNT_MINT) != mint) return null
        return AmmInfoLayout.u64(account.data, AmmInfoLayout.TOKEN_AMOUNT)
    }

    override fun decodeKeys(
        address: Pubkey,
        slice: ByteArray,
    ): PoolKeys? {
        if (slice.size < AmmInfoLayout.KEYS_LENGTH) return null

        fun at(offset: Int) = AmmInfoLayout.key(slice, offset - AmmInfoLayout.KEYS_OFFSET)
        return PoolKeys(
            address,
            dexName,
            at(AmmInfoLayout.COIN_MINT),
            at(AmmInfoLayout.PC_MINT),
            at(AmmInfoLayout.COIN_VAULT),
            at(AmmInfoLayout.PC_VAULT),
        )
    }

    override fun spotPrice(
        static: PoolStatic,
        poolAccount: SolanaAccount,
        vaultAmounts: Pair<BigInteger, BigInteger>,
    ): PriceFraction? {
        val data = poolAccount.data
        if (poolAccount.owner != programId || data.size != AmmInfoLayout.SIZE) return null
        val coin = vaultAmounts.first - AmmInfoLayout.u64(data, AmmInfoLayout.NEED_TAKE_PNL_COIN)
        val pc = vaultAmounts.second - AmmInfoLayout.u64(data, AmmInfoLayout.NEED_TAKE_PNL_PC)
        if (coin.signum() <= 0 || pc.signum() <= 0) return null
        return PriceFraction(pc, coin)
    }
}

/**
 * The Raydium AMM v4 adapter of mainnet, for callers that have not chosen a network yet. A service run takes the
 * adapter of its network from [dexagg.solana.dex.pool.DexAdapters] (architecture.md 13.2).
 */
object RaydiumAmmAdapter : DexAdapter by RaydiumAmmNetworkAdapter(NetworkAddresses.MAINNET)
