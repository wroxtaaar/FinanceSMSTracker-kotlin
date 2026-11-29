package com.example.financesmstracker

import com.example.financesmstracker.integration.ExpenseLinkedLogic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExpenseLinkedLogicTest {
    @Test
    fun updateOnlyWhenEverythingSelectedIsAlreadyInExpense() {
        val known = setOf("a", "b")
        assertTrue(ExpenseLinkedLogic.allLinked(listOf("a"), known))
        assertTrue(ExpenseLinkedLogic.allLinked(listOf("a", "b"), known))
        assertFalse(ExpenseLinkedLogic.allLinked(listOf("a", "c"), known)) // a mix is a new combined expense
        assertFalse(ExpenseLinkedLogic.allLinked(listOf("c"), known))
    }

    @Test
    fun nothingSelectedIsNeverAnUpdate() {
        assertFalse(ExpenseLinkedLogic.allLinked(emptyList(), setOf("a")))
    }

    @Test
    fun theButtonSaysUpdateOrAdd() {
        assertEquals("Update in Expense", ExpenseLinkedLogic.addButtonText(true))
        assertEquals("Add to Expense", ExpenseLinkedLogic.addButtonText(false))
    }
}
