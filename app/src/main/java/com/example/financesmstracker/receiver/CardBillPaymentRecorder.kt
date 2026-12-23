package com.example.financesmstracker.receiver

import android.content.Context
import android.util.Log
import com.example.financesmstracker.data.FinanceDatabaseHelper
import com.example.financesmstracker.data.Transaction
import com.example.financesmstracker.data.TransactionRepository
import com.example.financesmstracker.evidence.EvidenceStatus
import com.example.financesmstracker.evidence.SourceEvidence
import com.example.financesmstracker.evidence.SourceType
import com.example.financesmstracker.integration.FinanceSyncBridge
import com.example.financesmstracker.parser.TransactionType

/**
 * Records the card's own "payment received" confirmation as a credit on the
 * card. Shared by every route that can carry that message (SMS and the
 * Messages app's notifications), so the rules live in one place.
 */
object CardBillPaymentRecorder {
    private const val TAG = "CardBillPaymentRecorder"

    fun record(
        context: Context,
        timestamp: Long,
        smsHash: String,
        parsed: com.example.financesmstracker.parser.CardBillPaymentSms,
        onlyMatchMarked: Boolean
    ): String {
        val dbHelper = FinanceDatabaseHelper(context)
        val repository = TransactionRepository(dbHelper, context)
        try {
            // The payment may already be recorded: the user marked the paying bank
            // debit, or the same confirmation arrived by another route (SMS and a
            // Messages notification). Recording it again would lower the Bill twice.
            com.example.financesmstracker.transfer.CardPaymentMatch.findExisting(
                candidates = repository.getTransactionsByAmount(parsed.amountPaise),
                amountPaise = parsed.amountPaise,
                last4 = parsed.cardLastFour,
                bank = parsed.cardBank,
                aroundMs = timestamp,
                onlyManual = onlyMatchMarked,
                confirmationsAreOnePayment = true
            )?.let { return "Matched a card payment already recorded (row ${it.id}); no new row" }

            // A later notice (settlement, or the same confirmation posted again after the 10-minute same-message window)
            // for a payment the card already confirmed is not another credit. Equal payments
            // are still told apart by the bank: only when your bank accounts show no more debits of that amount than
            // the card already has credits is this notice the same payment again.
            run {
                val sameAmount = repository.getTransactionsByAmount(parsed.amountPaise)
                val credits = com.example.financesmstracker.transfer.CardPaymentMatch.findAll(
                    candidates = sameAmount,
                    amountPaise = parsed.amountPaise,
                    last4 = parsed.cardLastFour,
                    aroundMs = timestamp,
                    bank = parsed.cardBank
                )
                val debits = sameAmount.count {
                    it.transactionType == TransactionType.DEBIT &&
                        it.accountType == com.example.financesmstracker.parser.AccountType.BANK_ACCOUNT &&
                        kotlin.math.abs(it.timestamp - timestamp) <=
                        com.example.financesmstracker.transfer.CardPaymentMatch.WINDOW_MS
                }
                if (credits.isNotEmpty() && debits <= credits.size) {
                    return "Settlement notice for a payment already recorded (row ${credits.first().id}); no new row"
                }
            }

            // The same words ("Payment of INR 10000 has been received towards your ... card on 13-12-26") are sent
            // for every equal payment that day, so the text alone cannot tell two payments apart: the time joins the
            // key. A re-read of the same message has the same time, and the older text-only key still counts.
            val legacyKey = "sms-card-bill-payment:" + smsHash
            repository.getSourceEvidenceByKey(legacyKey)?.let {
                if (kotlin.math.abs(it.receivedAt - timestamp) <=
                    com.example.financesmstracker.transfer.CardPaymentMatch.SAME_MESSAGE_WINDOW_MS
                ) return "Skipped: card payment SMS already recorded"
            }
            val messageKey = smsHash + ":" + timestamp

            val evidence = SourceEvidence(
                sourceType = SourceType.SMS,
                sourceKey = "sms-card-bill-payment:" + messageKey,
                receivedAt = timestamp,
                amountPaise = parsed.amountPaise,
                currency = "INR",
                direction = "CREDIT",
                bankProvider = parsed.cardBank,
                accountLastFour = parsed.cardLastFour,
                reference = parsed.reference,
                contentHash = smsHash,
                confidence = parsed.confidence,
                status = EvidenceStatus.MATCHED
            )

            val evidenceId = repository.insertSourceEvidence(evidence)
            if (evidenceId == -1L) {
                Log.d(TAG, "Duplicate card bill payment SMS skipped: " + smsHash)
                return "Skipped: card payment SMS already recorded"
            }

            val transaction = Transaction(
                amountPaise = parsed.amountPaise,
                currency = "INR",
                transactionType = TransactionType.CREDIT,
                paymentMethod = parsed.paymentMethod,
                accountType = com.example.financesmstracker.parser.AccountType.CREDIT_CARD,
                bank = parsed.cardBank,
                merchantName = "Credit Card Bill Payment",
                payeeId = null,
                accountLastFour = parsed.cardLastFour,
                refNumber = parsed.reference,
                timestamp = timestamp,
                smsHash = com.example.financesmstracker.transfer.CardPaymentMatch.CONFIRMATION_PREFIX + messageKey,
                category = "TRANSFER",
                parserConfidence = parsed.confidence
            )

            val rowId = repository.insertTransaction(transaction)
            if (rowId == -1L) {
                Log.d(TAG, "Card bill payment transaction already exists")
                return "Skipped: card payment row already exists"
            }
            if (rowId == 0L) {
                return "NOT SAVED: older than your cleared local history"
            }

            repository.resolveEvidenceToTransaction(evidenceId, rowId)?.let {
                FinanceSyncBridge.enqueueEvidence(context, it)
            }

            repository.getTransactionById(rowId)?.let { canonical ->
                FinanceSyncBridge.enqueueCanonical(
                    context = context,
                    transaction = canonical,
                    evidence = repository.getSourceEvidenceById(evidenceId)
                )
            }

            Log.i(
                TAG,
                "CARD_BILL_PAYMENT_SMS_SAVED -> card=" + parsed.cardBank + "-" + parsed.cardLastFour +
                    ", amount=" + parsed.amountPaise +
                    ", method=" + parsed.paymentMethod +
                    ", ref=" + parsed.reference
            )
            val saved = repository.getTransactionById(rowId)
            return "Card payment saved: CREDIT ${parsed.cardBank} card ${parsed.cardLastFour} " +
                "(row $rowId, now ${saved?.accountType ?: "?"}/${saved?.transactionType ?: "?"} ${saved?.merchantName ?: "-"})"
        } finally {
            dbHelper.close()
        }
    }
}
