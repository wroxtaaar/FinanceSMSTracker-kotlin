package com.example.financesmstracker.integration

/** The arithmetic of the "Split into parts" sheet, kept free of views so it can be tested. */
object ExpenseSplitLogic {
    /** Amount typed as rupees ("12", "12.5", "1,200.00") to paise; null when it is not a positive amount. */
    fun parseMinor(text: String): Long? {
        val clean = text.trim().replace(",", "").removePrefix("₹").trim()
        if (clean.isEmpty()) return null
        val value = clean.toBigDecimalOrNull() ?: return null
        if (value.scale() > 2 && value.stripTrailingZeros().scale() > 2) return null
        val minor = value.movePointRight(2).setScale(0, java.math.RoundingMode.HALF_UP).toLong()
        return minor.takeIf { it > 0 }
    }

    fun allocated(parts: List<ExpensePart>): Long = parts.sumOf { it.amountMinor }

    /** Paise of the transaction still not written to Expense (negative when the parts add up to too much). */
    fun remaining(totalMinor: Long, parts: List<ExpensePart>): Long = totalMinor - allocated(parts)

    /** Null when the parts can be sent, otherwise what to tell the user. */
    fun problem(totalMinor: Long, parts: List<ExpensePart>, exact: Boolean = false): String? = when {
        parts.isEmpty() -> "Add at least one part"
        parts.any { it.amountMinor <= 0 } -> "Every part needs an amount"
        parts.any { it.description.isBlank() } -> "Every part needs a description"
        remaining(totalMinor, parts) < 0 -> "The parts add up to more than the transaction"
        exact && remaining(totalMinor, parts) > 0 -> "The parts must add up to the whole total"
        else -> null
    }

    fun money(minor: Long): String = "₹" + String.format(java.util.Locale.US, "%.2f", minor / 100.0)
}
