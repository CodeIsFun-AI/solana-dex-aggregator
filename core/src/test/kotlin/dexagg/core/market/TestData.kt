package dexagg.core.market

import java.math.BigInteger
import java.time.Instant

internal fun tokenId(address: String): TokenId = TokenId("test", address)

internal fun token(
    address: String,
    symbol: String = address.uppercase(),
): Token = Token(tokenId(address), symbol, 6)

internal fun pool(
    address: String,
    tokenA: String,
    tokenB: String,
    dataTime: Instant? = Instant.parse("2026-11-02T10:00:00Z"),
): ConstantProductTestPool =
    ConstantProductTestPool(
        id = PoolId("test", address),
        tokenA = tokenId(tokenA),
        tokenB = tokenId(tokenB),
        reserveA = BigInteger.valueOf(1_000_000),
        reserveB = BigInteger.valueOf(1_000_000),
        feeBps = 30,
        dataTime = dataTime,
    )

internal fun tokenMap(vararg addresses: String): Map<TokenId, Token> = addresses.map { token(it) }.associateBy { it.id }
