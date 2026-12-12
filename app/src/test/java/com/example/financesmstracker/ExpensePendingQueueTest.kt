package com.example.financesmstracker

import com.example.financesmstracker.integration.ExpensePendingLogic
import com.example.financesmstracker.integration.PendingExpense
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExpensePendingQueueTest {
    private fun job(id: String, vararg oracle: String, local: List<Long> = listOf(1L), failed: Boolean = false, attempts: Int = 0) =
        PendingExpense(id, local, oracle.toList(), "chai", "g1", "me", 1_000L, attempts, failed, null)

    @Test
    fun aJobSurvivesBeingWrittenAsTextEvenWithOddCharacters() {
        val original = PendingExpense(
            id = "a|b,c",
            localIds = listOf(12L, 99L),
            oracleIds = listOf("sms:x", "gmail:y~z"),
            description = "20 ka adrak\n55 ki pyaz | “quotes” ₹ और हिंदी,\nline3",
            groupId = null,
            payerId = "user-1",
            createdAt = 1_795_000_000_000L,
            attempts = 3,
            failed = true,
            error = "Oracle request HTTP 422: {\"detail\":\"That group no longer exists\"}"
        )
        assertEquals(original, PendingExpense.decode(original.encode()))
        val noError = original.copy(error = null, description = "", failed = false)
        assertEquals(noError, PendingExpense.decode(noError.encode()))
    }

    @Test
    fun borrowedSurvivesTheQueueAndOldLinesStillRead() {
        val borrowed = job("1", "a").copy(borrowed = true)
        assertEquals(borrowed, PendingExpense.decode(borrowed.encode()))
        // A line saved by the previous build has no borrowed field and reads as a normal job.
        val old = job("2", "b").encode().substringBeforeLast("|")
        assertEquals(job("2", "b"), PendingExpense.decode(old))
    }

    @Test
    fun aListOfJobsRoundTripsAndBrokenLinesAreSkipped() {
        val items = listOf(job("1", "a"), job("2", "b", "c", local = listOf(2L, 3L)))
        val text = ExpensePendingLogic.encodeAll(items) + "\nnot a job\n\n"
        assertEquals(items, ExpensePendingLogic.decodeAll(text))
        assertEquals(emptyList<PendingExpense>(), ExpensePendingLogic.decodeAll(null))
    }

    @Test
    fun onlyUnreachableAndServerTroubleAreRetried() {
        assertTrue(ExpensePendingLogic.isRetryable("Unable to resolve host \"oracle\""))
        assertTrue(ExpensePendingLogic.isRetryable("timeout"))
        assertTrue(ExpensePendingLogic.isRetryable("Oracle request HTTP 503: {\"detail\":\"Expense unreachable\"}"))
        assertTrue(ExpensePendingLogic.isRetryable("Oracle request HTTP 502: bad gateway"))
        assertTrue(ExpensePendingLogic.isRetryable("Oracle request HTTP 429: slow down"))
        assertTrue(ExpensePendingLogic.isRetryable(null))
        assertFalse(ExpensePendingLogic.isRetryable("Oracle request HTTP 422: {\"detail\":\"That group no longer exists in Expense\"}"))
        assertFalse(ExpensePendingLogic.isRetryable("Oracle request HTTP 401: unauthorized"))
        assertFalse(ExpensePendingLogic.isRetryable("Oracle URL is not configured"))
    }

    @Test
    fun theFirstHttpCodeDecidesEvenWhenTheDetailMentionsAnother() {
        assertFalse(ExpensePendingLogic.isRetryable("Oracle request HTTP 422: {\"detail\":\"Expense HTTP 503: x\"}"))
    }

    @Test
    fun successRemovesTheJobAndFailureEitherWaitsOrNeedsTheUser() {
        val items = listOf(job("1", "a"), job("2", "b"))
        assertEquals(listOf("2"), ExpensePendingLogic.afterAttempt(items, "1", null).map { it.id })

        val waiting = ExpensePendingLogic.afterAttempt(items, "1", "timeout").first { it.id == "1" }
        assertEquals(1, waiting.attempts)
        assertFalse(waiting.failed)
        assertEquals("timeout", waiting.error)

        val refused = ExpensePendingLogic.afterAttempt(items, "1", "Oracle request HTTP 422: no").first { it.id == "1" }
        assertTrue(refused.failed)
    }

    @Test
    fun aJobThatKeepsFailingToConnectEventuallyNeedsTheUser() {
        val last = job("1", "a", attempts = ExpensePendingLogic.MAX_ATTEMPTS - 1)
        assertTrue(ExpensePendingLogic.afterAttempt(listOf(last), "1", "timeout").first().failed)
    }

    @Test
    fun typingAgainReplacesTheWaitingJobForTheSameTransactions() {
        val old = job("old", "a", "b")
        val other = job("other", "z")
        val replaced = ExpensePendingLogic.enqueue(listOf(old, other), job("new", "b", "c"))
        assertEquals(listOf("other", "new"), replaced.map { it.id })
    }

    @Test
    fun theNextJobIsTheFirstOneThatIsNotFailedAndDue() {
        val a = job("a", "1", failed = true)
        val b = job("b", "2")
        val c = job("c", "3")
        assertEquals("b", ExpensePendingLogic.nextToSend(listOf(a, b, c), 100, emptyMap())!!.id)
        assertEquals("c", ExpensePendingLogic.nextToSend(listOf(a, b, c), 100, mapOf("b" to 500L))!!.id)
        assertNull(ExpensePendingLogic.nextToSend(listOf(a, b), 100, mapOf("b" to 500L)))
    }

    @Test
    fun rowStatesMarkSendingAndFailed() {
        val states = ExpensePendingLogic.states(
            listOf(job("a", "1", local = listOf(5L, 6L)), job("b", "2", local = listOf(7L), failed = true))
        )
        assertEquals(mapOf(5L to false, 6L to false, 7L to true), states)
    }

    @Test
    fun retriesBackOff() {
        assertEquals(5_000L, ExpensePendingLogic.retryDelayMs(1))
        assertEquals(15_000L, ExpensePendingLogic.retryDelayMs(2))
        assertEquals(45_000L, ExpensePendingLogic.retryDelayMs(3))
        assertEquals(120_000L, ExpensePendingLogic.retryDelayMs(7))
    }

    @Test
    fun theServersSentenceIsShownWithoutTheWrapper() {
        assertEquals(
            "That group no longer exists in Expense",
            ExpensePendingLogic.friendly("Oracle request HTTP 422: {\"detail\":\"That group no longer exists in Expense\"}")
        )
        assertEquals("timeout", ExpensePendingLogic.friendly("timeout"))
        assertEquals("Unavailable", ExpensePendingLogic.friendly(null))
    }
}
