package com.example.financesmstracker.parser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Messages taken from a real inbox audit: meaningful ones are read, noise is left out. */
class SmsAuditCoverageTest {
    private val manager = SmsParserManager()

    @Test
    fun promotionalSendersAreRecognised() {
        assertTrue(SenderTrustManager.isPromotionalSender("AD-HDFCBK-P"))
        assertFalse(SenderTrustManager.isPromotionalSender("AD-HDFCBK-S"))
        assertFalse(SenderTrustManager.isPromotionalSender("AD-HDFCBK"))
    }

    @Test
    fun convertedToEmiNoticeIsNotASpend() {
        assertTrue(
            SenderTrustManager.isNonTransactionalFinancialMessage(
                "HDFC Bank Cardmember, Txn of Rs.14727.00 at WWW AMAZON IN GURGAON IND converted to 06 months EMI on 07/11/2026. Refer amort schedule sent to your registered email id. EMI amt is exclusive of GST."
            )
        )
    }

    @Test
    fun hdfcAllCapsPaymentIsACardBillPayment() {
        val p = CardBillPaymentSmsParser.parse(
            "AD-HDFCBK",
            "DEAR HDFCBANK CARDMEMBER, PAYMENT OF Rs. 5033.00 RECEIVED TOWARDS YOUR CREDIT CARD ENDING WITH 5304 ON 21-7-2024.YOUR AVAILABLE LIMIT IS RS. 71737.42"
        )!!
        assertEquals(503_300L, p.amountPaise)
        assertEquals("5304", p.cardLastFour)
    }

    @Test
    fun sbiEStatementIsACardStatement() {
        val s = CardBillStatementParser.parse(
            "VM-SBICRD",
            "E-statement of SBI Credit Card ending XX65 dated 01/04/2024 has been mailed. If not received, SMS ENRS to 5676791. Total Amt Due Rs 3005; Min Amt Due Rs 200; Payable by 21/04/2024. Click https://sbicard.com/quickpaynet to pay your bill"
        )!!
        assertEquals(300_500L, s.amountPaise)
        assertEquals("65", s.accountLastTwo)
    }

    @Test
    fun axisAutoDebitEmiIsADebitWithACleanNarration() {
        val r = manager.parse(
            "CP-AXISBK-S",
            "Debit INR 11100.00\nAxis Bank A/c XX3370\n10-05-25 09:05:12\nPPR009312668590_EMI_10-05-\nWhatsApp BAL to 917036165000\nNot You? SMS BLOCKALL CustID to 919951860002"
        )
        assertNotNull(r)
        assertTrue(r.isTransaction)
        assertEquals(TransactionType.DEBIT, r.transactionType)
        assertEquals(1_110_000L, r.amountPaise)
        assertEquals("3370", r.accountLastFour)
        assertEquals("PPR009312668590_EMI_10-05", r.merchantName)
    }

    @Test
    fun axisTxnReversalIsACredit() {
        val r = manager.parse(
            "AD-AXISBK-S",
            "Txn reversal of SGD 1.38 at ORACLE  SIN was successful. \nCard no. XX9861\n09-11-25 13:14:28 IST\nAvl Limit: INR 168055.21\nAxis Bank"
        )
        assertNotNull(r)
        assertEquals(TransactionType.CREDIT, r.transactionType)
    }

    @Test
    fun iciciCardUpiDebitIsASpend() {
        val r = manager.parse(
            "TM-ICICIB",
            "ICICI Bank Credit Card XX0005 debited for INR 20.00 on 07-Sep-23 for UPI-325045448512-Azeem. To dispute call 18001080/SMS BLOCK 0005 to 9215676766"
        )
        assertNotNull(r)
        assertTrue(r.isTransaction)
        assertEquals(TransactionType.DEBIT, r.transactionType)
        assertEquals(2_000L, r.amountPaise)
        assertEquals("0005", r.accountLastFour)
        assertEquals("Azeem", r.merchantName)
    }

    @Test
    fun indusIndCardSpendIsRead() {
        val r = manager.parse(
            "VM-INDUSB",
            "INR 387.96 spent on IndusInd Card XX3526 on 09-07-2023 07:54:34 pm at BOOKMYSHOW COM. Avl Lmt: INR 59,612.04. To dispute, call 18602677777/SMS BLOCK 3526 to 5676757"
        )
        assertNotNull(r)
        assertTrue(r.isTransaction)
        assertEquals(TransactionType.DEBIT, r.transactionType)
        assertEquals(38_796L, r.amountPaise)
        assertEquals("3526", r.accountLastFour)
    }

    @Test
    fun hsbcCardSpendIsRead() {
        val r = manager.parse(
            "JM-HSBCIN",
            "HSBC Credit Card xx5145 used at GOOGLE CLOUD for INR 2.00 on 17/11/26. Avl limit INR 169998.00; due INR 2.00."
        )
        assertNotNull(r)
        assertTrue(r.isTransaction)
        assertEquals(200L, r.amountPaise)
        assertEquals("5145", r.accountLastFour)
    }

    @Test
    fun hsbcLimitChangeNoticeIsNotASpend() {
        val r = manager.parse(
            "JM-HSBCIN",
            "Dear Customer, transaction limits on your HSBC Credit Card ending with 5145 have been changed as per your request. Please find further details in the email sent by us in this regard."
        )
        assertFalse(r.isTransaction)
    }
}

class HdfcMaskedAccountTest {
    private val manager = SmsParserManager()

    @Test
    fun debitedFromHdfcBankXxKeepsTheLastFour() {
        val r = manager.parse(
            "HDFCBK",
            "UPDATE: INR 5,000.00 debited from HDFC Bank XX9591 on 10-FEB-23. Info: UPI-PostPe-cf.postpe@icici-ICIC0DC0099-304189337200-Payment from Phone"
        )
        assertEquals("9591", r.accountLastFour)
    }

    @Test
    fun creditedToMaskedAccountKeepsTheLastFour() {
        val r = manager.parse(
            "AD-HDFCBK",
            "HDFC Bank: Rs. 17000.00 credited to a/c XXXXXX9591 on 05-02-23 by a/c linked to VPA 9205971964@ybl (UPI Ref No  340275573962)."
        )
        assertEquals("9591", r.accountLastFour)
    }

    @Test
    fun cardWithSingleXKeepsTheLastFour() {
        val r = manager.parse(
            "AD-HDFCBK",
            "Rs.159.59 spent on HDFC Bank Card x5304 at UBER INDIA SYSTE PVT L on 2025-04-09:17:09:51.Not U? To Block & Reissue Call 18002586161/SMS BLOCK CC 5304 to 7308080808"
        )
        assertEquals("5304", r.accountLastFour)
    }

    @Test
    fun securityWithheldNoticeIsNotASpend() {
        assertEquals(
            true,
            SenderTrustManager.isNonTransactionalFinancialMessage(
                "Dear Customer, transaction of INR 51,180.00 on ICICI Bank Credit Card XX1012 is withheld due to security reasons. Please call our Customer Care."
            )
        )
    }
}

class CardPaymentWordingsTest {
    private fun pay(sender: String, body: String) = CardBillPaymentSmsParser.parse(sender, body)

    @Test
    fun hdfcSettlementNoticeIsACardPaymentMarkedAsSettlement() {
        val p = pay("JM-HDFCBK-S", "HDFC Bank Cardmember, Online Payment of Rs.8191 vide Ref# NN99F6000 was credited to your card ending 5304 On 13/DEC/2026_value Date 13/DEC/2026")!!
        assertEquals(819_100L, p.amountPaise)
        assertEquals("HDFC", p.cardBank)
        assertEquals("5304", p.cardLastFour)
        assertEquals("NN99F6000", p.reference)
        assertEquals(true, p.isSettlement)
    }

    @Test
    fun iciciVisaMoneyTransferPayment() {
        val p = pay("TM-ICICIB", "Dear Customer, Payment of INR 5000 for your ICICI Bank Credit Card Account XX1012 has been received through Visa Money Transfer on 10-FEB-23. Thank you.")!!
        assertEquals(500_000L, p.amountPaise)
        assertEquals("ICICI", p.cardBank)
    }

    @Test
    fun sbiVisaMoneyTransferPayment() {
        val p = pay("BP-MYSBIC", "We have received payment of Rs. 1000 via Visa Money Transfer and same has been credited to your SBI Card no xxxx65 on 02-feb-23.You can also use NEFT to pay your SBI Card bill and get credit of funds within 3 banking hrs.")!!
        assertEquals(100_000L, p.amountPaise)
        assertEquals("SBI", p.cardBank)
    }

    @Test
    fun indusIndThankYouPayment() {
        val p = pay("VM-INDUSB", "Dear Customer, thank you for your Payment of INR 388.00 towards your IndusInd Bank Credit Card on 04/08/2023 - IndusInd Bank")!!
        assertEquals(38_800L, p.amountPaise)
        assertEquals("INDUSIND", p.cardBank)
    }

    @Test
    fun mobiKwikCardPayment() {
        val p = pay("VM-MOBIKW", "Payment of Rs.100 received for your AXIS BANK LTD. card ending with XXXXXXXXXXXX0116 on 14-05-2023 07:57:34 and shall reflect in your a/c shortly. -MobiKwik")!!
        assertEquals(10_000L, p.amountPaise)
        assertEquals("AXIS", p.cardBank)
        assertEquals("0116", p.cardLastFour)
    }

    @Test
    fun axisReversedSpendIsACredit() {
        val r = SmsParserManager().parse("TM-AxisBK", "Txn of INR 34.44 on Axis Bank Credit Card no. XX0116 on 29-01-23 22:29:54 at UBERINDIASY is reversed. Avl limit ( INR): 12600. Call 18605005555, if txn not done by you - Axis Bank")
        assertEquals(TransactionType.CREDIT, r.transactionType)
        assertEquals(3_444L, r.amountPaise)
    }

    @Test
    fun overdueRemindersAreNotSpends() {
        assertTrue(SenderTrustManager.isNonTransactionalFinancialMessage("Your Axis Bank Ace Credit Card XX0116 bill of INR 32229.32 is overdue. Pls make min payment of INR -3130 to continue using your Credit CARD"))
        assertTrue(SenderTrustManager.isNonTransactionalFinancialMessage("We are yet to receive the payment for your Axis Bank PERSONAL LOAN A/c. Kindly repay the total overdue of INR 11500.00 at the earliest"))
    }
}
