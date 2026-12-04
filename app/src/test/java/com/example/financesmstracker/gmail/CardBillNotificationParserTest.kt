package com.example.financesmstracker.gmail

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class CardBillNotificationParserTest {
    @Test
    fun detectsAxisStatementNotificationWithoutAmount() {
        val result = CardBillNotificationParser.parse(
            "cc.statements",
            """
            Airtel Axis Bank Rupay Credit Card ending XX06 - October 2026
            Dear Customer,
            Please find enclosed your credit card statement for OCTOBER 2026.
            Total Amount Due
            INR
            Minimum Amount Due
            """.trimIndent(),
            null,
            null
        )

        assertNotNull(result)
        assertEquals("AXIS", result!!.bank)
        assertEquals("06", result.accountLastTwo)
        assertEquals(null, result.amountPaise)
    }

    @Test
    fun detectsAxisStatementNotificationWithAmount() {
        val result = CardBillNotificationParser.parse(
            "cc.statements",
            "Your Axis Bank Credit Card statement ending XX75. Total Amount Due INR 45859 Dr.",
            null,
            null
        )

        assertNotNull(result)
        assertEquals("AXIS", result!!.bank)
        assertEquals("75", result.accountLastTwo)
        assertEquals(4585900L, result.amountPaise)
    }

    @Test
    fun detectsIndusindStatementNotificationWithTotalDue() {
        val result = CardBillNotificationParser.parse(
            "IndusInd Bank Credit Card",
            "Your IndusInd Bank Credit Card statement for period 04-Nov-26 to 03-Dec-26\n" +
                "Credit Card statement for the period04-Nov-26 to 03-Dec-26 is attached for card number XXXX XXXX XXXX 3526.\n" +
                "Total Due:\n₹ 47508.00 DR\nMinimum Due: ₹951.00",
            null,
            null
        )

        assertNotNull(result)
        assertEquals("INDUSIND", result!!.bank)
        assertEquals("3526", result.accountLastFour)
        assertEquals("26", result.accountLastTwo)
        assertEquals(4750800L, result.amountPaise)
    }

    @Test
    fun indusindNotificationCutBeforeTheAmountStillTriggersTheGmailPass() {
        val result = CardBillNotificationParser.parse(
            "IndusInd Bank Credit Card",
            "Your IndusInd Bank Credit Card statement for period 04-Nov-26 to 03-Dec-26 " +
                "is attached for card number XXXX XXXX XXXX 3526. Total Due:",
            null,
            null
        )

        assertNotNull(result)
        assertEquals("3526", result!!.accountLastFour)
        assertEquals(null, result.amountPaise)
    }

    @Test
    fun nilStatementAmountIsNotSentAsABill() {
        val result = CardBillNotificationParser.parse(
            "IndusInd Bank Credit Card",
            "Your IndusInd Bank Credit Card statement is attached for card number XXXX XXXX XXXX 3526.\n" +
                "Total Due:\n₹ 0.00 CR\nMinimum Due: ₹0.00",
            null,
            null
        )

        assertNotNull(result)
        assertEquals(null, result!!.amountPaise)
    }
}
