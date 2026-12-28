package com.example.financesmstracker.integration

import android.content.Context

/** Which rows get the "not in Expense yet" dot. Free of Android, so it can be tested on the JVM. */
object ExpenseMissingLogic {
    /**
     * [rows] pairs a local row id with the id the server knows it by. A row gets the dot when the server lists
     * it as missing and no add is in progress for it (an in-progress or failed add shows its own tag instead).
     */
    fun dotRows(rows: List<Pair<Long, String>>, missing: Set<String>, pendingLocalIds: Set<Long>): Set<Long> {
        if (missing.isEmpty()) return emptySet()
        return rows.filter { (localId, serverId) -> serverId in missing && localId !in pendingLocalIds }
            .map { it.first }
            .toSet()
    }

    /** What the server never asks the phone to add (cashback and salary credits, anything marked Other). */
    fun keptOutOfExpense(category: String?, transactionType: String): Boolean {
        val c = category?.trim()?.uppercase().orEmpty()
        return c == "OTHER" || (transactionType.equals("CREDIT", ignoreCase = true) && (c == "CASHBACK" || c == "SALARY"))
    }

    private const val TWO_DAYS_MS = 2L * 24 * 60 * 60 * 1000

    /**
     * A row that arrived after the server last answered cannot be in that answer, so until the next answer it
     * gets the dot too (it is almost always headed for Expense). The next answer confirms or removes it.
     * [rows] is (local id, server id, time of the transaction).
     */
    fun newSinceAnswer(
        rows: List<Triple<Long, String, Long>>, answeredAt: Long, now: Long,
        linked: Set<String>, pendingLocalIds: Set<Long>
    ): Set<Long> = rows.filter { (localId, serverId, at) ->
        at > answeredAt && now - at < TWO_DAYS_MS && serverId !in linked && localId !in pendingLocalIds
    }.map { it.first }.toSet()
}

/** The server's last list of transactions still missing from Expense, kept so the dots show at once on opening. */
object ExpenseMissingCache {
    private const val PREFS = "expense_missing"
    private const val KEY = "ids"
    private const val KEY_AT = "answered_at"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @Synchronized
    fun all(context: Context): Set<String> = HashSet(prefs(context).getStringSet(KEY, emptySet()) ?: emptySet())

    @Synchronized
    fun replace(context: Context, ids: Set<String>) {
        prefs(context).edit().putStringSet(KEY, HashSet(ids)).putLong(KEY_AT, System.currentTimeMillis()).apply()
    }

    /** When the server last answered, or 0 if it never has. */
    @Synchronized
    fun answeredAt(context: Context): Long = prefs(context).getLong(KEY_AT, 0L)

    /** These were just added or skipped: no dot, without waiting for the server's next list. */
    @Synchronized
    fun remove(context: Context, ids: Collection<String>) {
        if (ids.isEmpty()) return
        prefs(context).edit().putStringSet(KEY, all(context) - ids.toSet()).apply()
    }
}

data class ExpenseMissing(val configured: Boolean, val ids: Set<String>)
