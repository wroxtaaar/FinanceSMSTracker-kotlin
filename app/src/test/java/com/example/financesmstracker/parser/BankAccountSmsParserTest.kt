package com.example.financesmstracker.parser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BankAccountSmsParserTest {
    private val manager = SmsParserManager()

    // Left to the review list: either not a transaction, or below the 0.90 bar for automatic recording.
    private fun assertNotAutoRecorded(r: ParserResult) = assertTrue(!r.isTransaction || r.confidence < 0.90f)

    private fun parse(sender: String, body: String) = manager.parse(sender, body)

    @Test
    fun iciciAccountUpiDebitNamesThePayee() {
        val r = parse("VM-ICICIB-S", "ICICI Bank Acct XX0511 debited for Rs 180.00 on 10-Nov-25; DINDUGAL ORIGIN credited. UPI:568069174081. Call 18002662 for dispute.")
        assertTrue(r.isTransaction)
        assertEquals(18_000L, r.amountPaise)
        assertEquals(TransactionType.DEBIT, r.transactionType)
        assertEquals("ICICI", r.bank)
        assertEquals("0511", r.accountLastFour)
        assertEquals("DINDUGAL ORIGIN", r.merchantName)
        assertEquals(PaymentMethod.UPI, r.paymentMethod)
    }

    @Test
    fun iciciAccountCreditWithInfo() {
        val r = parse("VM-ICICIB-S", "ICICI Bank Account XX2270 credited:Rs. 104.00 on 19-May-26. Info ACH*VARUNBEVERAGES LIMI*778. Available Balance is Rs 1,11,231.93")
        assertEquals(TransactionType.CREDIT, r.transactionType)
        assertEquals(10_400L, r.amountPaise)
        assertEquals("ACH*VARUNBEVERAGES LIMI*778", r.merchantName)
    }

    @Test
    fun indusindAccountUpiLayouts() {
        val debit = parse("VM-INDUSB-S", "A/c *XX1234 debited by Rs 1234.00 towards xxxx.yyyy@icici. RRN: 510048508040. Not You? call 18602677777- IndusInd Bank.")
        assertEquals(TransactionType.DEBIT, debit.transactionType)
        assertEquals("xxxx.yyyy@icici", debit.payeeId)
        val credit = parse("VM-INDUSB-S", "A/C *XX1234 credited by Rs 25000.00 from xxxx.yyyy@ybl. RRN:510048508040. Avl Bal:105502.12. Not you? Call 18602677777 - IndusInd bank.")
        assertEquals(TransactionType.CREDIT, credit.transactionType)
        assertEquals(2_500_000L, credit.amountPaise)
        assertEquals("xxxx.yyyy@ybl", credit.payeeId)
    }

    @Test
    fun sbiAccountDebitAndImpsCredit() {
        val debit = parse("AX-SBIINB-S", "Rs.500 debited from A/c X1234 on 13Sep25. Avl Bal Rs.1000. If not done by you, contact customer care.")
        assertEquals(TransactionType.DEBIT, debit.transactionType)
        assertEquals("1234", debit.accountLastFour)
        val credit = parse("AX-SBIINB-S", "Dear Customer, Your a/c no. XXXXXXXX1234 is credited by Rs.2500.50 on 12-11-26 by a/c linked to mobile XXXXXXXXXX-SAMPLE USER (IMPS Ref no 510048508040).If not done by you, call 1800000000. -SBI")
        assertEquals(TransactionType.CREDIT, credit.transactionType)
        assertEquals(250_050L, credit.amountPaise)
    }

    @Test
    fun hsbcPaidFromAccountAndNeftCredit() {
        val paid = parse("VM-HSBCIN-S", "HSBC: INR 1000.50 is paid from account XXXXXX4567 to ELECTRICITY BOARD on 20APR with ref 222222222222. Your available bal is INR 8000.00.")
        assertEquals(TransactionType.DEBIT, paid.transactionType)
        assertEquals("ELECTRICITY BOARD", paid.merchantName)
        val credit = parse("VM-HSBCIN-S", "HSBC: A/c 074-260***-006 is credited with INR 5000.00 on 27NOV at 06.33.02 with UTR CHASH00007392391 as NEFT from CHAS A/c ***6983 of John Doe . Your Avl Bal is INR 15000.50.")
        assertEquals(TransactionType.CREDIT, credit.transactionType)
        assertEquals(PaymentMethod.NEFT, credit.paymentMethod)
    }

    @Test
    fun hdfcNetBankingPayment() {
        val r = parse("VM-HDFCBK-S", "Payment Successful! Rs. 12345.67 from A/c ****4321 to ACMEPAYMENTS via HDFC Bank NetBanking. Not you?Call 18002586161")
        assertEquals(TransactionType.DEBIT, r.transactionType)
        assertEquals("4321", r.accountLastFour)
        assertEquals("ACMEPAYMENTS", r.merchantName)
    }

    @Test
    fun styledMathematicalLettersAreFoldedToPlainText() {
        val r = parse("AD-SBICRD-S", "Rs.90.00 𝗌𝗉𝖾𝗇𝗍 𝗈𝗇 𝗒𝗈𝗎𝗋 𝖲𝖡𝖨 𝖢𝗋𝖾𝖽𝗂𝗍 𝖢𝖺𝗋𝖽 𝖾𝗇𝖽𝗂𝗇𝗀 5667 at SUPREMEGOURMET on 13/02/26. 𝖳𝗋𝗑𝗇. 𝗇𝗈𝗍 𝖽𝗈𝗇𝖾 𝖻𝗒 𝗒𝗈𝗎? 𝖱𝖾𝗉𝗈𝗋𝗍 𝖺𝗍 https://sbicard.com/Dispute")
        assertTrue(r.isTransaction)
        assertEquals("5667", r.accountLastFour)
    }

    @Test
    fun outwardTransferReceiptsBalanceLinesAndBillNoticesAreNotTransactions() {
        assertNotAutoRecorded(parse("VM-ICICIB-S", "ICICI BANK NEFT Transaction with reference number IN00000000000000 for Rs. 22050.00 has been credited to the beneficiary account on 01-02-2026 at 10:32:51"))
        assertNotAutoRecorded(parse("VM-INDUSB-S", "Your A/C 2134***12345 has Avl BAL of INR 1,234.56 as on 05/10/25 04:10 AM. Download IndusMobile from PlayStore - IndusInd Bank"))
        assertNotAutoRecorded(parse("AD-SBICRD-S", "Dear Cardholder, you have a new Jio Postpaid Fetch and Pay bill for Rs. 640.00 due by 25-Nov-2026. - SBI Card"))
    }
}
