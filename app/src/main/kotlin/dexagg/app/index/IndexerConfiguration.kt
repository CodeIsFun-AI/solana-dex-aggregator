package dexagg.app.index

import dexagg.app.settings.IndexingProperties
import dexagg.app.settings.PricingProperties
import dexagg.app.settings.ProviderKind
import dexagg.app.settings.RpcProperties
import dexagg.core.market.MarketStore
import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.meteora.dlmm.MeteoraDlmmAdapter
import dexagg.solana.dex.orca.whirlpools.OrcaWhirlpoolsAdapter
import dexagg.solana.dex.pool.DexAdapter
import dexagg.solana.dex.raydium.amm.RaydiumAmmAdapter
import dexagg.solana.dex.raydium.clmm.RaydiumClmmAdapter
import dexagg.solana.dex.raydium.cpmm.RaydiumCpmmAdapter
import dexagg.solana.indexer.Indexer
import dexagg.solana.indexer.IndexerSettings
import dexagg.solana.indexer.store.IndexStore
import dexagg.solana.rpc.AccountFilter
import dexagg.solana.rpc.PoolChangeStream
import dexagg.solana.rpc.ProgramSubscription
import dexagg.solana.rpc.RpcProviderKind
import dexagg.solana.rpc.SolanaRpc
import dexagg.solana.rpc.StreamListener
import dexagg.solana.rpc.StreamPool
import dexagg.solana.rpc.StreamProvider
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.net.URI
import java.time.Clock

/** The DEX adapters the indexer uses (architecture.md 6.4). A test may give its own set as a `@Primary` bean. */
data class AdapterRegistry(
    val adapters: List<DexAdapter>,
)

/**
 * The indexer and the pool change stream as beans (architecture.md 7.8). The indexer is created here with the
 * settings, the provider pool, the stream pool, the adapter registry, the market store, and the [IndexStore]; `app`
 * starts it after the settings checks and the database setup (see `DexAggApplication`). Its `stop()` runs at shutdown.
 *
 * The stream pool is built here too, with a listener that forwards to the indexer once it exists. No session opens
 * before [Indexer.start] starts the stream.
 */
@Configuration(proxyBeanMethods = false)
class IndexerConfiguration {
    /** The adapters of the five FR-1 DEXes, in one list (architecture.md 6.5). */
    @Bean
    fun dexAdapters(): AdapterRegistry =
        AdapterRegistry(
            listOf(
                RaydiumAmmAdapter,
                RaydiumCpmmAdapter,
                RaydiumClmmAdapter(),
                OrcaWhirlpoolsAdapter(),
                MeteoraDlmmAdapter(),
            ),
        )

    /**
     * The indexer (architecture.md 7.8). It is created, not started: `DexAggApplication` starts it after the context
     * is ready, so the database setup has run.
     */
    @Bean(destroyMethod = "stop")
    fun indexer(
        store: IndexStore,
        rpc: SolanaRpc,
        adapters: AdapterRegistry,
        marketStore: MarketStore,
        rpcProperties: RpcProperties,
        indexingProperties: IndexingProperties,
        pricingProperties: PricingProperties,
        clock: Clock,
    ): Indexer {
        lateinit var indexer: Indexer
        val stream = poolChangeStream(adapters.adapters, rpcProperties, clock) { event -> indexer.onStreamEvent(event) }
        indexer =
            Indexer(
                store = store,
                rpc = rpc,
                stream = stream,
                adapters = adapters.adapters,
                marketStore = marketStore,
                clock = clock,
                settings =
                    IndexerSettings(
                        anchorMints = pricingProperties.usdAnchorMints.map(Pubkey::fromBase58),
                        liquidityLimitUsd = indexingProperties.liquidityLimitUsd,
                        fullReadTime = indexingProperties.fullReadTime,
                        discoveryInterval = indexingProperties.discoveryInterval,
                        registrySweepTime = indexingProperties.registrySweepTime,
                        priceInterval = indexingProperties.priceInterval,
                        publishInterval = indexingProperties.publishInterval,
                        readConcurrency = indexingProperties.readConcurrency,
                    ),
            )
        return indexer
    }

    /** The stream pool of 4.7: one subscription per DEX with its pool account size. */
    private fun poolChangeStream(
        adapters: List<DexAdapter>,
        rpcProperties: RpcProperties,
        clock: Clock,
        listener: StreamListener,
    ): PoolChangeStream =
        StreamPool(
            providers =
                rpcProperties.providers.map { provider ->
                    StreamProvider(provider.name, provider.kind.toRpcKind(), provider.wsUrl?.let(URI::create))
                },
            subscriptions =
                adapters.map { adapter ->
                    ProgramSubscription(
                        adapter.programId.toBase58(),
                        listOf(AccountFilter.DataSize(adapter.discovery.dataSize.toLong())),
                    )
                },
            listener = listener,
            clock = clock,
            probeInterval = rpcProperties.probeInterval,
            silenceLimit = rpcProperties.streamSilenceLimit,
        )

    private fun ProviderKind.toRpcKind(): RpcProviderKind =
        when (this) {
            ProviderKind.FREE -> RpcProviderKind.FREE
            ProviderKind.PAID -> RpcProviderKind.PAID
        }
}
