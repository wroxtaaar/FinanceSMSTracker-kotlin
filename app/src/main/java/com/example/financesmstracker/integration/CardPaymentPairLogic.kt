package com.example.financesmstracker.integration

import com.example.financesmstracker.data.Transaction
import com.example.financesmstracker.parser.AccountType
import com.example.financesmstracker.parser.TransactionType

/** Which two selected rows can be paired by hand as "this bank debit paid this card", kept free of views for tests. */
object CardPaymentPairLogic {
    /** (bank debit, card credit) when exactly those two are selected and the amounts match; otherwise null. */
    fun candidate(chosen: List<Transaction>): Pair<Transaction, Transaction>? {
        if (chosen.size != 2) return null
        val debit = chosen.firstOrNull {
            it.transactionType == TransactionType.DEBIT && it.accountType == AccountType.BANK_ACCOUNT
        } ?: return null
        val credit = chosen.firstOrNull {
            it.transactionType == TransactionType.CREDIT && it.accountType == AccountType.CREDIT_CARD
        } ?: return null
        if (debit.amountPaise != credit.amountPaise || !debit.currency.equals(credit.currency, ignoreCase = true)) return null
        return debit to credit
    }

    fun buttonText(alreadyPaired: Boolean): String = if (alreadyPaired) "Unpair" else "Pair as card payment"
}
