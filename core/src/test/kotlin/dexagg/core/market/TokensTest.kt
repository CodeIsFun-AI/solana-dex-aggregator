package dexagg.core.market

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class TokensTest {
    @Test
    fun `token takes decimals from 0 to 255`() {
        assertEquals(0, Token(tokenId("a"), "A", 0).decimals)
        assertEquals(255, Token(tokenId("a"), "A", 255).decimals)
    }

    @Test
    fun `token refuses decimals outside 0 to 255`() {
        assertFailsWith<InvalidMarketDataException> { Token(tokenId("a"), "A", -1) }
        assertFailsWith<InvalidMarketDataException> { Token(tokenId("a"), "A", 256) }
    }

    @Test
    fun `token may have an empty symbol (PD-13)`() {
        assertEquals("", Token(tokenId("a"), "", 9).symbol)
    }

    @Test
    fun `token ids are equal by chain and address`() {
        assertEquals(TokenId("solana", "x"), TokenId("solana", "x"))
        kotlin.test.assertNotEquals(TokenId("solana", "x"), TokenId("other", "x"))
        kotlin.test.assertNotEquals(TokenId("solana", "x"), TokenId("solana", "X"))
    }
}
