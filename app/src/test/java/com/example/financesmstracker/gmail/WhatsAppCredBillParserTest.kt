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

    @Test
    fun readsTheIndusindDueDateReminder() {
        val bill = WhatsAppCredBillParser.parse(
            "Payment for your IndusInd Bank card XXXX-3526 is due on December 23, 2026.\n\n" +
                "Bill amount: *₹47,508.00*\n\n_Pay early to avoid any late payment fees_"
        )!!
        assertEquals("INDUSIND", bill.bank)
        assertEquals("3526", bill.accountLastFour)
        assertEquals(4_750_800L, bill.amountPaise)
        assertEquals("2026-12-23", bill.dueDate)
    }

    @Test
    fun readsTheSbiDueDateReminder() {
        val bill = WhatsAppCredBillParser.parse(
            "Payment for your SBI card XXXX-0065 is due on December 21, 2026.\n\n" +
                "Bill amount: *₹8,545.00*\n\n_Pay early to avoid any late payment fees_"
        )!!
        assertEquals("SBI", bill.bank)
        assertEquals("0065", bill.accountLastFour)
        assertEquals(854_500L, bill.amountPaise)
    }

    @Test
    fun readsTheCredProtectAlertThatCarriesTheBill() {
        val bill = WhatsAppCredBillParser.parse(
            "CRED protect alert:\nEmi fees worth ₹299.00 found in December's statement for your HDFC Bank XXXX-5304 card.\n\n" +
                "Bill amount: ₹8,191.00\nDue date: December 22, 2026\n\n" +
                "Click below to view details on your charges and smart statement now"
        )!!
        assertEquals("HDFC", bill.bank)
        assertEquals("5304", bill.accountLastFour)
        assertEquals(819_100L, bill.amountPaise)
        assertEquals("2026-12-22", bill.dueDate)
    }

    @Test
    fun aCredChargeAlertWithoutABillAmountIsNotABill() {
        assertNull(
            WhatsAppCredBillParser.parse(
                "CRED protect alert:\nBank charges have been detected for your Axis Bank XXXX-9206 card.\n\n" +
                    "Here are the details:\n\nAmount: ₹25.40\nType: Fuel surcharge\nDetected in: December statement\n\n" +
                    "Review your smart statement now."
            )
        )
        assertNull(
            WhatsAppCredBillParser.parse(
                "Your bank has confirmed that there are no dues on your latest bill (due on November 21, 2026)."
            )
        )
    }
}
