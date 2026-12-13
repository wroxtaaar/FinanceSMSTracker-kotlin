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
        assertEquals("Pair as card payment", CardPaymentPairLogic.buttonText(false))
        assertEquals("Unpair", CardPaymentPairLogic.buttonText(true))
    }
}
