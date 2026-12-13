package com.example.financesmstracker.transfer

import com.example.financesmstracker.data.Transaction
import com.example.financesmstracker.parser.AccountType
import com.example.financesmstracker.parser.PaymentMethod
import com.example.financesmstracker.parser.TransactionType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CardPaymentMatchTest {
    private val t0 = 1_800_000_000_000L
    private fun credit(id: Long, hash: String, amount: Long = 100_000, last4: String = "8001", ts: Long = t0) =
        Transaction(
            id = id, amountPaise = amount, transactionType = TransactionType.CREDIT,
            paymentMethod = PaymentMethod.UPI, accountType = AccountType.CREDIT_CARD, bank = "ICICI",
            merchantName = "Credit Card Bill Payment", payeeId = null, accountLastFour = last4,
            refNumber = null, timestamp = ts, smsHash = hash, category = "TRANSFER", parserConfidence = 1f
        )

    @Test
    fun findsTheMarkedPaymentWhenTheCardConfirmationArrivesLater() {
        val marked = credit(1, "manual-card-payment:9")
        val found = CardPaymentMatch.findExisting(listOf(marked), 100_000, "8001", t0 + 3_600_000, onlyManual = true)
        assertEquals(1L, found?.id)
    }

    @Test
    fun ignoresDifferentAmountCardOrAFarAwayDate() {
        val marked = credit(1, "manual-card-payment:9")
        assertNull(CardPaymentMatch.findExisting(listOf(marked), 99_000, "8001", t0))
        assertNull(CardPaymentMatch.findExisting(listOf(marked), 100_000, "1234", t0))
        assertNull(CardPaymentMatch.findExisting(listOf(marked), 100_000, "8001", t0 + 4L * 86_400_000))
    }

    @Test
    fun theSmsSideOnlyMatchesMarkedRowsButTheButtonMatchesAnyCardCredit() {
        val issuer = credit(2, "card-bill-payment:abc")
        assertNull(CardPaymentMatch.findExisting(listOf(issuer), 100_000, "8001", t0, onlyManual = true))
        assertEquals(2L, CardPaymentMatch.findExisting(listOf(issuer), 100_000, "8001", t0)?.id)
    }

    @Test
    fun aConfirmationWithoutCardDigitsMatchesByIssuer() {
        val issuer = credit(3, "card-bill-payment:x")
        assertEquals(3L, CardPaymentMatch.findExisting(listOf(issuer), 100_000, null, t0, bank = "icici")?.id)
        assertNull(CardPaymentMatch.findExisting(listOf(issuer), 100_000, null, t0, bank = "SBI"))
        assertNull(CardPaymentMatch.findExisting(listOf(issuer), 100_000, null, t0))
    }

    @Test
    fun anEqualPaymentHoursLaterIsNotTheSameConfirmation() {
        val morning = credit(4, "card-bill-payment:abc:1", ts = t0)
        val later = t0 + 10 * 3_600_000
        // The "mark this debit" button still sees it (it only asks before adding another)...
        assertEquals(4L, CardPaymentMatch.findExisting(listOf(morning), 100_000, "8001", later)?.id)
        // ...but a new confirmation message hours later is a second payment.
        assertNull(CardPaymentMatch.findExisting(listOf(morning), 100_000, "8001", later, confirmationsAreOnePayment = true))
        // The same message arriving by a second route is still one payment.
        assertEquals(4L, CardPaymentMatch.findExisting(listOf(morning), 100_000, "8001", t0 + 30_000, confirmationsAreOnePayment = true)?.id)
    }

    @Test
    fun theSameMessageFromAnotherRouteIsFoundEvenWhenOnlyMarkedPaymentsMayMatch() {
        val fromNotification = credit(5, "card-bill-payment:abc:1", ts = t0 + 1_600)
        // The SMS arrives seconds later and must not add a second credit...
        assertEquals(5L, CardPaymentMatch.findExisting(listOf(fromNotification), 100_000, "8001", t0, onlyManual = true, confirmationsAreOnePayment = true)?.id)
        // ...but an equal payment hours later is a new one.
        assertNull(CardPaymentMatch.findExisting(listOf(fromNotification), 100_000, "8001", t0 + 10 * 3_600_000, onlyManual = true, confirmationsAreOnePayment = true))
    }
}
