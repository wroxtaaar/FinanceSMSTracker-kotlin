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

    @Test
    fun aRowNewerThanTheServersLastAnswerGetsTheDotAtOnce() {
        val now = 10_000_000L
        val rows = listOf(Triple(1L, "sms:1", now - 5_000L), Triple(2L, "sms:2", now - 500_000L))
        assertEquals(setOf(1L), ExpenseMissingLogic.newSinceAnswer(rows, now - 60_000L, now, emptySet(), emptySet()))
    }

    @Test
    fun aNewRowAlreadyInExpenseOrBeingAddedGetsNoGuessedDot() {
        val now = 10_000_000L
        val rows = listOf(Triple(1L, "sms:1", now - 5_000L), Triple(2L, "sms:2", now - 5_000L))
        assertEquals(emptySet<Long>(), ExpenseMissingLogic.newSinceAnswer(rows, 0L, now, setOf("sms:1"), setOf(2L)))
    }

    @Test
    fun aRowOlderThanTwoDaysNeverGetsAGuessedDot() {
        val now = 10L * 24 * 60 * 60 * 1000
        val rows = listOf(Triple(1L, "sms:1", now - 3L * 24 * 60 * 60 * 1000))
        assertEquals(emptySet<Long>(), ExpenseMissingLogic.newSinceAnswer(rows, 0L, now, emptySet(), emptySet()))
    }
}
