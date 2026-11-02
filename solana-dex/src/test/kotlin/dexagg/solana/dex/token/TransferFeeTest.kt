package dexagg.solana.dex.token

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.math.BigInteger
import kotlin.test.assertEquals

class TransferFeeTest {
    private fun fee(
        epoch: Long,
        max: Long,
        bps: Int,
    ) = TransferFee(BigInteger.valueOf(epoch), BigInteger.valueOf(max), bps)

    private fun amount(value: Long) = BigInteger.valueOf(value)

    @Test
    fun `0 basis points give no fee`() {
        assertEquals(BigInteger.ZERO, fee(1, 1_000, 0).feeFor(amount(1_000_000)))
    }

    @Test
    fun `fee rounds up`() {
        // 1 * 1 / 10,000 = 0.0001 -> 1; 10,001 * 1 / 10,000 = 1.0001 -> 2; 10,000 * 1 / 10,000 = 1 exactly.
        val f = fee(1, 1_000_000, 1)
        assertEquals(amount(1), f.feeFor(amount(1)))
        assertEquals(amount(2), f.feeFor(amount(10_001)))
        assertEquals(amount(1), f.feeFor(amount(10_000)))
        assertEquals(amount(0), f.feeFor(amount(0)))
    }

    @Test
    fun `fee is 1 percent for 100 basis points`() {
        assertEquals(amount(10_000), fee(1, 1_000_000, 100).feeFor(amount(1_000_000)))
    }

    @Test
    fun `fee is capped at the maximum fee`() {
        assertEquals(amount(500), fee(1, 500, 100).feeFor(amount(1_000_000)))
        assertEquals(amount(500), fee(1, 500, 100).feeFor(amount(50_000))) // exactly the cap
    }

    @Test
    fun `largest u64 amount with 10000 basis points does not overflow`() {
        val max = BigInteger("18446744073709551615")
        assertEquals(max, TransferFee(BigInteger.ONE, max, 10_000).feeFor(max))
    }

    @Test
    fun `negative amount is refused`() {
        assertThrows<IllegalArgumentException> { fee(1, 1, 1).feeFor(amount(-1)) }
    }

    @Test
    fun `SOLANADEXA-13 AC 8 older fee before the newer epoch, newer fee from it`() {
        val config = TransferFeeConfig(older = fee(10, 1_000_000, 100), newer = fee(20, 1_000_000, 200))
        val a = amount(1_000_000)
        assertEquals(amount(10_000), config.fee(a, 0))
        assertEquals(amount(10_000), config.fee(a, 19))
        assertEquals(amount(20_000), config.fee(a, 20)) // epoch exactly at the newer fee's epoch
        assertEquals(amount(20_000), config.fee(a, 21))
    }

    @Test
    fun `SOLANADEXA-13 AC 8 cap of the older and the newer fee`() {
        val config = TransferFeeConfig(older = fee(10, 5_000, 100), newer = fee(20, 100, 200))
        assertEquals(amount(5_000), config.fee(amount(1_000_000), 15))
        assertEquals(amount(100), config.fee(amount(1_000_000), 25))
    }

    @Test
    fun `newer fee with the largest u64 epoch is not yet active`() {
        val never = TransferFee(BigInteger("18446744073709551615"), BigInteger.TEN, 5_000)
        val config = TransferFeeConfig(older = fee(1, 1_000, 100), newer = never)
        assertEquals(amount(100), config.fee(amount(10_000), Long.MAX_VALUE))
    }
}
