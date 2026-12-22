package com.example.financesmstracker.integration

import android.content.Context
import android.util.Log
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.Executors

/**
 * One "add these transactions to Expense" request that was typed on the phone but may not have reached
 * the server yet. Jobs live on the phone until the server confirms them, so closing the sheet, losing the
 * connection or closing the app never loses what was typed.
 */
data class PendingExpense(
    val id: String,
    val localIds: List<Long>,
    val oracleIds: List<String>,
    val description: String,
    val groupId: String?,
    val payerId: String,
    val createdAt: Long,
    val attempts: Int = 0,
    val failed: Boolean = false,
    val error: String? = null,
    /** Money received that is a loan (shown in Expense as "you borrowed"), not a settlement payment. */
    val borrowed: Boolean = false
) {
    /** One line of text. Every field is URL-encoded, so no separator can appear inside a value. */
    fun encode(): String = listOf(
        "v1",
        enc(id),
        localIds.joinToString(","),
        oracleIds.joinToString(",") { enc(it) },
        enc(description),
        encOrNull(groupId),
        enc(payerId),
        createdAt.toString(),
        attempts.toString(),
        failed.toString(),
        encOrNull(error),
        borrowed.toString()
    ).joinToString("|")

    companion object {
        private fun enc(value: String) = URLEncoder.encode(value, "UTF-8")
        private fun encOrNull(value: String?) = if (value == null) "~" else enc(value) // "~" is never produced by enc()
        private fun dec(value: String) = URLDecoder.decode(value, "UTF-8")
        private fun decOrNull(value: String) = if (value == "~") null else dec(value)

        fun decode(line: String): PendingExpense? {
            val p = line.split("|")
            if ((p.size != 11 && p.size != 12) || p[0] != "v1") return null
            return runCatching {
                PendingExpense(
                    id = dec(p[1]),
                    localIds = if (p[2].isEmpty()) emptyList() else p[2].split(",").map { it.toLong() },
                    oracleIds = if (p[3].isEmpty()) emptyList() else p[3].split(",").map { dec(it) },
                    description = dec(p[4]),
                    groupId = decOrNull(p[5]),
                    payerId = dec(p[6]),
                    createdAt = p[7].toLong(),
                    attempts = p[8].toInt(),
                    failed = p[9].toBoolean(),
                    error = decOrNull(p[10]),
                    borrowed = p.size == 12 && p[11].toBoolean()
                )
            }.getOrNull()
        }
    }
}

/** The rules of the queue, free of Android so they can be tested on the JVM. */
object ExpensePendingLogic {
    const val MAX_ATTEMPTS = 8

    /**
     * True when trying again later can help: the phone or the server was unreachable, or the server had a bad
     * moment (5xx, 408, 429). A wrong choice (HTTP 4xx such as "That group no longer exists") or a missing
     * setting never gets better by itself, so it is shown to the user instead.
     */
    fun isRetryable(message: String?): Boolean {
        if (message.isNullOrBlank()) return true
        if (message.contains("not configured", ignoreCase = true)) return false
        // The transaction itself may still be on its way to the server (a new SMS not yet synced): wait and retry.
        if (message.contains("Transaction not found", ignoreCase = true)) return true
        val code = Regex("""HTTP\s+(\d{3})""").find(message)?.groupValues?.get(1)?.toIntOrNull() ?: return true
        return code >= 500 || code == 408 || code == 429
    }

    fun retryDelayMs(attempts: Int): Long = when {
        attempts <= 1 -> 5_000L
        attempts == 2 -> 15_000L
        attempts == 3 -> 45_000L
        else -> 120_000L
    }

    /** A new job replaces any waiting job for the same transactions: typing again overrides the earlier text. */
    fun enqueue(items: List<PendingExpense>, item: PendingExpense): List<PendingExpense> {
        val taken = item.oracleIds.toSet()
        return items.filter { old -> old.oracleIds.none { it in taken } } + item
    }

    /** [error] null = the server accepted it: the job is done. Otherwise it stays pending or is marked failed. */
    fun afterAttempt(items: List<PendingExpense>, id: String, error: String?): List<PendingExpense> =
        if (error == null) {
            items.filter { it.id != id }
        } else {
            items.map {
                if (it.id != id) {
                    it
                } else {
                    val attempts = it.attempts + 1
                    val retry = isRetryable(error) && attempts < MAX_ATTEMPTS
                    it.copy(attempts = attempts, failed = !retry, error = error)
                }
            }
        }

    /** The next job that is waiting to be sent and whose retry time has come. */
    fun nextToSend(items: List<PendingExpense>, now: Long, notBefore: Map<String, Long>): PendingExpense? =
        items.firstOrNull { !it.failed && (notBefore[it.id] ?: 0L) <= now }

    /** Local row id -> true when its job failed (needs the user), false while it is still being sent. */
    fun states(items: List<PendingExpense>): Map<Long, Boolean> {
        val out = HashMap<Long, Boolean>()
        items.forEach { job -> job.localIds.forEach { out[it] = job.failed } }
        return out
    }

    fun encodeAll(items: List<PendingExpense>): String = items.joinToString("\n") { it.encode() }

    fun decodeAll(text: String?): List<PendingExpense> =
        text.orEmpty().lines().filter { it.isNotBlank() }.mapNotNull { PendingExpense.decode(it) }

    /** The server answers {"detail": "..."}; show just the sentence. */
    fun friendly(raw: String?): String {
        val message = raw ?: return "Unavailable"
        return Regex("\"detail\"\\s*:\\s*\"([^\"]*)\"").find(message)?.groupValues?.get(1) ?: message
    }
}

/**
 * Sends the jobs one after another in the background. A job that cannot reach the server is tried again
 * (5 s, 15 s, 45 s, then every 2 minutes, while the app is open and again whenever it is opened); a job the
 * server refuses is kept as "failed" with the reason, until the user fixes it from the transaction.
 */
object ExpensePendingQueue {
    interface Listener {
        /** The list of jobs changed (added, retried, finished). */
        fun onChanged()

        /** A job ended: [error] is null when it was added to Expense, else why it was not. */
        fun onFinished(item: PendingExpense, error: String?)
    }

    @Volatile var listener: Listener? = null

    /** Asked to call [kick] again after the given milliseconds (the screen owns the timer). */
    @Volatile var scheduleRetry: ((Long) -> Unit)? = null

    private const val TAG = "ExpensePendingQueue"
    private const val PREFS = "expense_pending"
    private const val KEY = "items"

    private val lock = Any()
    private val notBefore = HashMap<String, Long>()
    private var running = false
    private var again = false
    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "expense-queue").apply { isDaemon = true } }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun read(context: Context): List<PendingExpense> =
        ExpensePendingLogic.decodeAll(prefs(context).getString(KEY, null))

    private fun save(context: Context, items: List<PendingExpense>) {
        prefs(context).edit().putString(KEY, ExpensePendingLogic.encodeAll(items)).apply()
    }

    fun items(context: Context): List<PendingExpense> = synchronized(lock) { read(context) }

    /** The waiting or failed job that covers any of these local transaction ids, if there is one. */
    fun find(context: Context, localIds: List<Long>): PendingExpense? =
        items(context).firstOrNull { job -> job.localIds.any { it in localIds } }

    /** Saves the job on the phone and starts sending it. Returns at once. */
    fun add(context: Context, item: PendingExpense) {
        synchronized(lock) {
            save(context, ExpensePendingLogic.enqueue(read(context), item))
            notBefore.remove(item.id)
        }
        listener?.onChanged()
        kick(context)
    }

    /** Forget a job (for example a failed one the user does not want any more). */
    fun discard(context: Context, id: String) {
        synchronized(lock) { save(context, read(context).filter { it.id != id }) }
        listener?.onChanged()
    }

    /** The app was opened: try everything that is waiting right now instead of waiting for the timers. */
    fun retryNow(context: Context) {
        synchronized(lock) { notBefore.clear() }
        kick(context)
    }

    fun kick(context: Context) {
        val app = context.applicationContext
        val start = synchronized(lock) {
            if (running) {
                again = true
                false
            } else {
                running = true
                true
            }
        }
        if (start) executor.execute { runLoop(app) }
    }

    private fun runLoop(app: Context) {
        try {
            while (true) {
                val next = synchronized(lock) {
                    ExpensePendingLogic.nextToSend(read(app), System.currentTimeMillis(), notBefore)
                }
                if (next == null) {
                    val finished = synchronized(lock) {
                        if (again) {
                            again = false
                            false
                        } else {
                            running = false
                            true
                        }
                    }
                    if (finished) return
                    continue
                }

                // Send any transaction changes still waiting on the phone first, so the server knows the row.
                runCatching { com.example.financesmstracker.integration.FinanceSyncService(app).flush() }
                val result = FinanceSyncClient(app).addToExpense(next.oracleIds, next.description, next.groupId, next.payerId, next.borrowed)
                val error = result.exceptionOrNull()?.let { it.message ?: it.toString() }
                if (error == null) ExpenseLinkedCache.markLinked(app, next.oracleIds) // the buttons now say "Update"

                var ended: PendingExpense? = null
                var retryIn: Long? = null
                synchronized(lock) {
                    val items = read(app)
                    // The job may have been replaced or discarded while it was on its way: then say nothing.
                    if (items.any { it.id == next.id }) {
                        val updated = ExpensePendingLogic.afterAttempt(items, next.id, error)
                        save(app, updated)
                        val after = updated.firstOrNull { it.id == next.id }
                        if (after == null || after.failed) {
                            ended = after ?: next
                        } else {
                            val delay = ExpensePendingLogic.retryDelayMs(after.attempts)
                            notBefore[next.id] = System.currentTimeMillis() + delay
                            retryIn = delay
                        }
                    }
                }
                listener?.onChanged()
                ended?.let { listener?.onFinished(it, error) }
                retryIn?.let { scheduleRetry?.invoke(it) }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Queue loop stopped: ${t.message}")
            synchronized(lock) {
                running = false
                again = false
            }
        }
    }
}
