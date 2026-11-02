package dexagg.core.search

import dexagg.core.market.ChainRules
import dexagg.core.market.ConstantProductTestPool
import dexagg.core.market.MarketSnapshot
import dexagg.core.market.PoolId
import dexagg.core.market.Token
import dexagg.core.market.TokenId
import dexagg.core.search.TokenSearchResult.AddressResult
import dexagg.core.search.TokenSearchResult.SymbolResult
import dexagg.core.search.TokenSearchResult.TokenNotFound
import java.math.BigInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** A small fake chain: an address is 8 to 12 lower-case letters or digits that starts with `addr`. */
private object FakeChainRules : ChainRules {
    override val chain: String = "fake"
    override val maxTokenAmount: BigInteger = BigInteger.valueOf(Long.MAX_VALUE)

    override fun looksLikeAddress(text: String): Boolean = Regex("addr[a-z0-9]{4,8}").matches(text)
}

private fun token(
    address: String,
    symbol: String,
): Token = Token(TokenId(FakeChainRules.chain, address), symbol, 6)

class TokenSearchTest {
    private val usdcB = token("addrusdcb", "USDC")
    private val usdcA = token("addrusdca", "USDC")
    private val usdcLower = token("addrusdcc", "usdc")
    private val sol = token("addrsol1", "SOL")
    private val noSymbol = token("addrnosym", "")
    private val notIndexed = token("addrlonely", "LONE")

    // A symbol that is not address-like on the fake chain but equals an address text: "MixedCase".
    private val mixedCase = token("MixedCase", "MIX")

    private val tokens = listOf(usdcB, usdcA, usdcLower, sol, noSymbol, notIndexed, mixedCase)

    private val snapshot =
        MarketSnapshot(
            listOf(
                pool("p1", usdcB, sol),
                pool("p2", usdcA, sol),
                pool("p3", usdcLower, sol),
                pool("p4", noSymbol, sol),
                pool("p5", mixedCase, sol),
            ),
            // notIndexed is in the token map but has no pool, so it is not in the snapshot (FR-17).
            tokens.associateBy { it.id },
        )

    private val search = TokenSearch(FakeChainRules)

    @Test
    fun `SOLANADEXA-12 AC 1 a symbol shared by several tokens returns all of them sorted by address`() {
        val result = search.search(snapshot, "USDC")
        assertEquals(SymbolResult(listOf(usdcA, usdcB, usdcLower)), result)
        assertEquals(listOf("addrusdca", "addrusdcb", "addrusdcc"), (result as SymbolResult).tokens.map { it.id.address })
    }

    @Test
    fun `SOLANADEXA-12 AC 2 a token with no indexed pool is never returned by symbol or by address`() {
        assertEquals(SymbolResult(emptyList()), search.search(snapshot, "LONE"))
        assertEquals(TokenNotFound, search.search(snapshot, "addrlonely"))
        assertNull(search.findByAddress(snapshot, "addrlonely"))
    }

    @Test
    fun `SOLANADEXA-12 AC 3 the address of a token in the snapshot returns exactly that token`() {
        assertEquals(AddressResult(usdcA), search.search(snapshot, "addrusdca"))
        assertEquals(AddressResult(sol), search.search(snapshot, "addrsol1"))
        assertEquals(usdcA, search.findByAddress(snapshot, "addrusdca"))
    }

    @Test
    fun `SOLANADEXA-12 AC 3 an address match needs the same case`() {
        assertEquals(AddressResult(mixedCase), search.search(snapshot, "MixedCase"))
        // Not the same case, not address-like: step 4, symbol search, finds nothing.
        assertEquals(SymbolResult(emptyList()), search.search(snapshot, "mixedcase"))
        assertNull(search.findByAddress(snapshot, "mixedcase"))
    }

    @Test
    fun `SOLANADEXA-12 AC 4 an unknown address-like query gives token not found`() {
        assertEquals(TokenNotFound, search.search(snapshot, "addrunknown"))
        assertNull(search.findByAddress(snapshot, "addrunknown"))
    }

    @Test
    fun `SOLANADEXA-12 AC 4 step 2 comes before step 3 and step 3 before step 4`() {
        // A known address that also looks like an address gives the token, not "token not found".
        assertEquals(AddressResult(usdcB), search.search(snapshot, "addrusdcb"))
        // An address-like query that equals no address gives "token not found", even if a symbol matches.
        val addressLikeSymbol = token("tokenx", "addrsymb")
        val withSymbol = MarketSnapshot(listOf(pool("px", addressLikeSymbol, sol)), listOf(addressLikeSymbol, sol).associateBy { it.id })
        assertEquals(TokenNotFound, search.search(withSymbol, "addrsymb"))
    }

    @Test
    fun `SOLANADEXA-12 AC 6 symbol search ignores case and needs the whole symbol`() {
        assertEquals(SymbolResult(listOf(usdcA, usdcB, usdcLower)), search.search(snapshot, "usdc"))
        assertEquals(SymbolResult(listOf(usdcA, usdcB, usdcLower)), search.search(snapshot, "UsDc"))
        assertEquals(SymbolResult(emptyList()), search.search(snapshot, "USD"))
        assertEquals(SymbolResult(emptyList()), search.search(snapshot, "USDCX"))
        assertEquals(SymbolResult(listOf(sol)), search.search(snapshot, "sol"))
    }

    @Test
    fun `SOLANADEXA-12 AC 6 case is ignored with Locale ROOT, also on a Turkish default locale`() {
        val dotless = token("addrturk1", "IIQ")
        val withTurkish = MarketSnapshot(listOf(pool("pt", dotless, sol)), listOf(dotless, sol).associateBy { it.id })
        val before = java.util.Locale.getDefault()
        try {
            java.util.Locale.setDefault(java.util.Locale.forLanguageTag("tr-TR"))
            assertEquals(SymbolResult(listOf(dotless)), search.search(withTurkish, "iiq"))
        } finally {
            java.util.Locale.setDefault(before)
        }
    }

    @Test
    fun `SOLANADEXA-12 AC 7 a token with an empty symbol is found by address and never by a symbol query`() {
        assertEquals(AddressResult(noSymbol), search.search(snapshot, "addrnosym"))
        assertEquals(noSymbol, search.findByAddress(snapshot, "addrnosym"))
        assertEquals("", noSymbol.symbol)
        assertEquals(SymbolResult(emptyList()), search.search(snapshot, ""))
        assertEquals(SymbolResult(emptyList()), search.search(snapshot, "   "))
    }

    @Test
    fun `an empty snapshot finds nothing`() {
        assertEquals(TokenNotFound, search.search(MarketSnapshot.EMPTY, "addrusdca"))
        assertEquals(SymbolResult(emptyList()), search.search(MarketSnapshot.EMPTY, "USDC"))
        assertNull(search.findByAddress(MarketSnapshot.EMPTY, "addrusdca"))
    }

    @Test
    fun `spaces at the ends of the query are trimmed`() {
        assertEquals(SymbolResult(listOf(usdcA, usdcB, usdcLower)), search.search(snapshot, "  usdc  "))
        assertEquals(AddressResult(usdcA), search.search(snapshot, " addrusdca\t"))
        assertEquals(TokenNotFound, search.search(snapshot, "  addrunknown "))
    }

    @Test
    fun `a query of 65 characters gives an empty symbol result and 64 characters is searched`() {
        val symbol64 = "S".repeat(64)
        val long = token("addrlong1", symbol64)
        val withLong = MarketSnapshot(listOf(pool("pl", long, sol)), listOf(long, sol).associateBy { it.id })
        assertEquals(SymbolResult(listOf(long)), search.search(withLong, symbol64))
        assertEquals(SymbolResult(emptyList()), search.search(withLong, symbol64 + "S"))
        // 64 characters after trimming are still searched.
        assertEquals(SymbolResult(listOf(long)), search.search(withLong, "  $symbol64  "))
    }

    @Test
    fun `a 65 character query equal to a token address gives an empty symbol result`() {
        val address65 = "A".repeat(65)
        val longAddress = token(address65, "LONGADDR")
        val withLong = MarketSnapshot(listOf(pool("pa", longAddress, sol)), listOf(longAddress, sol).associateBy { it.id })
        assertEquals(SymbolResult(emptyList()), search.search(withLong, address65))
    }

    private fun pool(
        address: String,
        tokenA: Token,
        tokenB: Token,
    ): ConstantProductTestPool =
        ConstantProductTestPool(
            id = PoolId(FakeChainRules.chain, address),
            tokenA = tokenA.id,
            tokenB = tokenB.id,
            reserveA = BigInteger.valueOf(1_000),
            reserveB = BigInteger.valueOf(1_000),
        )
}
