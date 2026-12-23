package com.example.financesmstracker.gmail

import android.content.Context
import android.service.notification.StatusBarNotification
import android.util.Log
import com.example.financesmstracker.data.FinanceDatabaseHelper
import com.example.financesmstracker.data.Transaction
import com.example.financesmstracker.data.TransactionRepository
import com.example.financesmstracker.evidence.EvidenceStatus
import com.example.financesmstracker.evidence.SourceEvidence
import com.example.financesmstracker.evidence.SourceType
import com.example.financesmstracker.integration.FinanceSyncBridge
import com.example.financesmstracker.parser.TransactionType
import com.example.financesmstracker.util.HashUtil

/** Records a CRED "card bill paid" notification as the credit side of the payment on the paid card. */
internal object CardBillNotificationHandler {
    private const val TAG = "CardBillNotification"

    fun handle(
        context: Context,
        sbn: StatusBarNotification,
        title: String?,
        text: String?,
        bigText: String?,
        subText: String?,
        dismiss: () -> Unit
    ) {
        val parsed = CardBillPaymentNotificationParser.parse(title, text, bigText, subText) ?: return
        val content = listOfNotNull(title, text, bigText, subText).joinToString("\n")
        val contentHash = HashUtil.sha256(content)
        // Notification identity is based on the Android notification instance,
        // not only its text. This prevents an uncleared active notification from
        // being ingested again after listener reconnect, while postTime still
        // allows a genuinely new notification that reuses the same notification
        // key to be treated as a new event.
        val notificationIdentity = GmailNotificationListenerService.notificationIdentity(
            sbn.packageName,
            sbn.key,
            sbn.postTime
        )
        val sourceKey = "app-notification:card-bill:" + notificationIdentity

        val dbHelper = FinanceDatabaseHelper(context)
        val repository = TransactionRepository(dbHelper, context)

        try {
            val evidence = SourceEvidence(
                sourceType = SourceType.APP_NOTIFICATION,
                sourceKey = sourceKey,
                receivedAt = sbn.postTime,
                amountPaise = parsed.amountPaise,
                currency = "INR",
                direction = "CREDIT",
                bankProvider = parsed.cardBank,
                accountLastFour = parsed.cardLastFour,
                reference = null,
                contentHash = contentHash,
                confidence = parsed.confidence,
                status = EvidenceStatus.UNMATCHED
            )

            // The bank's own SMS may already have recorded this payment: do not count it twice.
            com.example.financesmstracker.transfer.CardPaymentMatch.findExisting(
                candidates = repository.getTransactionsByAmount(parsed.amountPaise),
                amountPaise = parsed.amountPaise,
                last4 = parsed.cardLastFour,
                bank = parsed.cardBank,
                aroundMs = sbn.postTime,
                onlyManual = false,
                confirmationsAreOnePayment = true
            )?.let {
                com.example.financesmstracker.receiver.SmsHandlingLog.record(
                    context, "CRED notification: " + (title ?: "-"), content,
                    "Matched a card payment already recorded (row ${it.id}); no new row"
                )
                dismiss()
                return
            }

            // The same payment may already be a credit that names no card digits, or one the bank's own notice made.
            if (com.example.financesmstracker.transfer.CardPaymentMatch.isRepeatOfRecorded(
                    repository.getTransactionsByAmount(parsed.amountPaise), parsed.amountPaise,
                    parsed.cardLastFour, parsed.cardBank, sbn.postTime
                )
            ) {
                com.example.financesmstracker.receiver.SmsHandlingLog.record(
                    context, "CRED notification: " + (title ?: "-"), content,
                    "Matched a card payment already recorded; no new row"
                )
                dismiss()
                return
            }

            val evidenceId = repository.insertSourceEvidence(evidence)
            if (evidenceId == -1L) {
                Log.d(TAG, "Duplicate CRED card bill evidence skipped")
                dismiss()
                return
            }

            // HDFC/SMS records the bank debit. This record is the destination
            // side of the payment: a CREDIT against the paid card reduces its
            // outstanding balance without reducing bank cash a second time.
            val transaction = Transaction(
                amountPaise = parsed.amountPaise,
                currency = "INR",
                transactionType = TransactionType.CREDIT,
                paymentMethod = com.example.financesmstracker.parser.PaymentMethod.UPI,
                accountType = com.example.financesmstracker.parser.AccountType.CREDIT_CARD,
                bank = parsed.cardBank,
                merchantName = parsed.merchantName,
                payeeId = null,
                accountLastFour = parsed.cardLastFour,
                refNumber = null,
                timestamp = sbn.postTime,
                smsHash = "notification:card-bill:" + contentHash,
                category = "TRANSFER",
                parserConfidence = parsed.confidence
            )

            val rowId = repository.insertTransaction(transaction)
            if (rowId == -1L) {
                Log.d(TAG, "CRED card bill transaction already exists")
                return
            }

            repository.resolveEvidenceToTransaction(evidenceId, rowId)?.let {
                FinanceSyncBridge.enqueueEvidence(context, it)
            }

            repository.getTransactionById(rowId)?.let { canonical ->
                FinanceSyncBridge.enqueueCanonical(context, canonical)
            }

            com.example.financesmstracker.receiver.SmsHandlingLog.record(
                context, "CRED notification: " + (title ?: "-"), content,
                "Card payment saved: CREDIT ${parsed.cardBank} card ${parsed.cardLastFour} (row $rowId)"
            )
            Log.i(
                TAG,
                "Card bill payment applied: card=${parsed.cardBank}-${parsed.cardLastFour}, amount=${parsed.amountPaise}"
            )
            dismiss()
        } finally {
            dbHelper.close()
        }
    }
}
