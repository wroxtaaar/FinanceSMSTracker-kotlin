package com.example.financesmstracker.gmail

import android.app.Notification
import android.content.Context
import android.os.Bundle
import android.service.notification.StatusBarNotification
import com.example.financesmstracker.integration.FinanceSyncBridge
import com.example.financesmstracker.integration.SyncCardBill
import com.example.financesmstracker.receiver.SmsHandlingLog
import com.example.financesmstracker.util.HashUtil

/**
 * CRED and MobiKwik also send card bills as WhatsApp messages. WhatsApp offers no way to read a chat, but each new
 * message is shown as a notification, and this app already has notification access.
 *
 * Privacy: the notification's chat name is checked first, and every chat that is not CRED's or MobiKwik's is dropped before
 * any message text is looked at, stored or logged. The notification itself is never dismissed or changed.
 */
object WhatsAppCredBills {
    /** WhatsApp and WhatsApp Business. */
    val PACKAGES = setOf("com.whatsapp", "com.whatsapp.w4b")

    private const val SEEN_PREFS = "whatsapp_cred_seen"
    private const val SEEN_KEY = "keys"
    private const val SEEN_LIMIT = 200

    private data class Msg(val text: String, val time: Long)

    fun handle(context: Context, sbn: StatusBarNotification) {
        val extras = sbn.notification.extras
        val chatNames = listOfNotNull(
            extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)?.toString(),
            extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()
        )
        val credChat = chatNames.any { WhatsAppCredBillParser.isCredChat(it) }
        val mobikwikChat = !credChat && chatNames.any { WhatsAppMobikwikBillParser.isMobikwikChat(it) }
        if (!credChat && !mobikwikChat) return
        val sender = if (credChat) "CRED" else "MobiKwik"

        for (msg in messages(extras, sbn.postTime)) {
            val bill = (if (credChat) WhatsAppCredBillParser.parse(msg.text) else WhatsAppMobikwikBillParser.parse(msg.text))
                ?: continue
            // The same bill re-appears each time WhatsApp refreshes the chat notification: one record is enough.
            val key = "whatsapp-${sender.lowercase()}-bill:" +
                HashUtil.sha256("${bill.bank}|${bill.accountLastFour}|${bill.amountPaise}|${bill.dueDate}")
            if (!firstTimeSeen(context, key)) continue

            FinanceSyncBridge.enqueueCardBill(
                context,
                SyncCardBill(
                    sourceType = "WHATSAPP_NOTIFICATION",
                    sourceKey = key,
                    timestamp = msg.time,
                    amountMinor = bill.amountPaise,
                    bank = bill.bank,
                    accountLastFour = bill.accountLastFour,
                    accountLastTwo = bill.accountLastFour.takeLast(2),
                    confidence = 0.85f
                )
            )
            val rupees = String.format(java.util.Locale.US, "%.2f", bill.amountPaise / 100.0)
            SmsHandlingLog.record(
                context,
                "WhatsApp notification: $sender",
                msg.text,
                "Card bill saved: ${bill.bank} card ${bill.accountLastFour}, ₹$rupees" +
                    (bill.dueDate?.let { ", due $it" } ?: "")
            )
        }
    }

    /** Every message in the notification: a grouped chat carries several, each with its own time. */
    private fun messages(extras: Bundle, postTime: Long): List<Msg> {
        val out = LinkedHashMap<String, Msg>()
        @Suppress("DEPRECATION")
        extras.getParcelableArray(Notification.EXTRA_MESSAGES)?.forEach { item ->
            val bundle = item as? Bundle ?: return@forEach
            val text = bundle.getCharSequence("text")?.toString()?.trim().orEmpty()
            if (text.isNotEmpty()) out.putIfAbsent(text, Msg(text, bundle.getLong("time", postTime).takeIf { it > 0 } ?: postTime))
        }
        listOf(
            extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString(),
            extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()
        ).forEach { raw ->
            val text = raw?.trim().orEmpty()
            if (text.isNotEmpty()) out.putIfAbsent(text, Msg(text, postTime))
        }
        extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)?.forEach { line ->
            val text = line.toString().trim()
            if (text.isNotEmpty()) out.putIfAbsent(text, Msg(text, postTime))
        }
        return out.values.toList()
    }

    @Synchronized
    private fun firstTimeSeen(context: Context, key: String): Boolean {
        val prefs = context.applicationContext.getSharedPreferences(SEEN_PREFS, Context.MODE_PRIVATE)
        val keys = prefs.getString(SEEN_KEY, "").orEmpty().split("\n").filter { it.isNotBlank() }
        if (key in keys) return false
        prefs.edit().putString(SEEN_KEY, (keys + key).takeLast(SEEN_LIMIT).joinToString("\n")).apply()
        return true
    }
}
