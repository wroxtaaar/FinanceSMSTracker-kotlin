package com.example.financesmstracker.gmail

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WhatsAppCredBillParserTest {
    private val statement =
        "New smart statement for your HDFC Bank XXXX-5304 is here!\n\n" +
            "Good news: *CRED protect detected no hidden charges* in your October's statement.\n\n" +
            "Bill amount: *₹5,238.00*\nDue date: October 22, 2026\n\n" +
            "_Click below to view all your spends, refunds and payments with smart statemeny"

    private val reminder =
        "Payment for your ICICI Bank card XXXX-1012 is due on December 16, 2026.\n\n" +
            "Bill amount: *₹1,854.00*\n\n_Pay early to avoid any late payment fees_"

    @Test
    fun readsTheSmartStatementMessage() {
        val bill = WhatsAppCredBillParser.parse(statement)!!
        assertEquals("HDFC", bill.bank)
        assertEquals("5304", bill.accountLastFour)
        assertEquals(523_800L, bill.amountPaise)
        assertEquals("2026-10-22", bill.dueDate)
        assertTrue(bill.statement)
    }

    @Test
    fun readsTheDueDateReminder() {
        val bill = WhatsAppCredBillParser.parse(reminder)!!
        assertEquals("ICICI", bill.bank)
        assertEquals("1012", bill.accountLastFour)
        assertEquals(185_400L, bill.amountPaise)
        assertEquals("2026-12-16", bill.dueDate)
        assertFalse(bill.statement)
    }

    @Test
    fun theSameTextWithoutBoldMarksOnOneLineStillReads() {
        val flat = reminder.replace("*", "").replace("_", "").replace("\n", " ")
        val bill = WhatsAppCredBillParser.parse(flat)!!
        assertEquals(185_400L, bill.amountPaise)
        assertEquals("1012", bill.accountLastFour)
    }

    @Test
    fun rupeeWordingsAreAccepted() {
        assertEquals(
            185_400L,
            WhatsAppCredBillParser.parse(reminder.replace("₹1,854.00", "Rs. 1,854.00"))!!.amountPaise
        )
        assertEquals(
            185_400L,
            WhatsAppCredBillParser.parse(reminder.replace("₹1,854.00", "INR 1,854.00"))!!.amountPaise
        )
    }

    @Test
    fun aNotificationCutShortIsNeverReadAsASmallerAmount() {
        assertNull(WhatsAppCredBillParser.parse(statement.substringBefore("5,238.00") + "5,2…"))
        assertNull(WhatsAppCredBillParser.parse(statement.substringBefore("5,238.00") + "5,238.0…"))
        assertNull(WhatsAppCredBillParser.parse(statement.substringBefore("5,238.00") + "5,238"))
        assertNull(WhatsAppCredBillParser.parse(statement.substringBefore("Bill amount")))
    }

    @Test
    fun otherCredMessagesAreNotBills() {
        assertNull(WhatsAppCredBillParser.parse("Get 10% cashback on your HDFC Bank card XXXX-5304 spends this month"))
        assertNull(WhatsAppCredBillParser.parse("Your payment of ₹5,238.00 to HDFC Bank card XXXX-5304 was successful"))
        assertNull(WhatsAppCredBillParser.parse("You earned 250 CRED coins on your ICICI Bank card XXXX-1012"))
        assertNull(WhatsAppCredBillParser.parse(null))
        assertNull(WhatsAppCredBillParser.parse("   "))
    }

    @Test
    fun aMessageNeedsTheCardsLastFourDigits() {
        assertNull(WhatsAppCredBillParser.parse(reminder.replace("XXXX-1012", "")))
    }

    @Test
    fun onlyCredsChatIsRecognised() {
        assertTrue(WhatsAppCredBillParser.isCredChat("CRED"))
        assertTrue(WhatsAppCredBillParser.isCredChat("  cred "))
        assertTrue(WhatsAppCredBillParser.isCredChat("~ CRED"))
        assertTrue(WhatsAppCredBillParser.isCredChat("CRED Bank Updates"))
        assertFalse(WhatsAppCredBillParser.isCredChat("Credit Card Offers"))
        assertFalse(WhatsAppCredBillParser.isCredChat("Rizwan"))
        assertFalse(WhatsAppCredBillParser.isCredChat("Family group"))
        assertFalse(WhatsAppCredBillParser.isCredChat(null))
        assertNotNull(WhatsAppCredBillParser.parse(statement))
    }
}
