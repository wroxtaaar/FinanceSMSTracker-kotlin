package com.example.financesmstracker.transfer

import com.example.financesmstracker.data.Transaction
import com.example.financesmstracker.parser.AccountType
import com.example.financesmstracker.parser.TransactionType
import kotlin.math.abs

/**
 * A card bill payment can be recorded twice: by the user marking a bank debit
 * as a card payment, and by the card's own "payment received" message. Both
 * would lower the card's Bill, so whichever arrives second must find the first.
 */
object CardPaymentMatch {
    const val MANUAL_PREFIX = "manual-card-payment:"
    const val WINDOW_MS = 3L * 24 * 60 * 60 * 1000

    /** A credit made from a card's own confirmation message is one payment; only a copy of that same message is the same one. */
    const val CONFIRMATION_PREFIX = "card-bill-payment:"
    const val SAME_MESSAGE_WINDOW_MS = 10L * 60 * 1000

    /** An existing credit on the same card, same amount, within three days. */
    fun findExisting(
        candidates: List<Transaction>,
        amountPaise: Long,
        last4: String?,
        aroundMs: Long,
        onlyManual: Boolean = false,
        bank: String? = null,
        confirmationsAreOnePayment: Boolean = false
    ): Transaction? =
        findAll(candidates, amountPaise, last4, aroundMs, onlyManual, bank, confirmationsAreOnePayment).firstOrNull()

    /** Every such credit; several equal part payments are normal, so callers may need the count. */
    fun findAll(
        candidates: List<Transaction>,
        amountPaise: Long,
        last4: String?,
        aroundMs: Long,
        onlyManual: Boolean = false,
        bank: String? = null,
        /**
         * True when the caller holds a card's own confirmation message: an existing credit made from such a message
         * is the same payment only if it is that same message (seconds apart), not an equal payment days apart.
         */
        confirmationsAreOnePayment: Boolean = false
    ): List<Transaction> {
        val digits = last4?.trim().orEmpty()
        val issuer = bank?.trim().orEmpty()
        // A message that names no card digits can only be matched by issuer.
        if (digits.isEmpty() && issuer.isEmpty()) return emptyList()
        return candidates.filter {
            it.transactionType == TransactionType.CREDIT &&
                it.accountType == AccountType.CREDIT_CARD &&
                it.amountPaise == amountPaise &&
                (if (digits.isNotEmpty() && !it.accountLastFour.isNullOrBlank()) it.accountLastFour?.trim() == digits
                // A notice or row that names no card digits can only be matched by issuer.
                else it.bank?.trim().equals(issuer, ignoreCase = true)) &&
                abs(it.timestamp - aroundMs) <=
                (if (confirmationsAreOnePayment && it.smsHash.startsWith(CONFIRMATION_PREFIX)) SAME_MESSAGE_WINDOW_MS
                else WINDOW_MS) &&
                (!onlyManual || it.smsHash.startsWith(MANUAL_PREFIX) ||
                    (confirmationsAreOnePayment && it.smsHash.startsWith(CONFIRMATION_PREFIX)))
        }
    }

    /**
     * True when this notice is the same payment the card already has as a credit: there is an existing credit and
     * your bank accounts show no more debits of that amount than the card has credits. Equal payments made
     * separately are told apart by their own bank debits.
     */
    fun isRepeatOfRecorded(
        sameAmount: List<Transaction>,
        amountPaise: Long,
        last4: String?,
        bank: String?,
        aroundMs: Long
    ): Boolean {
        val credits = findAll(sameAmount, amountPaise, last4, aroundMs, bank = bank)
        if (credits.isEmpty()) return false
        val debits = sameAmount.count {
            it.transactionType == TransactionType.DEBIT && it.accountType == AccountType.BANK_ACCOUNT &&
                abs(it.timestamp - aroundMs) <= WINDOW_MS
        }
        return debits <= credits.size
    }
}
