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

    fun buttonText(alreadyPaired: Boolean): String = if (alreadyPaired) "Unpair" else "Pair"

    /**
     * (row to keep, row to drop) when exactly two credits on the same card, of the same amount, are selected: the
     * same payment reported twice. The kept row is the one named as a bill payment, then the earlier one.
     */
    fun mergeCandidate(chosen: List<Transaction>): Pair<Transaction, Transaction>? {
        if (chosen.size != 2) return null
        val (a, b) = chosen
        if (chosen.any { it.transactionType != TransactionType.CREDIT || it.accountType != AccountType.CREDIT_CARD }) return null
        if (a.amountPaise != b.amountPaise || !a.currency.equals(b.currency, ignoreCase = true)) return null
        val digitsA = a.accountLastFour?.trim().orEmpty()
        val digitsB = b.accountLastFour?.trim().orEmpty()
        if (digitsA.isNotEmpty() && digitsB.isNotEmpty() && digitsA != digitsB) return null
        if (!a.bank.orEmpty().trim().equals(b.bank.orEmpty().trim(), ignoreCase = true)) return null
        fun named(t: Transaction) = t.merchantName.orEmpty().contains("bill payment", ignoreCase = true)
        val keepA = when {
            named(a) != named(b) -> named(a)
            else -> a.timestamp <= b.timestamp
        }
        return if (keepA) a to b else b to a
    }

    const val MERGE_TEXT = "Merge"
}
