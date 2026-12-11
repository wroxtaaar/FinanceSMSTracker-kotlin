package com.example.financesmstracker

import com.example.financesmstracker.data.Transaction
import com.example.financesmstracker.parser.AccountType
import com.example.financesmstracker.parser.PaymentMethod
import com.example.financesmstracker.parser.TransactionType
import com.example.financesmstracker.ui.HomeFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

class HomeFormatTest {
    private val ist = TimeZone.getTimeZone("Asia/Kolkata")

    private fun at(y: Int, m: Int, d: Int, h: Int = 12): Long =
        Calendar.getInstance(ist).apply { clear(); set(y, m, d, h, 0, 0) }.timeInMillis

    private fun tx(amount: Long, ts: Long, category: String?, type: TransactionType = TransactionType.DEBIT, merchant: String? = null) =
        Transaction(
            amountPaise = amount, transactionType = type, paymentMethod = PaymentMethod.UPI,
            accountType = AccountType.BANK_ACCOUNT, bank = "AXIS", merchantName = merchant, payeeId = null,
            accountLastFour = "1234", refNumber = null, timestamp = ts, smsHash = "h$ts$amount",
            category = category, parserConfidence = 1f
        )

    @Test
    fun dayLabelsAreTodayYesterdayThenDate() {
        val now = at(2026, Calendar.NOVEMBER, 27, 9)
        assertEquals("Today", HomeFormat.dayLabel(at(2026, Calendar.NOVEMBER, 27, 0), now, ist))
        assertEquals("Yesterday", HomeFormat.dayLabel(at(2026, Calendar.NOVEMBER, 26, 23), now, ist))
        assertEquals("24 Nov 2026", HomeFormat.dayLabel(at(2026, Calendar.NOVEMBER, 24), now, ist))
    }

    @Test
    fun spendingSkipsCreditsAndTransfersAndSortsByAmount() {
        val nov = HomeFormat.monthRange(at(2026, Calendar.NOVEMBER, 15), 0, ist)
        val rows = listOf(
            tx(10_000, at(2026, Calendar.NOVEMBER, 2), "GROCERIES"),
            tx(5_000, at(2026, Calendar.NOVEMBER, 3), "GROCERIES"),
            tx(90_000, at(2026, Calendar.NOVEMBER, 4), "FUEL"),
            tx(500_000, at(2026, Calendar.NOVEMBER, 5), "TRANSFER"),
            tx(700_000, at(2026, Calendar.NOVEMBER, 6), "SALARY", TransactionType.CREDIT),
            tx(1_000, at(2026, Calendar.OCTOBER, 31), "FUEL"),
            tx(300, at(2026, Calendar.NOVEMBER, 7), null)
        )
        val result = HomeFormat.spendingByCategory(rows, nov.first, nov.second)
        assertEquals(listOf("FUEL", "GROCERIES", "OTHER"), result.map { it.category })
        assertEquals(15_000L, result[1].minor)
    }

    @Test
    fun monthRangeCoversTheWholeMonthAndOffsetsWork() {
        val (start, end) = HomeFormat.monthRange(at(2026, Calendar.NOVEMBER, 27), 0, ist)
        assertEquals(at(2026, Calendar.NOVEMBER, 1, 0), start)
        assertEquals(at(2026, Calendar.DECEMBER, 1, 0), end)
        assertEquals("Oct 2026", HomeFormat.monthTitle(HomeFormat.monthRange(at(2026, Calendar.NOVEMBER, 27), -1, ist).first, ist))
    }

    @Test
    fun payeeIsNullWhenOnlyTheBankIsKnown() {
        assertNull(HomeFormat.payeeOrNull(tx(1, 1, "FOOD", merchant = "  ")))
        assertEquals("TANVEER HOTEL", HomeFormat.payeeOrNull(tx(1, 1, "FOOD", merchant = "TANVEER HOTEL")))
    }

    @Test
    fun dueDayCountsToTheNextOccurrence() {
        val now = at(2026, Calendar.NOVEMBER, 27, 9)
        assertEquals(3, HomeFormat.daysUntilDue(30, now, ist))
        assertEquals(0, HomeFormat.daysUntilDue(27, now, ist))
        assertEquals(8, HomeFormat.daysUntilDue(5, now, ist)) // 5 Dec
        assertEquals(3, HomeFormat.daysUntilDue(31, at(2026, Calendar.FEBRUARY, 25), ist)) // 28 Feb
    }

    @Test
    fun utilisationIsClampedAndZeroWithoutALimit() {
        assertEquals(0, HomeFormat.utilisationPercent(5_000, 0))
        assertEquals(25, HomeFormat.utilisationPercent(25_000, 100_000))
        assertEquals(100, HomeFormat.utilisationPercent(250_000, 100_000))
        assertEquals(0, HomeFormat.utilisationPercent(-500, 100_000))
    }

    @Test
    fun theLimitIsShownAsUsedOfTotalWithTheShareAndThenWhatIsLeft() {
        assertEquals(
            "₹46,136.35 of ₹2,06,000.00 (21%)\n₹1,61,863.65 left",
            HomeFormat.limitLines("₹46,136.35", "₹2,06,000.00", 21, "₹1,61,863.65")
        )
        assertEquals(
            "₹1,46,773.05 of ₹2,45,000.00 shared (59%)\n₹98,226.95 left",
            HomeFormat.limitLines("₹1,46,773.05", "₹2,45,000.00", 59, "₹98,226.95", shared = true)
        )
    }

    @Test
    fun theCardLineShowsEitherTheRemainingLimitOrWhatIsOutstandingWithTheSameUsedPercent() {
        assertEquals(
            "₹10,331.95 left of ₹2,45,000.00 (95%)",
            HomeFormat.limitLine("₹2,34,668.05", "₹2,45,000.00", 95, "₹10,331.95", showRemaining = true)
        )
        assertEquals(
            "₹2,34,668.05 outstanding of ₹2,45,000.00 shared (95%)",
            HomeFormat.limitLine("₹2,34,668.05", "₹2,45,000.00", 95, "₹10,331.95", showRemaining = false, shared = true)
        )
    }

    @Test
    fun theSyncDialogNamesTheDifferenceAndWhichSideIsHigher() {
        val money = { minor: Long -> "₹" + minor / 100 }
        assertEquals(
            "Difference: ₹47508 (the home total is higher)",
            HomeFormat.differenceLine(24_877_100L, 20_126_300L, money)
        )
        assertEquals(
            "Difference: ₹100 (the Expense app is higher)",
            HomeFormat.differenceLine(1_000_000L, 1_010_000L, money)
        )
        assertNull(HomeFormat.differenceLine(5_000L, 5_000L, money))
    }

    @Test
    fun aCardsOwnChoiceBeatsTheSettingsDefault() {
        assertEquals(true, HomeFormat.showRemaining(HomeFormat.DISPLAY_REMAINING, false))
        assertEquals(false, HomeFormat.showRemaining(HomeFormat.DISPLAY_OUTSTANDING, true))
        assertEquals(true, HomeFormat.showRemaining(null, true))
        assertEquals(false, HomeFormat.showRemaining(null, false))
        assertEquals(true, HomeFormat.showRemaining("garbage", true))
    }
}
