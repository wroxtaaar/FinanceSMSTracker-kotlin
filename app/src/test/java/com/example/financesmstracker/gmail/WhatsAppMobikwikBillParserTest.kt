package com.example.financesmstracker.gmail

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WhatsAppMobikwikBillParserTest {
    private fun message(bank: String, last4: String, amount: String, due: String) =
        "🔔 Hi Abdul,\n\nYour $bank Credit Card bill for card ending *XX$last4* is now ready.\n\n" +
            "Amount Due: $amount\nDue Date: $due\n\n" +
            "Pay via MobiKwik. Fast, secure and rewarding.\n\nIgnore if already paid."

    @Test
    fun readsAnAxisBill() {
        val bill = WhatsAppMobikwikBillParser.parse(message("AXIS BANK", "1175", "₹79003.31", "21 Dec 2026"))!!
        assertEquals("AXIS", bill.bank)
        assertEquals("1175", bill.accountLastFour)
        assertEquals(7_900_331L, bill.amountPaise)
        assertEquals("2026-12-21", bill.dueDate)
        assertFalse(bill.statement)
    }

    @Test
    fun readsAnAmountWithoutDecimals() {
        val hdfc = WhatsAppMobikwikBillParser.parse(message("HDFC BANK", "5304", "₹8191", "22 Dec 2026"))!!
        assertEquals("HDFC", hdfc.bank)
        assertEquals("5304", hdfc.accountLastFour)
        assertEquals(819_100L, hdfc.amountPaise)
        assertEquals("2026-12-22", hdfc.dueDate)

        val indusind = WhatsAppMobikwikBillParser.parse(message("INDUSIND BANK", "3526", "₹47508", "23 Dec 2026"))!!
        assertEquals("INDUSIND", indusind.bank)
        assertEquals("3526", indusind.accountLastFour)
        assertEquals(4_750_800L, indusind.amountPaise)
    }

    @Test
    fun readsTheSpelledOutStateBankOfIndia() {
        val bill = WhatsAppMobikwikBillParser.parse(message("STATE BANK OF INDIA", "0065", "₹8544.59", "21 Dec 2026"))!!
        assertEquals("SBI", bill.bank)
        assertEquals("0065", bill.accountLastFour)
        assertEquals(854_459L, bill.amountPaise)
    }

    @Test
    fun readsAnIciciBill() {
        val bill = WhatsAppMobikwikBillParser.parse(message("ICICI BANK", "8001", "₹3058.19", "20 Dec 2026"))!!
        assertEquals("ICICI", bill.bank)
        assertEquals("8001", bill.accountLastFour)
        assertEquals(305_819L, bill.amountPaise)
        assertEquals("2026-12-20", bill.dueDate)
    }

    @Test
    fun theSameTextOnOneLineStillReads() {
        val flat = message("AXIS BANK", "9206", "₹69247.74", "21 Dec 2026").replace("*", "").replace("\n", " ")
        val bill = WhatsAppMobikwikBillParser.parse(flat)!!
        assertEquals(6_924_774L, bill.amountPaise)
        assertEquals("9206", bill.accountLastFour)
    }

    @Test
    fun aNotificationCutShortIsNeverReadAsASmallerAmount() {
        val full = message("AXIS BANK", "1175", "₹79003.31", "21 Dec 2026")
        assertNull(WhatsAppMobikwikBillParser.parse(full.substringBefore("79003.31") + "79003.3…"))
        assertNull(WhatsAppMobikwikBillParser.parse(full.substringBefore("79003.31") + "790…"))
        assertNull(WhatsAppMobikwikBillParser.parse(full.substringBefore("Amount Due")))
    }

    @Test
    fun otherMobikwikMessagesAreNotBills() {
        assertNull(WhatsAppMobikwikBillParser.parse("Every Bill Has its Reward. Get up to ₹200 Cashback on Full Credit Card Bill Payment. Code: FULLPAY"))
        assertNull(WhatsAppMobikwikBillParser.parse("Your Super Saver Deal is here! Add money via Credit Card & get Flat ₹50 cashback. Use code WALLETSAVER."))
        assertNull(WhatsAppMobikwikBillParser.parse(null))
        assertNull(WhatsAppMobikwikBillParser.parse("   "))
    }

    @Test
    fun aBillWithoutTheLastFourDigitsOrAKnownBankIsNotGuessed() {
        val full = message("AXIS BANK", "1175", "₹79003.31", "21 Dec 2026")
        assertNull(WhatsAppMobikwikBillParser.parse(full.replace("XX1175", "")))
        assertNull(WhatsAppMobikwikBillParser.parse(full.replace("AXIS BANK", "SOME OTHER BANK")))
    }

    @Test
    fun aNilBillIsIgnored() {
        assertNull(WhatsAppMobikwikBillParser.parse(message("AXIS BANK", "1175", "₹0", "21 Dec 2026")))
    }

    @Test
    fun onlyTheMobikwikChatIsRead() {
        assertTrue(WhatsAppMobikwikBillParser.isMobikwikChat("MobiKwik"))
        assertTrue(WhatsAppMobikwikBillParser.isMobikwikChat("  MobiKwik ✔"))
        assertFalse(WhatsAppMobikwikBillParser.isMobikwikChat("Rahul (MobiKwik)"))
        assertFalse(WhatsAppMobikwikBillParser.isMobikwikChat("CRED"))
        assertFalse(WhatsAppMobikwikBillParser.isMobikwikChat(null))
        assertNotNull(WhatsAppMobikwikBillParser.parse(message("AXIS BANK", "1175", "₹79003.31", "21 Dec 2026")))
    }
}
