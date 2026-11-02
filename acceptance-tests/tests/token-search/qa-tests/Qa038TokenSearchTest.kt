package dexagg.core.search.qa038

// QA acceptance tests for SOLANADEXA-38: token search in the core (architecture.md 5.5, SOLANADEXA-12).
// Written by QA from the task's criteria. They use only the public API of `core` (TokenSearch,
// TokenSearchResult, MarketSnapshot, Token, TokenId, Pool, ChainRules), QA's own Pool and QA's own
// ChainRules. The spec `acceptance-tests/tests/token-search/solanadexa-38-token-search.spec.ts` copies
// this file into a clean clone of the commit under test and runs it there.
// Every test name starts with its scenario ID.

import dexagg.core.market.ChainRules
import dexagg.core.market.MarketSnapshot
import dexagg.core.market.Pool
import dexagg.core.market.PoolId
import dexagg.core.market.QuoteResult
import dexagg.core.market.Token
import dexagg.core.market.TokenId
import dexagg.core.search.TokenSearch
import dexagg.core.search.TokenSearchResult
import java.math.BigInteger
import java.time.Instant
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame

private const val CHAIN = "qachain"

/** QA's own chain rules: an address is 32 to 44 base58 characters. */
private class QaChainRules(
    private val addressCheck: (String) -> Boolean = { BASE58.matches(it) },
) : ChainRules {
    override val chain: String = CHAIN
    override val maxTokenAmount: BigInteger = BigInteger("18446744073709551615")

    override fun looksLikeAddress(text: String): Boolean = addressCheck(text)

    companion object {
        val BASE58 = Regex("[1-9A-HJ-NP-Za-km-z]{32,44}")
    }
}

/** QA's own simple pool. */
private class QaPool(
    address: String,
    override val tokenA: TokenId,
    override val tokenB: TokenId,
) : Pool {
    override val id: PoolId = PoolId(CHAIN, address)
    override val dataTime: Instant? = Instant.parse("2026-11-02T10:00:00Z")
    override val dex: String = "QA DEX"

    override fun quote(
        input: TokenId,
        amountIn: BigInteger,
    ): QuoteResult = QuoteResult.Filled(amountIn)
}

// Base58 addresses of 44 characters, each one looks like an address.
private const val USDC_A = "EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v"
private const val USDC_B = "7kbnvuGBxxj8AG9qp8Scn56muWGaRaFqxg1FsRp3PaFT"
private const val USDC_C = "Bn9vWqd2X1aJjaoHt8ZZnyZqhxkS3gCfWRcCZmQmPzSS"
private const val SOL = "So11111111111111111111111111111111111111112"
private const val NO_SYMBOL = "9xQeWvG816bUx9EPjHmaT23yvVM2ZWbrrpZb9PusVFin"
private const val NO_POOL = "HhJpBhRRn4g56VmyYt9xT5Rg6hT5f7xYDvgcPzkPz2Mx"
private const val UNKNOWN = "4k3Dyjzvzp8eMZWUXbBCjEvwSkkk59S5iCNLY3QrkX6R"
private const val WIF = "EKpQGSJtjMFqKZ9KQanSqYXRcF8fBopzLHYxdM65zcjm"

private fun id(address: String) = TokenId(CHAIN, address)

private fun token(
    address: String,
    symbol: String,
) = Token(id(address), symbol, 6)

/**
 * A snapshot where every given token has a pool with SOL. Tokens in [noPool] are in the token map
 * but have no pool.
 */
private fun snapshot(
    tokens: List<Token>,
    noPool: List<Token> = emptyList(),
): MarketSnapshot {
    val sol = token(SOL, "SOL")
    val pooled = tokens.filter { it.id != sol.id }
    val pools = pooled.mapIndexed { index, t -> QaPool("pool$index", sol.id, t.id) }
    val map = (listOf(sol) + pooled + noPool).associateBy { it.id }
    return MarketSnapshot(pools, map)
}

private fun symbolTokens(result: TokenSearchResult): List<Token> {
    val symbolResult = result as? TokenSearchResult.SymbolResult
    return symbolResult?.tokens ?: throw AssertionError("expected a symbol result, got $result")
}

private fun addressToken(result: TokenSearchResult): Token {
    val addressResult = result as? TokenSearchResult.AddressResult
    return addressResult?.token ?: throw AssertionError("expected an address result, got $result")
}

class Qa038TokenSearchTest {
    private val search = TokenSearch(QaChainRules())

    private val usdcA = token(USDC_A, "USDC")
    private val usdcB = token(USDC_B, "USDC")
    private val usdcC = token(USDC_C, "usdc")
    private val noSymbol = token(NO_SYMBOL, "")
    private val wif = token(WIF, "WIF")
    private val noPool = token(NO_POOL, "USDC")
    private val market = snapshot(listOf(usdcC, wif, usdcA, noSymbol, usdcB), noPool = listOf(noPool))

    @Test
    fun `Q-038-1 SOLANADEXA-12 AC 1 a shared symbol returns every token with its address sorted by address`() {
        val found = symbolTokens(search.search(market, "USDC"))
        val expected = listOf(usdcA, usdcB, usdcC).sortedBy { it.id.address }
        assertEquals(expected, found)
        assertEquals(expected.map { it.id.address }, found.map { it.id.address })
        assertEquals(listOf(CHAIN, CHAIN, CHAIN), found.map { it.id.chain })
    }

    @Test
    fun `Q-038-2 SOLANADEXA-12 AC 2 a token with no indexed pool is never returned`() {
        assertEquals(false, symbolTokens(search.search(market, "USDC")).any { it.id.address == NO_POOL })
        assertSame(TokenSearchResult.TokenNotFound, search.search(market, NO_POOL))
        assertNull(search.findByAddress(market, NO_POOL))
        // A token with no pool whose address does not look like an address: also not found.
        val odd = token("odd-address", "ODD")
        val withOdd = snapshot(listOf(usdcA), noPool = listOf(odd))
        assertEquals(emptyList(), symbolTokens(search.search(withOdd, "ODD")))
        assertEquals(emptyList(), symbolTokens(search.search(withOdd, "odd-address")))
        assertNull(search.findByAddress(withOdd, "odd-address"))
    }

    @Test
    fun `Q-038-3 SOLANADEXA-12 AC 3 the address of a token in the snapshot returns exactly that token`() {
        assertEquals(usdcB, addressToken(search.search(market, USDC_B)))
        assertEquals(wif, addressToken(search.search(market, WIF)))
        assertEquals(usdcB, search.findByAddress(market, USDC_B))
        assertEquals(wif, search.findByAddress(market, WIF))
    }

    @Test
    fun `Q-038-4 SOLANADEXA-12 AC 3 an address that does not look like an address is still found exactly`() {
        val odd = token("odd-address", "ODD")
        val withOdd = snapshot(listOf(odd))
        assertEquals(odd, addressToken(search.search(withOdd, "odd-address")))
        assertEquals(odd, search.findByAddress(withOdd, "odd-address"))
    }

    @Test
    fun `Q-038-5 SOLANADEXA-12 AC 4 an unknown address-like query gives token not found`() {
        assertSame(TokenSearchResult.TokenNotFound, search.search(market, UNKNOWN))
        assertNull(search.findByAddress(market, UNKNOWN))
    }

    @Test
    fun `Q-038-6 SOLANADEXA-12 AC 4 an address in other case is not an exact match and gives token not found`() {
        val lower = SOL.lowercase(Locale.ROOT)
        assertSame(TokenSearchResult.TokenNotFound, search.search(market, lower))
        assertNull(search.findByAddress(market, lower))
    }

    @Test
    fun `Q-038-7 SOLANADEXA-12 AC 4 an address-like query that equals a symbol gives token not found`() {
        // Step 3 comes before step 4.
        val strange = token(USDC_A, UNKNOWN)
        val withStrange = snapshot(listOf(strange))
        assertSame(TokenSearchResult.TokenNotFound, search.search(withStrange, UNKNOWN))
    }

    @Test
    fun `Q-038-8 SOLANADEXA-12 AC 6 a symbol search ignores case`() {
        val expected = listOf(usdcA, usdcB, usdcC).sortedBy { it.id.address }
        for (query in listOf("usdc", "USDC", "UsDc", "uSDC")) {
            assertEquals(expected, symbolTokens(search.search(market, query)), "query $query")
        }
    }

    @Test
    fun `Q-038-9 SOLANADEXA-12 AC 6 a symbol search finds only the whole symbol`() {
        for (query in listOf("USD", "usd", "U", "SDC", "USDCX", "USDC1")) {
            assertEquals(emptyList(), symbolTokens(search.search(market, query)), "query $query")
        }
    }

    @Test
    fun `Q-038-10 SOLANADEXA-12 AC 6 ignoring case uses Locale ROOT also on a Turkish default locale`() {
        val before = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"))
            assertEquals(listOf(wif), symbolTokens(search.search(market, "wif")))
            assertEquals(listOf(wif), symbolTokens(search.search(market, "WIF")))
            val iToken = token(USDC_A, "wif")
            assertEquals(listOf(iToken), symbolTokens(search.search(snapshot(listOf(iToken)), "WIF")))
        } finally {
            Locale.setDefault(before)
        }
    }

    @Test
    fun `Q-038-11 SOLANADEXA-12 AC 7 a token with an empty symbol is found by address`() {
        assertEquals(noSymbol, addressToken(search.search(market, NO_SYMBOL)))
        assertEquals("", addressToken(search.search(market, NO_SYMBOL)).symbol)
        assertEquals(noSymbol, search.findByAddress(market, NO_SYMBOL))
    }

    @Test
    fun `Q-038-12 SOLANADEXA-12 AC 7 a token with an empty symbol is never found by a symbol query`() {
        for (query in listOf("", " ", "   ", "\t")) {
            assertEquals(emptyList(), symbolTokens(search.search(market, query)), "query '$query'")
        }
        for (query in listOf("USDC", "WIF", "SOL", "x")) {
            val found = symbolTokens(search.search(market, query))
            assertEquals(false, found.any { it.id.address == NO_SYMBOL }, "query $query")
        }
        // Only empty-symbol tokens in the snapshot, besides SOL: no symbol query finds them.
        val only = snapshot(listOf(noSymbol))
        assertEquals(emptyList(), symbolTokens(search.search(only, "")))
    }

    @Test
    fun `Q-038-13 technical a query of 65 characters gives an empty symbol result`() {
        val long65 = "A".repeat(65)
        val withLong = snapshot(listOf(token(USDC_A, long65)))
        assertEquals(emptyList(), symbolTokens(search.search(withLong, long65)))
        // Step 1 comes before step 2: a token address of 65 characters is not found either.
        val longAddressToken = token("b".repeat(65), "LONG")
        val withLongAddress = snapshot(listOf(longAddressToken))
        assertEquals(emptyList(), symbolTokens(search.search(withLongAddress, "b".repeat(65))))
    }

    @Test
    fun `Q-038-14 technical a query of 64 characters is searched`() {
        val long64 = "A".repeat(64)
        val longToken = token(USDC_A, long64)
        val withLong = snapshot(listOf(longToken))
        assertEquals(listOf(longToken), symbolTokens(search.search(withLong, long64)))
        assertEquals(listOf(longToken), symbolTokens(search.search(withLong, long64.lowercase(Locale.ROOT))))
    }

    @Test
    fun `Q-038-15 technical spaces at the ends are trimmed before every step`() {
        val expected = listOf(usdcA, usdcB, usdcC).sortedBy { it.id.address }
        assertEquals(expected, symbolTokens(search.search(market, "  usdc  ")))
        assertEquals(usdcB, addressToken(search.search(market, "  $USDC_B ")))
        assertSame(TokenSearchResult.TokenNotFound, search.search(market, " $UNKNOWN  "))
        // 64 characters with spaces at the ends: trimmed to 64, so it is searched.
        val long64 = "A".repeat(64)
        val longToken = token(USDC_A, long64)
        assertEquals(listOf(longToken), symbolTokens(search.search(snapshot(listOf(longToken)), "  $long64  ")))
    }

    @Test
    fun `Q-038-16 SOLANADEXA-12 no token matches the symbol gives an empty symbol result`() {
        assertEquals(emptyList(), symbolTokens(search.search(market, "BONK")))
    }

    @Test
    fun `Q-038-17 SOLANADEXA-12 first start an empty snapshot finds nothing`() {
        val empty = MarketSnapshot.EMPTY
        assertEquals(emptyList(), symbolTokens(search.search(empty, "USDC")))
        assertSame(TokenSearchResult.TokenNotFound, search.search(empty, USDC_A))
        assertNull(search.findByAddress(empty, USDC_A))
    }

    @Test
    fun `Q-038-18 ChainRules come from the constructor`() {
        val everythingIsAddress = TokenSearch(QaChainRules { true })
        val nothingIsAddress = TokenSearch(QaChainRules { false })
        assertSame(TokenSearchResult.TokenNotFound, everythingIsAddress.search(market, "USDC"))
        assertEquals(usdcA, addressToken(everythingIsAddress.search(market, USDC_A)))
        assertEquals(emptyList(), symbolTokens(nothingIsAddress.search(market, UNKNOWN)))
        assertEquals(usdcA, addressToken(nothingIsAddress.search(market, USDC_A)))
    }
}
