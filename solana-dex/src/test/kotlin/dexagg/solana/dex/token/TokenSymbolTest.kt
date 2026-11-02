package dexagg.solana.dex.token

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class TokenSymbolTest {
    @Test
    fun `SOLANADEXA-12 AC 6 first found wins - mint metadata before Metaplex`() {
        assertEquals("AAA", TokenSymbol.resolve("AAA", "BBB"))
        assertEquals("BBB", TokenSymbol.resolve(null, "BBB"))
    }

    @Test
    fun `SOLANADEXA-12 AC 7 no metadata gives an empty symbol`() {
        assertEquals("", TokenSymbol.resolve(null, null))
    }

    @Test
    fun `zero characters and spaces at the ends are removed, not inside`() {
        assertEquals("USDC", TokenSymbol.clean("USDC\u0000\u0000\u0000"))
        assertEquals("US DC", TokenSymbol.clean(" \u0000 US DC \u0000 "))
        assertEquals("", TokenSymbol.clean("\u0000 \u0000"))
    }
}
