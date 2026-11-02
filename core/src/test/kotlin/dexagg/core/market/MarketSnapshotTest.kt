package dexagg.core.market

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MarketSnapshotTest {
    private val ab1 = pool("ab1", "a", "b")
    private val ab2 = pool("ab2", "b", "a")
    private val bc = pool("bc", "b", "c")
    private val snapshot = MarketSnapshot(listOf(ab1, ab2, bc), tokenMap("a", "b", "c"))

    @Test
    fun `pools between two tokens are the same for both token orders`() {
        assertEquals(listOf(ab1, ab2), snapshot.poolsBetween(tokenId("a"), tokenId("b")))
        assertEquals(listOf(ab1, ab2), snapshot.poolsBetween(tokenId("b"), tokenId("a")))
        assertEquals(listOf(bc), snapshot.poolsBetween(tokenId("b"), tokenId("c")))
        assertEquals(listOf(bc), snapshot.poolsBetween(tokenId("c"), tokenId("b")))
    }

    @Test
    fun `pools between two tokens with no common pool is empty`() {
        assertTrue(snapshot.poolsBetween(tokenId("a"), tokenId("c")).isEmpty())
        assertTrue(snapshot.poolsBetween(tokenId("a"), tokenId("unknown")).isEmpty())
        assertTrue(snapshot.poolsBetween(tokenId("a"), tokenId("a")).isEmpty())
    }

    @Test
    fun `pools of a token are every pool on either side`() {
        assertEquals(listOf(ab1, ab2), snapshot.poolsOf(tokenId("a")))
        assertEquals(listOf(ab1, ab2, bc), snapshot.poolsOf(tokenId("b")))
        assertEquals(listOf(bc), snapshot.poolsOf(tokenId("c")))
        assertTrue(snapshot.poolsOf(tokenId("unknown")).isEmpty())
    }

    @Test
    fun `token for an address`() {
        assertEquals(token("a"), snapshot.token(tokenId("a")))
        assertNull(snapshot.token(tokenId("unknown")))
        assertNull(snapshot.token(TokenId("other-chain", "a")))
    }

    @Test
    fun `snapshot holds every pool`() {
        assertEquals(listOf(ab1, ab2, bc), snapshot.pools)
    }

    @Test
    fun `FR-17 a token with no pool is not in the snapshot`() {
        val withExtra = MarketSnapshot(listOf(ab1), tokenMap("a", "b", "lonely"))
        assertNull(withExtra.token(tokenId("lonely")))
        assertEquals(setOf(token("a"), token("b")), withExtra.tokens.toSet())
    }

    @Test
    fun `building fails when a pool token is not in the token map`() {
        val error = assertFailsWith<InvalidMarketDataException> { MarketSnapshot(listOf(ab1, bc), tokenMap("a", "b")) }
        assertTrue(error.message!!.contains("test:c"), error.message)
    }

    @Test
    fun `building fails when a token map key does not match the token`() {
        assertFailsWith<InvalidMarketDataException> {
            MarketSnapshot(listOf(ab1), mapOf(tokenId("a") to token("a"), tokenId("b") to token("x")))
        }
    }

    @Test
    fun `building fails when a pool is given twice`() {
        assertFailsWith<InvalidMarketDataException> { MarketSnapshot(listOf(ab1, ab1), tokenMap("a", "b")) }
    }

    @Test
    fun `building fails when a pool has the same token on both sides`() {
        assertFailsWith<InvalidMarketDataException> { MarketSnapshot(listOf(pool("aa", "a", "a")), tokenMap("a")) }
    }

    @Test
    fun `snapshot does not change when the given list and map change`() {
        val pools = mutableListOf<Pool>(ab1)
        val tokens = tokenMap("a", "b", "c").toMutableMap()
        val built = MarketSnapshot(pools, tokens)
        pools.add(bc)
        tokens.remove(tokenId("a"))
        assertEquals(listOf(ab1), built.pools)
        assertEquals(token("a"), built.token(tokenId("a")))
        assertTrue(built.poolsOf(tokenId("c")).isEmpty())
    }

    @Test
    fun `empty snapshot has no pool and no token`() {
        assertTrue(MarketSnapshot.EMPTY.pools.isEmpty())
        assertTrue(MarketSnapshot.EMPTY.tokens.isEmpty())
        assertTrue(MarketSnapshot.EMPTY.poolsOf(tokenId("a")).isEmpty())
    }
}
