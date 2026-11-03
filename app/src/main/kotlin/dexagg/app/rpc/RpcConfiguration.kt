package dexagg.app.rpc

import dexagg.app.settings.ProviderKind
import dexagg.app.settings.RpcProperties
import dexagg.solana.rpc.PoolProvider
import dexagg.solana.rpc.RpcProviderInfo
import dexagg.solana.rpc.RpcProviderKind
import dexagg.solana.rpc.RpcProviderPool
import dexagg.solana.rpc.RpcStatisticsCollector
import dexagg.solana.rpc.SolanaRpcClient
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.net.URI
import java.time.Clock

/**
 * The Solana RPC access of the service (architecture.md 4.2, 4.3), built from `dexagg.rpc.*`: one statistics
 * collector, and one provider pool whose provider clients all report to that collector. The pool's probe starts with
 * the service and stops at shutdown.
 */
@Configuration(proxyBeanMethods = false)
class RpcConfiguration {
    /** The provider statistics, counted from the start of the service. */
    @Bean
    fun rpcStatisticsCollector(rpcProperties: RpcProperties): RpcStatisticsCollector =
        RpcStatisticsCollector(
            providers = rpcProperties.providers.map { RpcProviderInfo(it.name, it.kind.toRpcKind()) },
            clock = Clock.systemUTC(),
        )

    /** The provider pool: the [dexagg.solana.rpc.SolanaRpc] every other part uses. */
    @Bean(initMethod = "start", destroyMethod = "close")
    fun rpcProviderPool(
        rpcProperties: RpcProperties,
        rpcStatisticsCollector: RpcStatisticsCollector,
    ): RpcProviderPool {
        val providers =
            rpcProperties.providers.map { provider ->
                PoolProvider(
                    name = provider.name,
                    kind = provider.kind.toRpcKind(),
                    rpc =
                        SolanaRpcClient(
                            name = provider.name,
                            url = URI.create(provider.url),
                            requestTimeout = rpcProperties.requestTimeout,
                            observer = rpcStatisticsCollector,
                            scanTimeout = rpcProperties.scanTimeout,
                        ),
                    maxAccounts = provider.maxAccounts,
                )
            }
        return RpcProviderPool(providers, rpcProperties.probeInterval)
    }

    private fun ProviderKind.toRpcKind(): RpcProviderKind =
        when (this) {
            ProviderKind.FREE -> RpcProviderKind.FREE
            ProviderKind.PAID -> RpcProviderKind.PAID
        }
}
