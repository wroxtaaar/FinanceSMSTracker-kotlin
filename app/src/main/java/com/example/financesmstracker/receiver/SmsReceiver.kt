package com.example.financesmstracker.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import android.util.Log
import com.example.financesmstracker.categorizer.CategoryMemoryKey
import com.example.financesmstracker.categorizer.TransactionCategorizer
import com.example.financesmstracker.data.FinanceDatabaseHelper
import com.example.financesmstracker.data.Transaction
import com.example.financesmstracker.data.TransactionRepository
import com.example.financesmstracker.data.UnrecognizedSms
import com.example.financesmstracker.evidence.CrossSourceMatchCoordinator
import com.example.financesmstracker.evidence.EvidenceStatus
import com.example.financesmstracker.evidence.SourceEvidence
import com.example.financesmstracker.evidence.SourceType
import com.example.financesmstracker.integration.FinanceSyncBridge
import com.example.financesmstracker.integration.SyncCardBill
import com.example.financesmstracker.parser.CardBillPaymentSmsParser
import com.example.financesmstracker.parser.CashbackSmsParser
import com.example.financesmstracker.parser.CardBillStatementParser
import com.example.financesmstracker.parser.SenderTrustManager
import com.example.financesmstracker.parser.SenderTrustStatus
import com.example.financesmstracker.parser.SmsParserManager
import com.example.financesmstracker.parser.TransactionType
import com.example.financesmstracker.util.HashUtil
import java.util.Locale

class SmsReceiver : BroadcastReceiver() {
    companion object {
        private const val TAG = "SmsReceiver"
        const val ACTION_TRANSACTION_DATA_CHANGED = "com.example.financesmstracker.ACTION_TRANSACTION_DATA_CHANGED"
    }

    override fun onReceive(context: Context, intent: Intent) {
        Log.d(TAG, "SMS_RECEIVER_ENTERED -> action=${intent.action}")
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        try {
            val messages = Telephony.Sms.Intents.getMessagesFromIntent(intent)
            Log.d(TAG, "SMS_RECEIVER_PARSED_INTENT -> messageParts=${messages?.size ?: 0}")
            if (messages.isNullOrEmpty()) return
            process(
                context,
                messages[0].originatingAddress ?: "UNKNOWN",
                messages.joinToString(separator = "") { it.messageBody ?: "" },
                messages[0].timestampMillis
            )
        } catch (e: Exception) {
            Log.e(TAG, "Error reading received SMS", e)
        }
    }

    /**
     * Everything that happens to one bank SMS. Used for a message that just arrived and for one the inbox
     * catch-up found later; saving is idempotent (by message hash), so seeing a message twice is harmless.
     */
    fun process(context: Context, sender: String, fullBody: String, timestamp: Long) {
        var lastSender = sender
        var lastBody = fullBody
        try {
            run {
                run {
                    val trustStatus = SenderTrustManager.classifySender(sender)
                    val smsHash = HashUtil.sha256(fullBody)

                    // A promotional sender id (-P) only sends offers. Nothing from it is a transaction or worth a review.
                    if (SenderTrustManager.isPromotionalSender(sender)) {
                        SmsHandlingLog.record(context, sender, fullBody, "Ignored: promotional sender (-P)")
                        return
                    }

                    // A card-payment confirmation is a payment signal, not a
                    // generic debit/credit. Only accept it when the message
                    // explicitly says the payment was applied to a credit
                    // card. A normal "Sent/Debited from bank account" SMS
                    // must remain a bank transaction.
                    // A cashback credit comes first: it also says "credited to your ... Credit Card",
                    // but it is a reward, not a bill payment.
                    val cashback = CashbackSmsParser.parse(fullBody)
                    if (cashback != null && trustStatus != SenderTrustStatus.UNTRUSTED) {
                        val outcome = CashbackRecorder.record(context, timestamp, smsHash, cashback)
                        SmsHandlingLog.record(context, sender, fullBody, outcome)
                        context.sendBroadcast(Intent(ACTION_TRANSACTION_DATA_CHANGED).setPackage(context.packageName))
                        return
                    }

                    val cardBillPayment = CardBillPaymentSmsParser.parse(sender, fullBody)
                    // The message itself must name a bank, a credit card with its last
                    // digits and a received payment, so it is accepted from an unknown
                    // (non-personal) sender id too; only personal numbers are refused.
                    if (cardBillPayment != null && trustStatus != SenderTrustStatus.UNTRUSTED) {
                        val paymentOutcome = CardBillPaymentRecorder.record(
                            context = context,
                            timestamp = timestamp,
                            smsHash = smsHash,
                            parsed = cardBillPayment,
                            onlyMatchMarked = true
                        )
                        SmsHandlingLog.record(context, sender, fullBody, paymentOutcome)
                        val updateIntent = Intent(ACTION_TRANSACTION_DATA_CHANGED).apply {
                            setPackage(context.packageName)
                        }
                        context.sendBroadcast(updateIntent)
                        return
                    }

                    // A credit-card statement SMS is a bill signal, not a card
                    // purchase. Handle it before the normal transaction parser
                    // so phrases such as "Total amt ... Dr." can never become
                    // a fake DEBIT transaction.
                    val cardBill = CardBillStatementParser.parse(sender, fullBody)
                    // CRED relays the bank's bill alerts under its own sender id.
                    val billSenderTrusted = trustStatus == SenderTrustStatus.TRUSTED ||
                        sender.contains("CREDIN", ignoreCase = true)
                    if (cardBill != null && billSenderTrusted) {
                        val billKey = "sms-card-bill:" + smsHash
                        FinanceSyncBridge.enqueueCardBill(
                            context,
                            SyncCardBill(
                                sourceType = "SMS",
                                sourceKey = billKey,
                                timestamp = timestamp,
                                amountMinor = cardBill.amountPaise,
                                bank = cardBill.bank,
                                accountLastFour = cardBill.accountLastFour,
                                accountLastTwo = cardBill.accountLastTwo,
                                confidence = cardBill.confidence
                            )
                        )
                        Log.d(
                            TAG,
                            "CARD_BILL_SMS_DETECTED -> amount=" + cardBill.amountPaise +
                                ", bank=" + cardBill.bank +
                                ", last4=" + cardBill.accountLastFour +
                                ", last2=" + cardBill.accountLastTwo
                        )

                        SmsHandlingLog.record(context, sender, fullBody, "Card statement/bill alert, sent to server (not a transaction)")
                        val updateIntent = Intent(ACTION_TRANSACTION_DATA_CHANGED).apply {
                            setPackage(context.packageName)
                        }
                        context.sendBroadcast(updateIntent)
                        return
                    }

                    val parserManager = SmsParserManager()
                    val parserResult = parserManager.parse(sender, fullBody)

                    val dbHelper = FinanceDatabaseHelper(context)
                    val repository = TransactionRepository(dbHelper, context)

                    val nonTransactionalMessage =
                        SenderTrustManager.isNonTransactionalFinancialMessage(fullBody)

                    val shouldCreateCanonicalTransaction =
                        !nonTransactionalMessage &&
                        parserResult.isTransaction &&
                        trustStatus == SenderTrustStatus.TRUSTED &&
                        parserResult.confidence >= 0.90f &&
                        parserResult.amountPaise > 0L &&
                        parserResult.transactionType != TransactionType.UNKNOWN

                    if (shouldCreateCanonicalTransaction) {
                        val memoryKey = CategoryMemoryKey.from(parserResult)
                        val rememberedCategory = memoryKey?.let { repository.getCategoryForMemoryKey(it) }
                        val category = TransactionCategorizer.categorize(parserResult, fullBody, rememberedCategory)

                        val transaction = Transaction(
                            amountPaise = parserResult.amountPaise,
                            currency = parserResult.currency,
                            transactionType = parserResult.transactionType,
                            paymentMethod = parserResult.paymentMethod,
                            accountType = parserResult.accountType,
                            bank = parserResult.bank,
                            merchantName = parserResult.merchantName,
                            payeeId = parserResult.payeeId,
                            accountLastFour = parserResult.accountLastFour,
                            refNumber = parserResult.refNumber,
                            timestamp = timestamp,
                            smsHash = smsHash,
                            category = category,
                            parserConfidence = parserResult.confidence
                        )

                        // A message already processed once leaves its evidence behind under this hash, even after its
                        // row was merged with an e-mail or notification copy and took another hash. Without this,
                        // every inbox re-read matched the merged row again and logged "Saved" each time.
                        val rowId =
                            if (repository.getSourceEvidenceByKey(smsHash) != null) -1L
                            else repository.insertTransaction(transaction)
                        if (rowId != -1L) {
                            val evidence = SourceEvidence(
                                sourceType = SourceType.SMS,
                                sourceKey = smsHash,
                                receivedAt = timestamp,
                                transactionId = rowId,
                                amountPaise = parserResult.amountPaise,
                                currency = parserResult.currency,
                                direction = if (parserResult.transactionType == TransactionType.CREDIT) "CREDIT" else "DEBIT",
                                bankProvider = parserResult.bank,
                                accountLastFour = parserResult.accountLastFour,
                                reference = parserResult.refNumber,
                                contentHash = smsHash,
                                confidence = parserResult.confidence,
                                status = EvidenceStatus.MATCHED
                            )
                            val evidenceId = repository.insertSourceEvidence(evidence)
                            val persistedEvidence = if (evidenceId != -1L) {
                                repository.getSourceEvidenceById(evidenceId)
                            } else {
                                null
                            }
                            if (evidenceId != -1L) {
                                Log.d("FinanceSource", "SMS_EVIDENCE_CREATED -> evidenceId: $evidenceId, transactionId: $rowId, amount: ${parserResult.amountPaise}, currency: ${parserResult.currency}, direction: ${if (parserResult.transactionType == TransactionType.CREDIT) "CREDIT" else "DEBIT"}, bank: ${parserResult.bank}, timestamp: $timestamp, status: ${EvidenceStatus.MATCHED}")
                            }

                            val canonicalTransaction = repository.getTransactionById(rowId)
                            if (canonicalTransaction != null) {
                                FinanceSyncBridge.enqueueCanonical(
                                    context = context,
                                    transaction = canonicalTransaction,
                                    evidence = persistedEvidence
                                )
                            }

                            val coordinator = CrossSourceMatchCoordinator(
                                repository = repository,
                                onEvidenceReconciled = { reconciledEvidence ->
                                    FinanceSyncBridge.enqueueEvidence(context, reconciledEvidence)
                                }
                            )
                            coordinator.onCanonicalTransactionCreated(rowId)

                            repository.logNewestEvidenceSummary()

                            val rupees = parserResult.amountPaise / 100.0
                            val amountFormatted = String.format(Locale.US, "₹%.2f (%d paise)", rupees, parserResult.amountPaise)
                            Log.d(TAG, "Successfully persisted multipart transaction ID: $rowId, Amount: $amountFormatted, Category: $category")
                            Log.d("FinanceSource", "SMS_TRANSACTION_SAVED -> ID: $rowId, Amount: ${parserResult.amountPaise}, Currency: ${parserResult.currency}, Type: ${parserResult.transactionType}, Bank: ${parserResult.bank}, Timestamp: $timestamp")

                            val savedRow = repository.getTransactionById(rowId)
                            SmsHandlingLog.record(
                                context, sender, fullBody,
                                if (rowId == 0L) "NOT SAVED: older than your cleared local history"
                                else "Saved as ${parserResult.transactionType} ${parserResult.accountType} " +
                                    "${parserResult.bank ?: "?"} ${parserResult.accountLastFour ?: "?"} (row $rowId, " +
                                    "${savedRow?.merchantName ?: "-"})"
                            )
                            val updateIntent = Intent(ACTION_TRANSACTION_DATA_CHANGED).apply {
                                setPackage(context.packageName)
                            }
                            context.sendBroadcast(updateIntent)
                        } else {
                            SmsHandlingLog.record(context, sender, fullBody, "Skipped: duplicate (already stored)")
                            Log.d(TAG, "Duplicate SMS skipped (hash already exists): $smsHash")
                        }
                    } else {
                        // Never create a canonical transaction from a low-confidence or untrusted parse.
                        // Financial-looking messages are sent to Review & Reconcile instead.
                        if (!nonTransactionalMessage && SenderTrustManager.isFinancialLooking(fullBody)) {
                            val reason = when {
                                !parserResult.isTransaction ->
                                    "UNRECOGNIZED_FINANCIAL_SMS"
                                trustStatus != SenderTrustStatus.TRUSTED ->
                                    "UNTRUSTED_FINANCIAL_SMS"
                                parserResult.confidence < 0.90f ->
                                    "LOW_CONFIDENCE_FINANCIAL_SMS"
                                else ->
                                    "INCOMPLETE_FINANCIAL_SMS"
                            }

                            val unrecognized = UnrecognizedSms(
                                sender = sender,
                                receivedAt = timestamp,
                                contentHash = smsHash,
                                reason = reason,
                                preview = fullBody.trim().replace(Regex("\\s+"), " ").take(300)
                            )
                            repository.insertUnrecognizedSms(unrecognized)
                            SmsHandlingLog.record(context, sender, fullBody, "Sent to Review: $reason")
                        } else {
                            SmsHandlingLog.record(
                                context, sender, fullBody,
                                if (nonTransactionalMessage) "Ignored: not a transaction (info/reminder/OTP)"
                                else "Ignored: not a financial message"
                            )
                        }
                    }
                    dbHelper.close()
                }
            }
        } catch (e: android.database.sqlite.SQLiteConstraintException) {
            // The same message was saved a moment ago (another route got there first): nothing to do.
            SmsHandlingLog.record(context, lastSender, lastBody, "Skipped: duplicate (already stored)")
        } catch (e: Exception) {
            SmsHandlingLog.record(
                context, lastSender, lastBody,
                "ERROR: ${e.javaClass.simpleName}: ${e.message}"
            )
            Log.e(TAG, "Error processing received SMS pipeline", e)
        }
    }
}
