package com.example.financesmstracker

import com.example.financesmstracker.receiver.SmsInboxCatchUp
import org.junit.Assert.assertEquals
import org.junit.Test

class SmsInboxCatchUpTest {
    private val hour = 60L * 60 * 1000
    private val day = 24 * hour

    @Test
    fun theFirstScanLooksBackFourDays() {
        assertEquals(10 * day - 4 * day, SmsInboxCatchUp.scanFrom(10 * day, 0L))
    }

    @Test
    fun laterScansStartAnHourBeforeTheLastOne() {
        assertEquals(10 * day - 5 * hour - hour, SmsInboxCatchUp.scanFrom(10 * day, 10 * day - 5 * hour))
    }

    @Test
    fun aVeryOldLastScanIsStillCappedAtFourDays() {
        assertEquals(10 * day - 4 * day, SmsInboxCatchUp.scanFrom(10 * day, 1 * day))
    }
}
