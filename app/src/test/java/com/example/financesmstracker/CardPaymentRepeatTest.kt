package com.example.financesmstracker

import com.example.financesmstracker.data.Transaction
import com.example.financesmstracker.parser.AccountType
import com.example.financesmstracker.parser.PaymentMethod
import com.example.financesmstracker.parser.TransactionType
import com.example.financesmstracker.transfer.CardPaymentMatch
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CardPaymentRepeatTest {
    private val now = 1_800_000_000_000L
    private fun row(id: Long, type: TransactionType, account: AccountType, digits: String?) = Transaction(
        id = id, amountPaise = 1_530_800, transactionType = type, paymentMethod = PaymentMethod.UPI,
        accountType = account, bank = "INDUSIND", merchantName = "x", payeeId = null, accountLastFour = digits,
        refNumber = null, timestamp = now, smsHash = "h$id", category = null, parserConfidence = 1f
    )

    private val bankDebit = row(1, TransactionType.DEBIT, AccountType.BANK_ACCOUNT, "3370")

    @Test
    fun aNoticeWithCardDigitsIsTheSamePaymentAsACreditThatNamedNone() {
        val noDigits = row(2, TransactionType.CREDIT, AccountType.CREDIT_CARD, null)
        assertTrue(CardPaymentMatch.isRepeatOfRecorded(listOf(bankDebit, noDigits), 1_530_800, "3526", "INDUSIND", now + 60_000))
    }

    @Test
    fun aNoticeWithNoDigitsIsTheSamePaymentAsACreditThatNamedTheCard() {
        val named = row(2, TransactionType.CREDIT, AccountType.CREDIT_CARD, "3526")
        assertTrue(CardPaymentMatch.isRepeatOfRecorded(listOf(bankDebit, named), 1_530_800, null, "INDUSIND", now + 60_000))
    }

    @Test
    fun twoBankDebitsMeanTwoPayments() {
        val named = row(2, TransactionType.CREDIT, AccountType.CREDIT_CARD, "3526")
        val secondDebit = row(3, TransactionType.DEBIT, AccountType.BANK_ACCOUNT, "3370")
        assertFalse(CardPaymentMatch.isRepeatOfRecorded(listOf(bankDebit, secondDebit, named), 1_530_800, "3526", "INDUSIND", now + 60_000))
    }

    @Test
    fun aLaterRealPaymentIsNewEvenWhenAnEarlierOneWasRecordedTwice() {
        val hour = 3_600_000L
        val earlyDebit = row(10, TransactionType.DEBIT, AccountType.BANK_ACCOUNT, "3370").copy(timestamp = now - 5 * hour)
        val credit1 = row(11, TransactionType.CREDIT, AccountType.CREDIT_CARD, "9206").copy(timestamp = now - 5 * hour + 60_000)
        val credit2 = row(12, TransactionType.CREDIT, AccountType.CREDIT_CARD, "9206").copy(timestamp = now - 5 * hour + 180_000)
        val laterDebit = row(13, TransactionType.DEBIT, AccountType.BANK_ACCOUNT, "3370").copy(timestamp = now - 120_000)
        assertFalse(CardPaymentMatch.isRepeatOfRecorded(listOf(earlyDebit, credit1, credit2, laterDebit), 1_530_800, "9206", "INDUSIND", now))
    }

    @Test
    fun withNoCreditYetTheNoticeIsNew() {
        assertFalse(CardPaymentMatch.isRepeatOfRecorded(listOf(bankDebit), 1_530_800, "3526", "INDUSIND", now))
    }
}

class LimitLevelTest {
    @org.junit.Test
    fun theLessLimitIsLeftTheStrongerTheWarning() {
        val levels = listOf(0, 59, 60, 84, 85, 94, 95, 100).map { com.example.financesmstracker.ui.HomeFormat.limitLevel(it) }
        org.junit.Assert.assertEquals(listOf(0, 0, 1, 1, 2, 2, 3, 3), levels)
    }
}
