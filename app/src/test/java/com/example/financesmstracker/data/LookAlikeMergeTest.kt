package com.example.financesmstracker.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.financesmstracker.integration.OracleTransaction
import com.example.financesmstracker.parser.AccountType
import com.example.financesmstracker.parser.PaymentMethod
import com.example.financesmstracker.parser.TransactionType
import com.example.financesmstracker.util.HashUtil
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Guards the bug where three equal ₹50 card spends at different shops were folded into one row that kept
 * whichever time was written last. Runs against a real (Robolectric) SQLite database.
 */
@RunWith(RobolectricTestRunner::class)
class LookAlikeMergeTest {
    private lateinit var context: Context
    private lateinit var dbHelper: FinanceDatabaseHelper
    private lateinit var repository: TransactionRepository

    private val hour = 60L * 60L * 1000L
    private val base = 1_800_000_000_000L

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.deleteDatabase("finance_tracker.db")
        dbHelper = FinanceDatabaseHelper(context)
        repository = TransactionRepository(dbHelper, context)
    }

    @After
    fun tearDown() {
        dbHelper.close()
        context.deleteDatabase("finance_tracker.db")
    }

    private fun cardSpend(merchant: String, at: Long, body: String) = Transaction(
        amountPaise = 5000L,
        transactionType = TransactionType.DEBIT,
        paymentMethod = PaymentMethod.CARD,
        accountType = AccountType.CREDIT_CARD,
        bank = "AXIS",
        merchantName = merchant,
        payeeId = null,
        accountLastFour = "9206",
        refNumber = null,
        timestamp = at,
        smsHash = HashUtil.sha256(body),
        category = "GROCERIES",
        parserConfidence = 0.95f
    )

    private fun gmailCopy(id: String, merchant: String, at: Long) = OracleTransaction(
        id = id,
        amountMinor = 5000L,
        currency = "INR",
        transactionType = "DEBIT",
        paymentMethod = "CARD",
        accountType = "CREDIT_CARD",
        bank = "AXIS",
        merchantOrPayee = merchant,
        accountLast4 = "9206",
        reference = null,
        timestamp = at,
        category = "GROCERIES",
        confidence = 0.95f
    )

    @Test
    fun equalSpendsAtDifferentShopsStayThreeRows() {
        val a = repository.insertTransaction(cardSpend("Mr ISRAR", base, "sms a"))
        val b = repository.insertTransaction(cardSpend("FOZIYA RIZV", base + 5 * hour, "sms b"))
        val c = repository.insertTransaction(cardSpend("Dr dilshad", base + 10 * hour, "sms c"))

        assertEquals(3, setOf(a, b, c).size)
        assertEquals("Mr ISRAR", repository.getTransactionById(a)?.merchantName)
        assertEquals("FOZIYA RIZV", repository.getTransactionById(b)?.merchantName)
        assertEquals(base + 10 * hour, repository.getTransactionById(c)?.timestamp)
    }

    @Test
    fun theSameMessageTwiceIsADuplicate() {
        val tx = cardSpend("Mr ISRAR", base, "sms once")
        assertTrue(repository.insertTransaction(tx) > 0)
        assertEquals(-1L, repository.insertTransaction(tx))
    }

    @Test
    fun aGmailCopyOfADifferentShopNeverRewritesAnotherRow() {
        val mine = repository.insertTransaction(cardSpend("Dr dilshad", base + 10 * hour, "sms dr"))

        repository.upsertOracleGmailTransaction(gmailCopy("gmail:foziya", "FOZIYA RIZV", base + 2 * hour))
        repository.upsertOracleGmailTransaction(gmailCopy("gmail:israr", "Mr ISRAR", base))

        val row = repository.getTransactionById(mine)!!
        assertEquals("Dr dilshad", row.merchantName)
        assertEquals(base + 10 * hour, row.timestamp)
    }

    @Test
    fun aGmailCopyOfTheSameShopMergesIntoItsRow() {
        val mine = repository.insertTransaction(cardSpend("Dr dilshad", base, "sms dr"))
        val merged = repository.upsertOracleGmailTransaction(gmailCopy("gmail:dr", "Dr dilshad", base + 1000L))
        assertEquals(mine, merged)
        assertNotEquals(0L, merged)
    }

    @Test
    fun theHistoryRepairPutsARowBackAtTheServersTimeOnlyForTheSameSpend() {
        val scheme = com.example.financesmstracker.integration.OracleIds.Scheme("p", 0L, 0L)
        val wrongTime = base
        val rightTime = base + 10 * hour
        val id = repository.insertTransaction(cardSpend("Dr dilshad", wrongTime, "sms dr"))
        val other = repository.insertTransaction(cardSpend("Mr ISRAR", base + 20 * hour, "sms mr"))

        val remote = listOf(
            gmailCopy(scheme.transactionId(id), "Dr dilshad", rightTime),
            // Same id slot would be wrong merchant: must be left alone.
            gmailCopy(scheme.transactionId(other), "SOMEONE ELSE", base + 30 * hour)
        )

        assertEquals(1, repository.repairWrongTimesFromOracle(remote, scheme))
        assertEquals(rightTime, repository.getTransactionById(id)?.timestamp)
        assertEquals(base + 20 * hour, repository.getTransactionById(other)?.timestamp)
        // Running it again changes nothing.
        assertEquals(0, repository.repairWrongTimesFromOracle(remote, scheme))
    }
}
