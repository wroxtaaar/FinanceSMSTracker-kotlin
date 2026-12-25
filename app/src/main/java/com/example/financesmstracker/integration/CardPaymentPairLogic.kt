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
        val plan = mergePlan(chosen) ?: return null
        return plan.first to plan.second.first()
    }

    /**
     * (row to keep, rows to drop) when two or more credits of the same amount and bank are selected: one payment
     * reported several times. The kept row is the one named as a bill payment, then the one with full card digits
     * (a misread such as "23" for 3526 loses), then the earlier one. Two different full card numbers never merge.
     */
    fun mergePlan(chosen: List<Transaction>): Pair<Transaction, List<Transaction>>? {
        if (chosen.size < 2) return null
        if (chosen.any { it.transactionType != TransactionType.CREDIT || it.accountType != AccountType.CREDIT_CARD }) return null
        val first = chosen.first()
        if (chosen.any { it.amountPaise != first.amountPaise || !it.currency.equals(first.currency, ignoreCase = true) }) return null
        if (chosen.any { !it.bank.orEmpty().trim().equals(first.bank.orEmpty().trim(), ignoreCase = true) }) return null
        // Copies of one payment arrive minutes apart; credits hours apart are separate payments.
        if (chosen.maxOf { it.timestamp } - chosen.minOf { it.timestamp } > 60L * 60 * 1000) return null
        val fullDigits = chosen.mapNotNull { it.accountLastFour?.trim()?.takeIf { d -> d.length >= 4 } }.toSet()
        if (fullDigits.size > 1) return null
        fun named(t: Transaction) = t.merchantName.orEmpty().contains("bill payment", ignoreCase = true)
        fun full(t: Transaction) = (t.accountLastFour?.trim()?.length ?: 0) >= 4
        val keep = chosen.sortedWith(
            compareByDescending<Transaction> { named(it) }.thenByDescending { full(it) }.thenBy { it.timestamp }
        ).first()
        return keep to chosen.filter { it !== keep }
    }

    const val MERGE_TEXT = "Merge"
}
