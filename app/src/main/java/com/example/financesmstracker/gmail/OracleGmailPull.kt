package com.example.financesmstracker.gmail

import android.content.Context
import com.example.financesmstracker.MainActivity
import com.example.financesmstracker.data.FinanceDatabaseHelper
import com.example.financesmstracker.data.TransactionRepository
import com.example.financesmstracker.integration.FinanceSyncClient

/** Brings the e-mail rows the server holds onto the phone without the app being open. */
object OracleGmailPull {
    private val BANK_WORDS = Regex(
        "axis|hdfc|icici|sbi|indusind|hsbc|kotak|bank|card|a/c|debited|credited|txn|transaction|spent|upi",
        RegexOption.IGNORE_CASE
    )

    /** An e-mail notification whose preview has no amount may still be a bank alert; the mailbox has the rest. */
    fun looksLikeBankMail(title: String?, text: String?): Boolean =
        BANK_WORDS.containsMatchIn((title ?: "") + " " + (text ?: ""))

    fun run(context: Context) {
        val app = context.applicationContext
        val transactions = FinanceSyncClient(app).fetchGmailTransactions().getOrNull() ?: return
        val prefs = app.getSharedPreferences("local_history_state", Context.MODE_PRIVATE)
        val clearedAt = prefs.getLong(MainActivity.KEY_LOCAL_HISTORY_CLEARED_AT, 0L)
        val clearedIds = prefs.getStringSet(MainActivity.KEY_LOCAL_HISTORY_CLEARED_ORACLE_IDS, emptySet()) ?: emptySet()
        val repository = TransactionRepository(FinanceDatabaseHelper(app), app)
        transactions.forEach { t ->
            if (t.id.toString() in clearedIds || (clearedAt > 0L && t.timestamp <= clearedAt)) return@forEach
            repository.upsertOracleGmailTransaction(t)
        }
    }
}
