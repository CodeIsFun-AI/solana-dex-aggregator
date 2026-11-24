package dexagg.solana.dex.raydium.cpmm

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

/** The fixed data of a Raydium CPMM pool: the common keys and the `AmmConfig` address. Mint A is token 0. */
data class RaydiumCpmmStatic(
    override val address: Pubkey,
    override val mintA: Pubkey,
    override val mintB: Pubkey,
    override val vaultA: Pubkey,
    override val vaultB: Pubkey,
    val ammConfig: Pubkey,
) : PoolStatic

/**
 * The adapter of Raydium CPMM (architecture.md 6.4 and 6.5). Mint A is token 0, mint B is token 1.
 * Reserves are the vault amounts minus the fees owed (protocol, fund, creator). Every function gives `null` or a
 * failure for broken data; none of them throws for bad chain data.
 */
internal class RaydiumCpmmNetworkAdapter(
    private val addresses: NetworkAddresses,
) : DexAdapter {
    override val dexName: String = "Raydium CPMM"
    override val programId: Pubkey = addresses.raydiumCpmm
    override val discovery: PoolDiscovery =
        PoolDiscovery(CpmmLayout.POOL_SIZE, CpmmLayout.POOL_TAG, CpmmLayout.KEYS_OFFSET, CpmmLayout.KEYS_LENGTH)

    private companion object {
        const val SWAP_DISABLED_BIT = 4
    }

    private val denominator = BigInteger.valueOf(1_000_000)

    private fun isPool(account: SolanaAccount): Boolean =
        account.owner == programId &&
            account.data.size == CpmmLayout.POOL_SIZE &&
            CpmmLayout.hasTag(account.data, CpmmLayout.POOL_TAG)

    override fun decodePool(
        address: Pubkey,
        account: SolanaAccount,
    ): PoolStatic? {
        if (!isPool(account)) return null
        val data = account.data
        return RaydiumCpmmStatic(
            address,
            CpmmLayout.key(data, CpmmLayout.TOKEN_0_MINT),
            CpmmLayout.key(data, CpmmLayout.TOKEN_1_MINT),
            CpmmLayout.key(data, CpmmLayout.TOKEN_0_VAULT),
            CpmmLayout.key(data, CpmmLayout.TOKEN_1_VAULT),
            CpmmLayout.key(data, CpmmLayout.AMM_CONFIG),
        )
    }

    override fun liveAccounts(
        static: PoolStatic,
        poolAccount: SolanaAccount,
        lastAccounts: Map<Pubkey, SolanaAccount?>,
    ): List<Pubkey> {
        val config =
            if (isPool(poolAccount)) {
                CpmmLayout.key(poolAccount.data, CpmmLayout.AMM_CONFIG)
            } else {
                (static as? RaydiumCpmmStatic)?.ammConfig
            }
        return listOfNotNull(static.vaultA, static.vaultB, config)
    }

    override fun buildPool(
        static: PoolStatic,
        poolAccount: SolanaAccount,
        accounts: Map<Pubkey, SolanaAccount?>,
        context: BuildContext,
    ): BuildResult {
        if (!isPool(poolAccount)) return BuildResult.Failed("The pool account is not a Raydium CPMM pool account.")
        val data = poolAccount.data
        if ((data[CpmmLayout.STATUS].toInt() and SWAP_DISABLED_BIT) != 0) {
            return BuildResult.Failed("Swaps are switched off in the pool status ${data[CpmmLayout.STATUS].toInt() and 0xff}.")
        }
        val openTime = CpmmLayout.u64(data, CpmmLayout.OPEN_TIME)
        if (BigInteger.valueOf(context.chainTime.epochSecond) < openTime) {
            return BuildResult.Failed("The pool opens at $openTime (seconds) and is not open yet.")
        }
        val creatorFeeOn =
            when (data[CpmmLayout.CREATOR_FEE_ON].toInt()) {
                0 -> CreatorFeeOn.BOTH_TOKEN
                1 -> CreatorFeeOn.ONLY_TOKEN_0
                2 -> CreatorFeeOn.ONLY_TOKEN_1
                else -> return BuildResult.Failed("The creator fee mode ${data[CpmmLayout.CREATOR_FEE_ON]} is not known.")
            }
        val enableCreatorFee =
            when (data[CpmmLayout.ENABLE_CREATOR_FEE].toInt()) {
                0 -> false
                1 -> true
                else -> return BuildResult.Failed("The creator fee flag is not valid.")
            }
        val configKey = CpmmLayout.key(data, CpmmLayout.AMM_CONFIG)
        val config = accounts[configKey]
        if (config == null ||
            config.owner != programId ||
            config.data.size != CpmmLayout.CONFIG_SIZE ||
            !CpmmLayout.hasTag(config.data, CpmmLayout.CONFIG_TAG)
        ) {
            return BuildResult.Failed("The AmmConfig account is missing or is not a Raydium CPMM AmmConfig.")
        }
        val tradeFeeRate = CpmmLayout.u64(config.data, CpmmLayout.CONFIG_TRADE_FEE_RATE)
        val creatorFeeRate = CpmmLayout.u64(config.data, CpmmLayout.CONFIG_CREATOR_FEE_RATE)
        val appliedCreatorRate = if (enableCreatorFee) creatorFeeRate else BigInteger.ZERO
        if (tradeFeeRate + appliedCreatorRate > denominator) {
            return BuildResult.Failed("The fee rates $tradeFeeRate and $appliedCreatorRate are not valid.")
        }
        val vault0 = vaultAmount(accounts[static.vaultA], static.mintA) ?: return failVault("vault A")
        val vault1 = vaultAmount(accounts[static.vaultB], static.mintB) ?: return failVault("vault B")
        val owed0 = owed(data, CpmmLayout.PROTOCOL_FEES_0, CpmmLayout.FUND_FEES_0, CpmmLayout.CREATOR_FEES_0)
        val owed1 = owed(data, CpmmLayout.PROTOCOL_FEES_1, CpmmLayout.FUND_FEES_1, CpmmLayout.CREATOR_FEES_1)
        val reserve0 = vault0 - owed0
        val reserve1 = vault1 - owed1
        if (reserve0.signum() <= 0 || reserve1.signum() <= 0) {
            return BuildResult.Failed("The pool has no reserves to swap: token 0 $reserve0, token 1 $reserve1.")
        }
        val math = RaydiumCpmmMath(reserve0, reserve1, tradeFeeRate, creatorFeeRate, creatorFeeOn, enableCreatorFee)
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

    private fun owed(
        data: ByteArray,
        protocol: Int,
        fund: Int,
        creator: Int,
    ): BigInteger = CpmmLayout.u64(data, protocol) + CpmmLayout.u64(data, fund) + CpmmLayout.u64(data, creator)

    private fun failVault(name: String) = BuildResult.Failed("The $name account is missing or is not a token account of the pool mint.")

    /** The amount of a token account of either token program, or `null` if the account is not usable. */
    private fun vaultAmount(
        account: SolanaAccount?,
        mint: Pubkey,
    ): BigInteger? {
        if (account == null) return null
        if (account.owner != ProgramIds.SPL_TOKEN && account.owner != ProgramIds.TOKEN_2022) return null
        if (account.data.size < CpmmLayout.TOKEN_ACCOUNT_MIN_SIZE) return null
        if (CpmmLayout.key(account.data, CpmmLayout.TOKEN_ACCOUNT_MINT) != mint) return null
        return CpmmLayout.u64(account.data, CpmmLayout.TOKEN_AMOUNT)
    }

    override fun decodeKeys(
        address: Pubkey,
        slice: ByteArray,
    ): PoolKeys? {
        if (slice.size < CpmmLayout.KEYS_LENGTH) return null

        fun at(offset: Int) = CpmmLayout.key(slice, offset - CpmmLayout.KEYS_OFFSET)
        return PoolKeys(
            address,
            dexName,
            at(CpmmLayout.TOKEN_0_MINT),
            at(CpmmLayout.TOKEN_1_MINT),
            at(CpmmLayout.TOKEN_0_VAULT),
            at(CpmmLayout.TOKEN_1_VAULT),
        )
    }

    override fun spotPrice(
        static: PoolStatic,
        poolAccount: SolanaAccount,
        vaultAmounts: Pair<BigInteger, BigInteger>,
    ): PriceFraction? {
        if (!isPool(poolAccount)) return null
        val data = poolAccount.data
        val reserve0 = vaultAmounts.first - owed(data, CpmmLayout.PROTOCOL_FEES_0, CpmmLayout.FUND_FEES_0, CpmmLayout.CREATOR_FEES_0)
        val reserve1 = vaultAmounts.second - owed(data, CpmmLayout.PROTOCOL_FEES_1, CpmmLayout.FUND_FEES_1, CpmmLayout.CREATOR_FEES_1)
        if (reserve0.signum() <= 0 || reserve1.signum() <= 0) return null
        return PriceFraction(reserve1, reserve0)
    }
}

/**
 * The Raydium CPMM adapter of mainnet, for callers that have not chosen a network yet. A service run takes the
 * adapter of its network from [dexagg.solana.dex.pool.DexAdapters] (architecture.md 13.2).
 */
object RaydiumCpmmAdapter : DexAdapter by RaydiumCpmmNetworkAdapter(NetworkAddresses.MAINNET)
