package com.example.financesmstracker.integration

import android.content.Context

/** The rule behind the "Update" wording, free of Android so it can be tested on the JVM. */
object ExpenseLinkedLogic {
    /** True when every one of [ids] is known to be in Expense already: the action is then an update, not an add. */
    fun allLinked(ids: List<String>, known: Set<String>): Boolean = ids.isNotEmpty() && known.containsAll(ids)

    fun addButtonText(allLinked: Boolean): String = if (allLinked) "Update in Expense" else "Add to Expense"
}

/**
 * What this phone knows about which transactions are already in Expense. It is kept current by the server's
 * answers, by a successful add or remove, and by opening a transaction, so the buttons can say "Update"
 * without waiting for the network.
 */
object ExpenseLinkedCache {
    private const val PREFS = "expense_linked"
    private const val KEY = "ids"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @Synchronized
    fun all(context: Context): Set<String> = HashSet(prefs(context).getStringSet(KEY, emptySet()) ?: emptySet())

    @Synchronized
    fun markLinked(context: Context, ids: Collection<String>) {
        if (ids.isEmpty()) return
        prefs(context).edit().putStringSet(KEY, all(context) + ids).apply()
    }

    @Synchronized
    fun markUnlinked(context: Context, ids: Collection<String>) {
        if (ids.isEmpty()) return
        prefs(context).edit().putStringSet(KEY, all(context) - ids.toSet()).apply()
    }
}
