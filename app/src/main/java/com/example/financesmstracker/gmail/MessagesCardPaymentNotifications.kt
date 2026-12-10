package com.example.financesmstracker.gmail

import android.app.Notification
import android.content.Context
import android.content.Intent
import android.service.notification.StatusBarNotification
import com.example.financesmstracker.parser.CardBillPaymentSmsParser
import com.example.financesmstracker.receiver.CardBillPaymentRecorder
import com.example.financesmstracker.receiver.SmsHandlingLog
import com.example.financesmstracker.receiver.SmsReceiver
import com.example.financesmstracker.util.HashUtil

/**
 * Card issuers also send "payment received" confirmations as RCS Business Chat
 * messages. Those never arrive as SMS, so the SMS receiver cannot see them; the
 * Messages app only shows them as notifications.
 *
 * Only a message that reads as a card-payment confirmation is used, and every
 * other notification (personal chats included) is dropped without being logged.
 */
object MessagesCardPaymentNotifications {
    const val PACKAGE = "com.google.android.apps.messaging"

    /**
     * Every messaging app that can show a bank's RCS chat message. Samsung Messages keeps those in its own
     * store (never in the SMS inbox), so its notification is the only place the app can see them.
     */
    val PACKAGES = setOf(PACKAGE, "com.samsung.android.messaging", "com.android.mms")

    fun handle(context: Context, sbn: StatusBarNotification, bankTitleOnly: Boolean = false) {
        if ((sbn.notification.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return

        val content = NotificationContent.from(sbn.notification.extras)
        val title = content.title.orEmpty()
        if (looksLikePhoneNumber(title)) return
        // From a messaging app we don't know by name, only a chat titled like a bank is looked at.
        if (bankTitleOnly && com.example.financesmstracker.parser.SenderTrustManager.classifySender(title) !=
            com.example.financesmstracker.parser.SenderTrustStatus.TRUSTED
        ) return
        val body = (content.bigText ?: content.text).orEmpty().trim()
        if (body.isEmpty()) return

        com.example.financesmstracker.parser.CashbackSmsParser.parse(body)?.let { cashback ->
            val outcome = com.example.financesmstracker.receiver.CashbackRecorder.record(
                context, sbn.postTime, HashUtil.sha256(body), cashback
            )
            SmsHandlingLog.record(context, "Messages notification: $title", body, outcome)
            context.sendBroadcast(
                Intent(SmsReceiver.ACTION_TRANSACTION_DATA_CHANGED).setPackage(context.packageName)
            )
            return
        }
        val parsed = CardBillPaymentSmsParser.parse(title, body)
        if (parsed == null) {
            // A spend or debit sent as a chat message from a bank: same pipeline as an SMS, saved once by hash.
            if (com.example.financesmstracker.parser.SenderTrustManager.classifySender(title) ==
                com.example.financesmstracker.parser.SenderTrustStatus.TRUSTED
            ) {
                SmsReceiver().process(context, title, body, sbn.postTime)
            }
            return
        }

        // Hash only the message text, like the SMS path, so the same confirmation
        // delivered both ways is one record.
        val outcome = CardBillPaymentRecorder.record(
            context = context,
            timestamp = sbn.postTime,
            smsHash = HashUtil.sha256(body),
            parsed = parsed,
            onlyMatchMarked = false
        )
        SmsHandlingLog.record(context, "Messages notification: $title", body, outcome)
        context.sendBroadcast(
            Intent(SmsReceiver.ACTION_TRANSACTION_DATA_CHANGED).setPackage(context.packageName)
        )
    }

    /** A personal chat is titled with a number or a contact, never an issuer id. */
    internal fun looksLikePhoneNumber(title: String): Boolean =
        title.isNotBlank() && title.count { it.isDigit() } >= 7
}
