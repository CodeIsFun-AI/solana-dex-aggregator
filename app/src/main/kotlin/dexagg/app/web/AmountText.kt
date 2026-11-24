package dexagg.app.web

import java.math.BigInteger

/**
 * The amount text check of architecture.md 8.3: 1 to 30 digits `0-9`.
 *
 * It has one home because `/api/v1/quote` (8.3) and `/api/v1/compare` (8.5.3, "same parameters and checks as
 * 8.3") must always use the same rule. A missing text or any other form (a sign, a dot, a letter, a space)
 * gives `null`, and the endpoint answers `AMOUNT_NOT_VALID`.
 */
internal fun parseAmountText(text: String?): BigInteger? = if (text != null && AMOUNT_TEXT.matches(text)) BigInteger(text) else null

private val AMOUNT_TEXT = Regex("[0-9]{1,30}")
