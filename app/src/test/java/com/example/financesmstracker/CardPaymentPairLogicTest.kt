package com.example.financesmstracker

import com.example.financesmstracker.data.Transaction
import com.example.financesmstracker.integration.CardPaymentPairLogic
import com.example.financesmstracker.parser.AccountType
import com.example.financesmstracker.parser.PaymentMethod
import com.example.financesmstracker.parser.TransactionType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class CardPaymentPairLogicTest {
    private fun tx(id: Long, type: TransactionType, account: AccountType, amount: Long = 1_000_000) = Transaction(
        id = id, amountPaise = amount, transactionType = type, paymentMethod = PaymentMethod.UPI,
        accountType = account, bank = "AXIS", merchantName = "x", payeeId = null, accountLastFour = "1175",
        refNumber = null, timestamp = 1L, smsHash = "h$id", category = null, parserConfidence = 1f
    )

    private val debit = tx(1, TransactionType.DEBIT, AccountType.BANK_ACCOUNT)
    private val credit = tx(2, TransactionType.CREDIT, AccountType.CREDIT_CARD)

    @Test
    fun aBankDebitAndACardCreditOfTheSameAmountCanBePaired() {
        val pair = CardPaymentPairLogic.candidate(listOf(credit, debit))
        assertNotNull(pair)
        assertEquals(1L, pair!!.first.id)
        assertEquals(2L, pair.second.id)
    }

    @Test
    fun otherSelectionsCannot() {
        assertNull(CardPaymentPairLogic.candidate(listOf(debit)))
        assertNull(CardPaymentPairLogic.candidate(listOf(debit, debit.copy(id = 3))))
        assertNull(CardPaymentPairLogic.candidate(listOf(debit, credit.copy(amountPaise = 999))))
        assertNull(CardPaymentPairLogic.candidate(listOf(debit, credit, tx(4, TransactionType.DEBIT, AccountType.BANK_ACCOUNT))))
    }

    @Test
    fun theButtonSaysWhatItWillDo() {
        assertEquals("Pair", CardPaymentPairLogic.buttonText(false))
        assertEquals("Unpair", CardPaymentPairLogic.buttonText(true))
    }

    @Test
    fun twoCreditsOfOnePaymentCanBeMergedKeepingTheNamedOne() {
        val named = credit.copy(id = 10, merchantName = "Credit Card Bill Payment", timestamp = 5L)
        val unnamed = credit.copy(id = 11, merchantName = null, timestamp = 1L)
        val merge = CardPaymentPairLogic.mergeCandidate(listOf(unnamed, named))
        assertNotNull(merge)
        assertEquals(10L, merge!!.first.id)
        assertEquals(11L, merge.second.id)
    }

    @Test
    fun withNoNameDifferenceTheEarlierCreditIsKept() {
        val merge = CardPaymentPairLogic.mergeCandidate(listOf(credit.copy(id = 20, timestamp = 9L), credit.copy(id = 21, timestamp = 3L)))
        assertEquals(21L, merge!!.first.id)
    }

    @Test
    fun creditsOnDifferentCardsOrAmountsOrADebitCannotBeMerged() {
        assertNull(CardPaymentPairLogic.mergeCandidate(listOf(credit, credit.copy(id = 3, accountLastFour = "9999"))))
        assertNull(CardPaymentPairLogic.mergeCandidate(listOf(credit, credit.copy(id = 3, amountPaise = 5))))
        assertNull(CardPaymentPairLogic.mergeCandidate(listOf(credit, debit)))
        assertNull(CardPaymentPairLogic.mergeCandidate(listOf(credit)))
    }

    @Test
    fun severalCopiesMergeIntoOneAndAMisreadCardNumberLoses() {
        val good = credit.copy(id = 30, accountLastFour = "3526", merchantName = "Credit Card Bill Payment", timestamp = 9L)
        val misread1 = credit.copy(id = 31, accountLastFour = "23", merchantName = "Credit Card Bill Payment", timestamp = 1L)
        val misread2 = credit.copy(id = 32, accountLastFour = "23", merchantName = "Credit Card Bill Payment", timestamp = 2L)
        val plan = CardPaymentPairLogic.mergePlan(listOf(misread1, misread2, good))!!
        assertEquals(30L, plan.first.id)
        assertEquals(setOf(31L, 32L), plan.second.map { it.id }.toSet())
        assertNull(CardPaymentPairLogic.mergePlan(listOf(good, good.copy(id = 33, accountLastFour = "9999"))))
    }

    @Test
    fun creditsHoursApartAreSeparatePaymentsAndNeverMerge() {
        val a = credit.copy(id = 40, timestamp = 1_000_000L)
        val b = credit.copy(id = 41, timestamp = 1_000_000L + 5 * 3_600_000L)
        assertNull(CardPaymentPairLogic.mergePlan(listOf(a, b)))
    }
}
