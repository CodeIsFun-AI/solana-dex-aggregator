package dexagg.app.web

import dexagg.core.market.ConstantProductTestPool
import dexagg.core.market.MarketSnapshot
import dexagg.core.market.PoolId
import dexagg.core.market.Token
import dexagg.core.market.TokenId
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import java.math.BigInteger
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

/** The fixed time of the quote tests, so `dataAgeMs` is exact. */
internal val QUOTE_NOW: Instant = Instant.parse("2026-11-06T12:00:00Z")

/** Replaces the system clock of the `QuoteService` bean with a fixed one. */
@TestConfiguration(proxyBeanMethods = false)
class QuoteTestClockConfiguration {
    @Bean
    @Primary
    fun fixedTestClock(): Clock = Clock.fixed(QUOTE_NOW, ZoneOffset.UTC)
}

internal const val SOL = "So11111111111111111111111111111111111111112"
internal const val USDC = "EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v"
internal const val BONK = "DezXAZ8z7PnrnRJjz3wXBoRgixCa6xjnB7YaB1pPB263"
internal const val JUP = "JUPyiwrYJFskUPiHa7hkeR8VUtAeFoSYbKedZNsDvCN"
internal const val USDT = "Es9vMFrzaCERmJfrF4H2FYD4KCoNkY11McCe8BenwNYB"
internal const val UNKNOWN_MINT = "11111111111111111111111111111111"

internal fun quoteToken(
    address: String,
    symbol: String,
    decimals: Int,
): Token = Token(TokenId("solana", address), symbol, decimals)

internal fun quotePool(
    address: String,
    tokenA: Token,
    tokenB: Token,
    reserveA: Long,
    reserveB: Long,
    dataTime: Instant? = QUOTE_NOW.minusSeconds(2),
    dex: String = "Raydium AMM v4",
    feeBps: Int = 0,
    maxAmountIn: Long? = null,
): ConstantProductTestPool =
    ConstantProductTestPool(
        id = PoolId("solana", address),
        tokenA = tokenA.id,
        tokenB = tokenB.id,
        reserveA = BigInteger.valueOf(reserveA),
        reserveB = BigInteger.valueOf(reserveB),
        feeBps = feeBps,
        dataTime = dataTime,
        maxAmountIn = maxAmountIn?.let { BigInteger.valueOf(it) },
        dex = dex,
    )

internal fun snapshotOf(vararg pools: ConstantProductTestPool): MarketSnapshot {
    val tokens = HashMap<TokenId, Token>()
    val all =
        mapOf(
            SOL to quoteToken(SOL, "SOL", 9),
            USDC to quoteToken(USDC, "USDC", 6),
            BONK to quoteToken(BONK, "BONK", 5),
            JUP to quoteToken(JUP, "JUP", 6),
            USDT to quoteToken(USDT, "USDT", 6),
        )
    for (pool in pools) {
        for (id in listOf(pool.tokenA, pool.tokenB)) tokens[id] = all[id.address] ?: Token(id, id.address.uppercase(), 6)
    }
    return MarketSnapshot(pools.toList(), tokens)
}

/**
 * The standard test snapshot: SOL → USDC (one hop), USDC → BONK (a second hop), and a separate
 * JUP → USDT pair that no path of at most 3 hops connects to SOL.
 */
internal fun standardQuoteSnapshot(): MarketSnapshot {
    val sol = quoteToken(SOL, "SOL", 9)
    val usdc = quoteToken(USDC, "USDC", 6)
    val bonk = quoteToken(BONK, "BONK", 5)
    val jup = quoteToken(JUP, "JUP", 6)
    val usdt = quoteToken(USDT, "USDT", 6)
    return snapshotOf(
        quotePool("pool-sol-usdc", sol, usdc, reserveA = 1_000_000, reserveB = 3_000_000),
        quotePool("pool-usdc-bonk", usdc, bonk, reserveA = 2_000_000, reserveB = 4_000_000, dex = "Orca Whirlpools"),
        quotePool("pool-jup-usdt", jup, usdt, reserveA = 1_000_000, reserveB = 1_000_000),
    )
}
