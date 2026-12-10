package com.example.financesmstracker.receiver

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.util.Log
import androidx.core.content.ContextCompat
import com.example.financesmstracker.parser.SenderTrustManager
import com.example.financesmstracker.parser.SenderTrustStatus

/**
 * Picks up bank SMS the live receiver never saw (the phone was asleep, the app was stopped by the system, a
 * message part was lost). Reads the SMS inbox for the last few days and feeds each message through the same
 * pipeline; messages already stored are skipped by their hash, so running it often is safe.
 */
object SmsInboxCatchUp {
    private const val TAG = "SmsInboxCatchUp"
    private const val PREFS = "sms_catch_up"
    private const val KEY_LAST_SCAN = "last_scan_ms"
    private const val LOOKBACK_MS = 4L * 24 * 60 * 60 * 1000
    private const val MAX_MESSAGES = 400

    /** Which messages to look at: since the last scan with an hour of overlap, but never beyond the look-back. */
    fun scanFrom(now: Long, lastScan: Long): Long =
        maxOf(now - LOOKBACK_MS, if (lastScan > 0) lastScan - 60 * 60 * 1000 else 0L)

    fun hasPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_SMS) == PackageManager.PERMISSION_GRANTED

    data class Result(
        val examined: Int, val added: Int, val inboxRows: Int = 0, val error: String? = null,
        val newest: String? = null
    )

    private fun transactionCount(context: Context): Int {
        val helper = com.example.financesmstracker.data.FinanceDatabaseHelper(context)
        try {
            helper.readableDatabase.rawQuery(
                "SELECT COUNT(*) FROM " + com.example.financesmstracker.data.FinanceDatabaseHelper.TABLE_TRANSACTIONS, null
            ).use { return if (it.moveToFirst()) it.getInt(0) else 0 }
        } finally {
            helper.close()
        }
    }

    /** Returns how many messages were examined and how many new transactions they added. Call off the main thread. */
    @Synchronized
    fun run(context: Context, full: Boolean = false): Result {
        if (!hasPermission(context)) return Result(0, 0)
        val before = runCatching { transactionCount(context) }.getOrDefault(0)
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val from = scanFrom(now, if (full) 0L else prefs.getLong(KEY_LAST_SCAN, 0L))
        SmsHandlingLog.quietDuplicates.set(true)
        var seen = 0
        var inboxRows = 0
        var error: String? = null
        var newest: String? = null
        var newestAt = 0L
        try {
            context.contentResolver.query(
                Uri.parse("content://sms"),
                arrayOf("address", "body", "date"),
                "date >= $from AND type != 2", null,
                "date ASC"
            )?.use { cursor ->
                while (cursor.moveToNext() && seen < MAX_MESSAGES) {
                    inboxRows++
                    val sender = cursor.getString(0) ?: continue
                    val body = cursor.getString(1) ?: continue
                    if (cursor.getLong(2) >= newestAt) { newestAt = cursor.getLong(2); newest = sender + " " + java.text.SimpleDateFormat("d MMM HH:mm", java.util.Locale.US).format(java.util.Date(newestAt)) }
                    if (SenderTrustManager.classifySender(sender) == SenderTrustStatus.UNTRUSTED) continue
                    seen++
                    SmsReceiver().process(context, sender, body, cursor.getLong(2))
                }
            }
            // Only remember the scan when it actually saw messages, so an empty read can't shrink the next window.
            if (inboxRows > 0) prefs.edit().putLong(KEY_LAST_SCAN, now).apply()
        } catch (e: Exception) {
            Log.e(TAG, "Inbox catch-up failed", e)
            error = e.javaClass.simpleName + ": " + (e.message ?: "")
        }
        SmsHandlingLog.quietDuplicates.set(false)
        if (seen > 0) {
            context.sendBroadcast(Intent(SmsReceiver.ACTION_TRANSACTION_DATA_CHANGED).setPackage(context.packageName))
        }
        val after = runCatching { transactionCount(context) }.getOrDefault(before)
        return Result(seen, (after - before).coerceAtLeast(0), inboxRows, error, newest)
    }
}
