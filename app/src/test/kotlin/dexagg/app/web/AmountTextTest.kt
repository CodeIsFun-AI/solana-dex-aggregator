package dexagg.app.web

import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.math.BigInteger
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * SOLANADEXA-75 R1-1: the one 8.3 amount text check that both `/api/v1/quote` and `/api/v1/compare` use.
 * It is 1 to 30 digits `0-9`; a missing text or any other form gives `null`.
 */
class AmountTextTest {
    @Test
    fun `a text of 1 to 30 digits is a whole number`() {
        assertEquals(BigInteger("7"), parseAmountText("7"))
        assertEquals(BigInteger.ZERO, parseAmountText("0"))
        assertEquals(BigInteger("1".repeat(30)), parseAmountText("1".repeat(30)))
    }

    @ParameterizedTest
    @ValueSource(strings = ["", " ", "abc", "1a", "-5", "+5", "1.5", "1,2", " 5", "5 "])
    fun `a text that is not only digits is not an amount`(text: String) {
        assertNull(parseAmountText(text))
    }

    @Test
    fun `a missing text is not an amount`() {
        assertNull(parseAmountText(null))
    }

    @Test
    fun `31 digits are too long`() {
        assertNull(parseAmountText("1".repeat(31)))
    }
}
