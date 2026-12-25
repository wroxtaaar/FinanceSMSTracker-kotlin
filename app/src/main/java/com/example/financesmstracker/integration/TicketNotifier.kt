package com.example.financesmstracker.integration

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.example.financesmstracker.MainActivity
import org.json.JSONObject

/** Tells the person when the server put a friend's ticket into his Expense group by itself. */
object TicketNotifier {
    private const val PREFS = "ticket_notifier"
    private const val KEY_AFTER = "after_ms"
    private const val CHANNEL = "tickets"

    data class Added(val createdAt: Long, val amountMinor: Long, val merchant: String, val last4: String)

    fun parse(raw: String): Pair<String, List<Added>> {
        val json = JSONObject(raw)
        val items = json.optJSONArray("items")
        val list = (0 until (items?.length() ?: 0)).map {
            val o = items!!.getJSONObject(it)
            Added(o.optLong("createdAt"), o.optLong("amountMinor"), o.optString("merchant"), o.optString("last4"))
        }
        return json.optString("group", "") to list
    }

    fun text(a: Added, group: String): Pair<String, String> {
        val title = "Ticket ${ExpenseSplitLogic.money(a.amountMinor)} added to $group"
        val card = if (a.last4.isNotBlank()) " · card ${a.last4}" else ""
        return title to (a.merchant.ifBlank { "Ticket" } + card + ". Open the group and tap Share to send it.")
    }

    /** Asks the server what it added since last time and posts one notification each. Safe to call often. */
    fun check(context: Context) {
        val app = context.applicationContext
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!prefs.contains(KEY_AFTER)) { // first run: only tickets from now on
            prefs.edit().putLong(KEY_AFTER, System.currentTimeMillis()).apply()
            return
        }
        val after = prefs.getLong(KEY_AFTER, 0L)
        val raw = FinanceSyncClient(app).fetchAutoAddedRaw(after).getOrNull() ?: return
        val (group, items) = runCatching { parse(raw) }.getOrNull() ?: return
        if (items.isEmpty()) return
        prefs.edit().putLong(KEY_AFTER, items.maxOf { it.createdAt }).apply()
        items.forEach { notify(app, it, group) }
    }

    private fun notify(app: Context, a: Added, group: String) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(app, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        val manager = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(NotificationChannel(CHANNEL, "Tickets added to Expense", NotificationManager.IMPORTANCE_DEFAULT))
        }
        val (title, body) = text(a, group)
        val open = PendingIntent.getActivity(
            app, 0, Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val note = NotificationCompat.Builder(app, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_more)
            .setContentTitle(title).setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setContentIntent(open).setAutoCancel(true).build()
        manager.notify(("ticket" + a.createdAt).hashCode(), note)
    }
}
