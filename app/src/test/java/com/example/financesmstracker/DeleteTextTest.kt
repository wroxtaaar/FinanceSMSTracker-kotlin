package com.example.financesmstracker

import com.example.financesmstracker.ui.DeleteText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DeleteTextTest {
    @Test
    fun theTitleAndMessageFollowTheCount() {
        assertEquals("Delete 1 transaction?", DeleteText.title(1))
        assertEquals("Delete 3 transactions?", DeleteText.title(3))
        assertTrue(DeleteText.message(1, "₹500.00").startsWith("₹500.00 in total. This removes it"))
        assertTrue(DeleteText.message(2, "₹1,200.00").contains("removes them"))
    }

    @Test
    fun theResultSaysWhatHappened() {
        assertEquals("Transaction deleted. The removal is queued for Oracle.", DeleteText.result(1, 0))
        assertEquals("4 transactions deleted. The removals are queued for Oracle.", DeleteText.result(4, 0))
        assertEquals("3 deleted, 1 could not be deleted", DeleteText.result(3, 1))
        assertEquals("Could not delete the transactions", DeleteText.result(0, 2))
    }
}
