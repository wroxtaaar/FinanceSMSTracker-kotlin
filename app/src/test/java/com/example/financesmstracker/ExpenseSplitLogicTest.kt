package com.example.financesmstracker

import com.example.financesmstracker.integration.ExpensePart
import com.example.financesmstracker.integration.ExpenseSplitLogic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class ExpenseSplitLogicTest {
    private fun part(minor: Long, text: String = "x") = ExpensePart(text, null, "p", minor)

    @Test fun amountsAreParsedToPaise() {
        assertEquals(1200_00L, ExpenseSplitLogic.parseMinor("1,200"))
        assertEquals(12_50L, ExpenseSplitLogic.parseMinor("₹12.5"))
        assertNull(ExpenseSplitLogic.parseMinor("0"))
        assertNull(ExpenseSplitLogic.parseMinor("abc"))
        assertNull(ExpenseSplitLogic.parseMinor("1.234"))
    }

    @Test fun remainingShrinksAsPartsAreAdded() {
        assertEquals(40_00L, ExpenseSplitLogic.remaining(100_00, listOf(part(60_00))))
        assertEquals(0L, ExpenseSplitLogic.remaining(100_00, listOf(part(60_00), part(40_00))))
    }

    @Test fun severalTransactionsMustBeSplitToTheLastPaisa() {
        assertNotNull(ExpenseSplitLogic.problem(100_00, listOf(part(30_00)), exact = true))
        assertNotNull(ExpenseSplitLogic.problem(100_00, listOf(part(60_00), part(50_00)), exact = true))
        assertNull(ExpenseSplitLogic.problem(100_00, listOf(part(60_00), part(40_00)), exact = true))
    }

    @Test fun overAllocationAndBlanksAreRefused() {
        assertNotNull(ExpenseSplitLogic.problem(100_00, listOf(part(70_00), part(40_00))))
        assertNotNull(ExpenseSplitLogic.problem(100_00, listOf(part(50_00, " "))))
        assertNotNull(ExpenseSplitLogic.problem(100_00, emptyList()))
        // Part of the amount may stay unallocated: it keeps the amber dot until the rest is added.
        assertNull(ExpenseSplitLogic.problem(100_00, listOf(part(30_00))))
    }
}
