package com.example.financesmstracker.ui

import com.example.financesmstracker.data.Transaction
import com.example.financesmstracker.parser.TransactionType
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

/** Pure helpers for the home screen (no Android classes, so they are unit tested on the JVM). */
object HomeFormat {
    private val MONTHS = arrayOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")

    private fun dayStart(millis: Long, zone: TimeZone): Long {
        val c = Calendar.getInstance(zone)
        c.timeInMillis = millis
        c.set(Calendar.HOUR_OF_DAY, 0)
        c.set(Calendar.MINUTE, 0)
        c.set(Calendar.SECOND, 0)
        c.set(Calendar.MILLISECOND, 0)
        return c.timeInMillis
    }

    /** "Today", "Yesterday", otherwise "26 Nov 2026". */
    fun dayLabel(timestamp: Long, now: Long, zone: TimeZone = TimeZone.getDefault()): String {
        val today = dayStart(now, zone)
        val day = dayStart(timestamp, zone)
        val c = Calendar.getInstance(zone)
        c.timeInMillis = today
        c.add(Calendar.DAY_OF_YEAR, -1)
        val yesterday = c.timeInMillis
        return when (day) {
            today -> "Today"
            yesterday -> "Yesterday"
            else -> {
                c.timeInMillis = timestamp
                "${c.get(Calendar.DAY_OF_MONTH)} ${MONTHS[c.get(Calendar.MONTH)]} ${c.get(Calendar.YEAR)}"
            }
        }
    }

    /** Symbol and colour (ARGB) for the round icon in front of a row. */
    data class CategoryStyle(val symbol: String, val color: Int)

    fun categoryStyle(category: String?): CategoryStyle = when (category?.uppercase(Locale.ROOT)) {
        "GROCERIES" -> CategoryStyle("🛒", 0xFF2E9E5B.toInt())
        "FOOD" -> CategoryStyle("🍽", 0xFFE08A1E.toInt())
        "FUEL" -> CategoryStyle("⛽", 0xFFC2477A.toInt())
        "TRAVEL" -> CategoryStyle("✈", 0xFF3B82C4.toInt())
        "SUBSCRIPTION" -> CategoryStyle("🔁", 0xFF7B5EA7.toInt())
        "BILLS" -> CategoryStyle("🧾", 0xFF0E7C86.toInt())
        "MEDICAL" -> CategoryStyle("💊", 0xFFD64545.toInt())
        "SHOPPING" -> CategoryStyle("🛍", 0xFF8E6BBF.toInt())
        "TRANSFER", "BILL_PAYMENT" -> CategoryStyle("⇄", 0xFF607D8B.toInt())
        "SALARY" -> CategoryStyle("💼", 0xFF2E9E5B.toInt())
        "REFUND" -> CategoryStyle("↩", 0xFF2E9E5B.toInt())
        "CASHBACK" -> CategoryStyle("🎁", 0xFFE0A31E.toInt())
        else -> CategoryStyle("•", 0xFF8A8F98.toInt())
    }

    /** A real payee, or null when only the bank is known. */
    fun payeeOrNull(tx: Transaction): String? =
        listOf(tx.merchantName, tx.payeeId).firstOrNull { !it.isNullOrBlank() }?.trim()

    /** A day heading in the list, with what was spent that day. */
    data class DayHeader(val label: String, val spentMinor: Long)

    /** Money out that counts as spending: rupee debits that are not transfers or card-bill payments. */
    fun isSpending(tx: Transaction): Boolean =
        tx.transactionType == TransactionType.DEBIT &&
            tx.currency.equals("INR", ignoreCase = true) &&
            !tx.category.equals("TRANSFER", ignoreCase = true) &&
            !tx.category.equals("BILL_PAYMENT", ignoreCase = true)

    fun daySpendMinor(day: List<Transaction>): Long = day.filter { isSpending(it) }.sumOf { it.amountPaise }

    /** "Due today", "Due tomorrow", "Due in 5 days". */
    fun dueLabel(daysUntil: Int): String = when {
        daysUntil <= 0 -> "Due today"
        daysUntil == 1 -> "Due tomorrow"
        else -> "Due in $daysUntil days"
    }

    fun dueIsUrgent(daysUntil: Int): Boolean = daysUntil <= 3

    private val ACRONYM_BANKS = setOf("SBI", "HDFC", "ICICI", "IDFC", "HSBC", "PNB", "RBL", "IDBI", "BOB", "UCO", "AU", "YES")

    /** "AXIS" -> "Axis", "HDFC" stays "HDFC". */
    fun bankLabel(bank: String?): String? {
        val b = bank?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (b.uppercase(Locale.ROOT) in ACRONYM_BANKS) return b.uppercase(Locale.ROOT)
        // Not sentenceCase(): that keeps words of four letters or fewer uppercase (right for UPI, wrong for Axis).
        return b.replace('_', ' ').lowercase(Locale.ROOT).replaceFirstChar { it.uppercase() }
    }

    /** "BANK_TRANSFER" -> "Bank transfer"; short codes such as UPI or NEFT stay uppercase. */
    fun sentenceCase(raw: String): String {
        val words = raw.replace('_', ' ').trim()
        if (words.length <= 4 && !words.contains(' ')) return words.uppercase(Locale.ROOT)
        return words.lowercase(Locale.ROOT).replaceFirstChar { it.uppercase() }
    }

    data class CategoryTotal(val category: String, val minor: Long)

    /**
     * Money spent per category between [from] (inclusive) and [to] (exclusive). Credits and own-account
     * transfers are not spending.
     */
    fun spendingByCategory(transactions: List<Transaction>, from: Long, to: Long): List<CategoryTotal> =
        transactions
            .filter {
                it.transactionType == TransactionType.DEBIT &&
                    it.timestamp in from until to &&
                    !it.category.equals("TRANSFER", ignoreCase = true) &&
                    !it.category.equals("BILL_PAYMENT", ignoreCase = true)
            }
            .groupBy { it.category?.takeIf { c -> c.isNotBlank() } ?: "OTHER" }
            .map { (category, rows) -> CategoryTotal(category, rows.sumOf { it.amountPaise }) }
            .sortedByDescending { it.minor }

    /** [start, end) of the month that is [offset] months from the one containing [now]. */
    fun monthRange(now: Long, offset: Int, zone: TimeZone = TimeZone.getDefault()): Pair<Long, Long> {
        val c = Calendar.getInstance(zone)
        c.timeInMillis = now
        c.set(Calendar.DAY_OF_MONTH, 1)
        c.set(Calendar.HOUR_OF_DAY, 0)
        c.set(Calendar.MINUTE, 0)
        c.set(Calendar.SECOND, 0)
        c.set(Calendar.MILLISECOND, 0)
        c.add(Calendar.MONTH, offset)
        val start = c.timeInMillis
        c.add(Calendar.MONTH, 1)
        return start to c.timeInMillis
    }

    fun monthTitle(start: Long, zone: TimeZone = TimeZone.getDefault()): String {
        val c = Calendar.getInstance(zone)
        c.timeInMillis = start
        return "${MONTHS[c.get(Calendar.MONTH)]} ${c.get(Calendar.YEAR)}"
    }

    /** Whole days from [now] until the next [dueDay] of a month (0 = today). A day past month end falls on its last day. */
    fun daysUntilDue(dueDay: Int, now: Long, zone: TimeZone = TimeZone.getDefault()): Int {
        val today = dayStart(now, zone)
        val c = Calendar.getInstance(zone)
        c.timeInMillis = today
        fun dueIn(monthOffset: Int): Long {
            val d = Calendar.getInstance(zone)
            d.timeInMillis = today
            d.set(Calendar.DAY_OF_MONTH, 1)
            d.add(Calendar.MONTH, monthOffset)
            d.set(Calendar.DAY_OF_MONTH, minOf(dueDay, d.getActualMaximum(Calendar.DAY_OF_MONTH)))
            return d.timeInMillis
        }
        var due = dueIn(0)
        if (due < today) due = dueIn(1)
        val dst = Calendar.getInstance(zone)
        dst.timeInMillis = due
        // Count calendar days, not 24-hour blocks, so a DST change cannot shift the answer.
        var days = 0
        val walk = Calendar.getInstance(zone)
        walk.timeInMillis = today
        while (walk.timeInMillis < due && days < 400) { walk.add(Calendar.DAY_OF_YEAR, 1); days++ }
        return days
    }

    /**
     * The card figure as one line, whichever the person chose in Settings. The percentage is always how much of
     * the limit is used: "₹10,331.95 left of ₹2,45,000.00 (95%)" or "₹2,34,668.05 outstanding of ₹2,45,000.00 (95%)".
     */
    fun limitLine(
        usedText: String, limitText: String, usedPercent: Int, leftText: String,
        showRemaining: Boolean, shared: Boolean = false
    ): String =
        (if (showRemaining) "$leftText left" else "$usedText outstanding") +
            " of $limitText" + (if (shared) " shared" else "") + " ($usedPercent%)"

    const val DISPLAY_REMAINING = "remaining"
    const val DISPLAY_OUTSTANDING = "outstanding"

    /** One card's choice ([DISPLAY_REMAINING], [DISPLAY_OUTSTANDING] or null to follow Settings) over the Settings default. */
    fun showRemaining(override: String?, settingsDefault: Boolean): Boolean = when (override) {
        DISPLAY_REMAINING -> true
        DISPLAY_OUTSTANDING -> false
        else -> settingsDefault
    }

    /**
     * What a card's limit looks like on the screen, in two lines: what is used of the total, with its share, and
     * what is left. "₹46,136.35 of ₹2,06,000.00 (21%)" then "₹1,61,863.65 left". [shared] marks one limit used
     * by several cards.
     */
    fun limitLines(usedText: String, limitText: String, usedPercent: Int, leftText: String, shared: Boolean = false): String =
        "$usedText of $limitText" + (if (shared) " shared" else "") + " ($usedPercent%)\n$leftText left"

    /**
     * "Difference: ₹47,508.00 (the home total is higher)" for the Sync Splitwise dialog, or null when the two
     * totals are the same. [money] formats an amount in paise.
     */
    fun differenceLine(homeMinor: Long, expenseMinor: Long, money: (Long) -> String): String? {
        val difference = homeMinor - expenseMinor
        return when {
            difference > 0 -> "Difference: ${money(difference)} (the home total is higher)"
            difference < 0 -> "Difference: ${money(-difference)} (the Expense app is higher)"
            else -> null
        }
    }

    /** Share of the limit in use, 0..100 (rounded); 0 when no limit is set. A credit balance counts as 0. */
    fun utilisationPercent(outstandingMinor: Long, limitMinor: Long): Int =
        if (limitMinor <= 0) 0 else (outstandingMinor.coerceAtLeast(0) * 100 / limitMinor).coerceIn(0, 100).toInt()

    /** How little of the limit is left: 0 = plenty, 1 = getting low (<=40% left), 2 = low (<=15%), 3 = almost gone (<=5%). */
    fun limitLevel(usedPercent: Int): Int = when (100 - usedPercent) {
        in Int.MIN_VALUE..5 -> 3
        in 6..15 -> 2
        in 16..40 -> 1
        else -> 0
    }
}
