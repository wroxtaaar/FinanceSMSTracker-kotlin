package com.example.financesmstracker

import com.example.financesmstracker.ui.CardBills
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CardBillsTest {
    private val money: (Long) -> String = { "₹${it / 100}" }

    @Test
    fun billIsWhatIsDueAndActiveSpendIsTheRest() {
        val b = CardBills.of(listOf(6_824_774L, 0L), listOf(6_824_774L + 6_427_320L, 9_851_500L), usedOfLimitMinor = 23_103_594L)
        assertEquals(6_824_774L, b.billMinor)
        assertEquals(6_427_320L + 9_851_500L, b.activeMinor)
        assertEquals(0L, b.emiHeldMinor)
    }

    @Test
    fun limitUsedBeyondWhatIsOutstandingIsHeldByEmis() {
        val b = CardBills.of(listOf(0L), listOf(0L), usedOfLimitMinor = 4_413_635L)
        assertEquals(4_413_635L, b.emiHeldMinor)
        assertEquals("EMIs ₹44136", b.line(money))
    }

    @Test
    fun aCreditOnOneCardDoesNotReduceAnothersSpend() {
        assertEquals(300_000L, CardBills.of(listOf(0L, 0L), listOf(-50_000L, 300_000L), null).activeMinor)
    }

    @Test
    fun roundingInTheTypedLimitIsNotAnEmi() {
        assertEquals(0L, CardBills.of(listOf(0L), listOf(100_000L), 100_050L).emiHeldMinor)
    }

    @Test
    fun nothingOwedGivesNoLine() {
        assertNull(CardBills.of(listOf(0L), listOf(0L), null).line(money))
    }
}
