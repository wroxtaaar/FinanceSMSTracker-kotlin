package com.example.financesmstracker

import com.example.financesmstracker.integration.ExpenseMissingLogic
import org.junit.Assert.assertEquals
import org.junit.Test

class ExpenseMissingLogicTest {
    private val rows = listOf(1L to "sms:1", 2L to "sms:2", 3L to "gmail:3", 4L to "sms:4")

    @Test
    fun onlyRowsTheServerListsAsMissingGetTheDot() {
        assertEquals(setOf(2L, 3L), ExpenseMissingLogic.dotRows(rows, setOf("sms:2", "gmail:3", "sms:999"), emptySet()))
    }

    @Test
    fun aRowWhoseAddIsInProgressOrFailedShowsItsOwnTagInstead() {
        assertEquals(setOf(3L), ExpenseMissingLogic.dotRows(rows, setOf("sms:2", "gmail:3"), setOf(2L)))
    }

    @Test
    fun nothingMissingMeansNoDotsAtAll() {
        assertEquals(emptySet<Long>(), ExpenseMissingLogic.dotRows(rows, emptySet(), emptySet()))
        assertEquals(emptySet<Long>(), ExpenseMissingLogic.dotRows(emptyList(), setOf("sms:1"), emptySet()))
    }
}
