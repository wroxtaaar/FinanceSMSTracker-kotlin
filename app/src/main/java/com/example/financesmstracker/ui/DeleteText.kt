package com.example.financesmstracker.ui

/** The words of the "delete several transactions" confirmation and result, kept apart so they can be tested. */
object DeleteText {
    fun title(count: Int): String = if (count == 1) "Delete 1 transaction?" else "Delete $count transactions?"

    fun message(count: Int, totalText: String): String =
        "$totalText in total. This removes ${if (count == 1) "it" else "them"} from the app history and queues " +
            "the removal for Oracle. It does not delete the original SMS."

    fun result(deleted: Int, failed: Int): String = when {
        deleted == 0 -> "Could not delete the transactions"
        failed > 0 -> "$deleted deleted, $failed could not be deleted"
        deleted == 1 -> "Transaction deleted. The removal is queued for Oracle."
        else -> "$deleted transactions deleted. The removals are queued for Oracle."
    }
}
