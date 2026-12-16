package com.example.financesmstracker.ui

/**
 * What a set of cards owes, split the way the statements work: the Bill (due on the due date) and the Active spend
 * (everything since the statement). [emiHeldMinor] is limit that is used up without being outstanding, such as an EMI
 * that is billed month by month: it lowers what you can spend but is neither Bill nor Active spend.
 */
data class CardBills(val billMinor: Long, val activeMinor: Long, val emiHeldMinor: Long) {
    val outstandingMinor: Long get() = billMinor + activeMinor

    companion object {
        /**
         * [billsMinor] / [balancesMinor] are the cards' Bill and live outstanding balance; [usedOfLimitMinor] is limit
         * minus the available limit you entered, or null when there is none. Bill is never negative; Active spend may
         * be, when a card was paid ahead, but it counts as 0 here so a credit on one card does not hide another's spend.
         */
        fun of(billsMinor: List<Long>, balancesMinor: List<Long>, usedOfLimitMinor: Long?): CardBills {
            val bill = billsMinor.sumOf { it.coerceAtLeast(0L) }
            val active = balancesMinor.zip(billsMinor) { balance, b -> (balance - b.coerceAtLeast(0L)).coerceAtLeast(0L) }.sum()
            val outstanding = bill + active
            val held = usedOfLimitMinor?.let { (it - outstanding).coerceAtLeast(0L) } ?: 0L
            // Less than a rupee is rounding in the limit the user typed, not an EMI.
            return CardBills(bill, active, if (held >= 100L) held else 0L)
        }

        fun plus(a: CardBills, b: CardBills) =
            CardBills(a.billMinor + b.billMinor, a.activeMinor + b.activeMinor, a.emiHeldMinor + b.emiHeldMinor)
    }

    /** "Bill ₹68,248 · Active ₹64,273 · EMIs ₹44,136" (an empty part is left out; null when all are 0). */
    fun line(money: (Long) -> String): String? {
        val parts = buildList {
            if (billMinor > 0) add("Bill ${money(billMinor)}")
            if (activeMinor > 0) add("Active ${money(activeMinor)}")
            if (emiHeldMinor > 0) add("EMIs ${money(emiHeldMinor)}")
        }
        return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
    }
}
