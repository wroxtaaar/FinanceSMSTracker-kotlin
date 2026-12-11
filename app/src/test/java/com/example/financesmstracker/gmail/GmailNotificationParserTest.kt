package com.example.financesmstracker.gmail

import com.example.financesmstracker.parser.AccountType
import com.example.financesmstracker.parser.PaymentMethod
import com.example.financesmstracker.parser.TransactionType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GmailNotificationParserTest {

    @Test
    fun parsesHdfcUpiDebitNotification() {
        val result = GmailNotificationParser.parse(
            "HDFC Bank InstaAlerts",
            "Rs.3.00 is debited from your account ending 9591 towards VPA 9205971964@axl (ABDUL WASIQ) on 02-10-26. UPI transaction reference no.: 908490065795.",
            null,
            null
        )

        assertNotNull(result)
        assertEquals(300L, result!!.amountPaise)
        assertEquals(TransactionType.DEBIT, result.transactionType)
        assertEquals(PaymentMethod.UPI, result.paymentMethod)
        assertEquals(AccountType.BANK_ACCOUNT, result.accountType)
        assertEquals("HDFC", result.bank)
        assertEquals("9591", result.accountLastFour)
        assertEquals("9205971964@axl", result.payeeId)
        assertEquals("908490065795", result.refNumber)
    }

    @Test
    fun parsesAxisCreditNotification() {
        val result = GmailNotificationParser.parse(
            "Axis Bank Alerts",
            "INR 3.00 was credited to your A/c.",
            null,
            null
        )

        assertNotNull(result)
        assertEquals(300L, result!!.amountPaise)
        assertEquals(TransactionType.CREDIT, result.transactionType)
        assertEquals(AccountType.BANK_ACCOUNT, result.accountType)
        assertEquals("AXIS", result.bank)
        assertNull(result.accountLastFour)
        assertNull(result.refNumber)
    }

    @Test
    fun hdfcNotificationDoesNotMistakeAxisVpaForIssuingBank() {
        val result = GmailNotificationParser.parse(
            "HDFC Bank InstaAlerts",
            "Rs.7773.00 is debited from your account ending 9591 towards VPA cred.club@axisb (CRED Club) on 02-10-26. UPI transaction reference no.: 664110896238.",
            null,
            null
        )

        assertNotNull(result)
        assertEquals(TransactionType.DEBIT, result!!.transactionType)
        assertEquals("HDFC", result.bank)
        assertEquals(AccountType.BANK_ACCOUNT, result.accountType)
        assertEquals(PaymentMethod.UPI, result.paymentMethod)
        assertEquals("9591", result.accountLastFour)
        assertEquals("cred.club@axisb", result.payeeId)
        assertEquals("664110896238", result.refNumber)
    }

    @Test
    fun axisBankCreditIsNotChangedByCreditCardFooter() {
        val result = GmailNotificationParser.parse(
            "Axis Bank Alerts",
            "INR 3.00 was credited to your A/c.\nThe transaction is subject to your credit card payment terms.",
            null,
            null
        )

        assertNotNull(result)
        assertEquals(300L, result!!.amountPaise)
        assertEquals(TransactionType.CREDIT, result.transactionType)
        assertEquals(AccountType.BANK_ACCOUNT, result.accountType)
        assertEquals(PaymentMethod.UNKNOWN, result.paymentMethod)
        assertEquals("AXIS", result.bank)
    }

    @Test
    fun parsesAxisCreditCardSpendNotificationAsDebit() {
        val result = GmailNotificationParser.parse(
            "Axis Bank Alerts",
            "INR 100 spent on credit card no. XX9206\n02-10-2026\nFurt shop\nAvl Limit: INR 129893.14",
            null,
            null
        )

        assertNotNull(result)
        assertEquals(10000L, result!!.amountPaise)
        assertEquals(TransactionType.DEBIT, result.transactionType)
        assertEquals(AccountType.CREDIT_CARD, result.accountType)
        assertEquals(PaymentMethod.CARD, result.paymentMethod)
        assertEquals("AXIS", result.bank)
        assertEquals("9206", result.accountLastFour)
    }

    @Test
    fun rejectsNonTransactionNotification() {
        val result = GmailNotificationParser.parse(
            "Axis Bank Alerts",
            "Your monthly statement is ready.",
            null,
            null
        )

        assertTrue(result == null)
    }
    @Test
    fun parsesAxisUpiReferenceFromNotificationPayload() {
        val result = GmailNotificationParser.parse(
            "Axis Bank Alerts",
            "INR 10.00 was debited from your A/c. UPI/P2A/911389419630/ABDUL WASIQ",
            null,
            null
        )

        assertNotNull(result)
        assertEquals("911389419630", result!!.refNumber)
    }


    @Test
    fun foreignCurrencySpendIsNotReplacedByAvailableLimit() {
        val result = GmailNotificationParser.parse(
            "Axis Bank",
            "Spent USD 205.7 using Axis Bank Credit Card no. XX1175 on 21-10-26 22:19:26 IST at UZAIRWAYS*C. " +
                "Avl limit: INR 61312.07. Not you? SMS BLOCK 1175 to +919951860002.",
            null,
            null
        )

        assertNotNull(result)
        assertEquals(20570L, result!!.amountPaise)
        assertEquals("USD", result.currency)
        assertEquals(TransactionType.DEBIT, result.transactionType)
        assertEquals(AccountType.CREDIT_CARD, result.accountType)
        assertEquals("1175", result.accountLastFour)
    }

    @Test
    fun alertWithOnlyAnAvailableLimitIsNotATransaction() {
        val result = GmailNotificationParser.parse(
            "Axis Bank",
            "Your card limit update. Avl limit: INR 61312.07.",
            null,
            null
        )
        assertNull(result)
    }

    @Test
    fun aMerchantPaymentReceiptThatNamesNoBankOrCardIsNotATransaction() {
        val result = GmailNotificationParser.parse(
            "update",
            "Here's your Airtel payment receipt! Dear Abd, we have received your payment of Rs 747.65.",
            null,
            null
        )
        assertNull(result)
    }

    @Test
    fun aCreditThatNamesOnlyTheCardDigitsIsStillRead() {
        val result = GmailNotificationParser.parse(
            "update",
            "INR 500.00 was credited to your A/c no. XX1234.",
            null,
            null
        )
        assertNotNull(result)
        assertEquals("1234", result!!.accountLastFour)
    }

    @Test
    fun aPaymentAppsBillPaidConfirmationIsNotACardSpend() {
        val result = GmailNotificationParser.parse(
            "Mobikwik",
            "Your AXIS BANK Credit Card bill of ₹ 5000.0 has now been paid! Your AXIS BANK Credit Card bill is paid.",
            null,
            null
        )
        assertNull(result)
    }

    @Test
    fun parsesTheIndusindApprovedCardTransactionAlert() {
        val result = GmailNotificationParser.parse(
            "Transaction Alert - IndusInd Bank Credit Card",
            "The transaction on your IndusInd Bank Credit Card ending 3526 for INR 47,508.00 on 29-11-2026 02:50:44 pm at Cleartrip Private L is Approved. Available Limit: INR 12,492.06.",
            null,
            null
        )

        assertNotNull(result)
        assertEquals(4_750_800L, result!!.amountPaise) // the spend, not the available limit
        assertEquals(TransactionType.DEBIT, result.transactionType)
        assertEquals(AccountType.CREDIT_CARD, result.accountType)
        assertEquals(PaymentMethod.CARD, result.paymentMethod)
        assertEquals("INDUSIND", result.bank)
        assertEquals("3526", result.accountLastFour)
        assertEquals("Cleartrip Private L", result.merchantName)
    }

    @Test
    fun indusindAlertsThatAreDeclinedOrNotApprovedAreNotSpends() {
        val declined = GmailNotificationParser.parse(
            "Transaction Alert - IndusInd Bank Credit Card",
            "The transaction on your IndusInd Bank Credit Card ending 3526 for INR 47,508.00 on 29-11-2026 02:50:44 pm at Cleartrip Private L is Declined.",
            null,
            null
        )
        assertNull(declined)

        val noOutcome = GmailNotificationParser.parse(
            "Transaction Alert - IndusInd Bank Credit Card",
            "The transaction on your IndusInd Bank Credit Card ending 3526 for INR 47,508.00 on 29-11-2026 02:50:44 pm at Cleartrip Private L",
            null,
            null
        )
        assertNull(noOutcome)
    }

    @Test
    fun theFullIndusindTextInTheExpandedNotificationAlsoWorksWhenTheShortLineIsCutOff() {
        val result = GmailNotificationParser.parse(
            "Transaction Alert - IndusInd Bank Credit Card",
            "The transaction on your IndusInd Bank Credit Card ending 3526 for INR 47,508.00 on 29-11-2026 02:50:44 pm at Cleartrip Pri…",
            "The transaction on your IndusInd Bank Credit Card ending 3526 for INR 47,508.00 on 29-11-2026 02:50:44 pm at Cleartrip Private L is Approved. Available Limit: INR 12,492.06.",
            null
        )
        assertNotNull(result)
        assertEquals(TransactionType.DEBIT, result!!.transactionType)
        assertEquals(4_750_800L, result.amountPaise)
    }

    @Test
    fun aBankMarketingCampaignIsNotASpend() {
        val promo = GmailNotificationParser.parse(
            "SBI Card",
            "Get Flipkart e-Voucher on Your SBI Credit Card Spends",
            "Shop for at least Rs.5000 each across 2 transactions with your SBI Credit Card XX7345 during the offer period and get a purchase reward",
            null
        )
        assertNull(promo)
    }

    @Test
    fun aRealSpendAlertThatMentionsAnOfferIsStillRead() {
        val result = GmailNotificationParser.parse(
            "Transaction Alert from SBI Card",
            "Rs.5000.00 spent on your SBI Credit Card XX7345 at BPCL on 30/11/26. Shop for at least Rs.5000 each across 2 transactions during the offer period.",
            null,
            null
        )
        assertNotNull(result)
        assertEquals(500_000L, result!!.amountPaise)
        assertEquals(TransactionType.DEBIT, result.transactionType)
    }

    @Test
    fun parsesAxisFieldLayoutCardAlertEmail() {
        val result = GmailNotificationParser.parse(
            "Transaction alert on Axis Bank Credit Card no. XX1175",
            "Transaction amount (INR): INR 87440\nMerchant name: AKBAR ONLIN\nAxis Bank Credit Card No.: XX1175\n" +
                "Date and time: 05-12-2026 02:46:59 IST\nAvailable limit (INR): 1547.15\nTotal credit limit (INR): 245000\n" +
                "To convert the Transaction into EMI, Click here",
            null,
            null
        )

        assertNotNull(result)
        assertEquals(8744000L, result!!.amountPaise)
        assertEquals(TransactionType.DEBIT, result.transactionType)
        assertEquals(AccountType.CREDIT_CARD, result.accountType)
        assertEquals("AXIS", result.bank)
        assertEquals("1175", result.accountLastFour)
        assertEquals("AKBAR ONLIN", result.merchantName)
    }

    @Test
    fun declinedAxisFieldLayoutAlertIsNotASpend() {
        val result = GmailNotificationParser.parse(
            "Axis Bank Alerts",
            "Transaction amount (INR): INR 500\nMerchant name: X\nAxis Bank Credit Card No.: XX1175\nTransaction declined",
            null,
            null
        )
        assertNull(result)
    }

    @Test
    fun ignoresPaymentCreditedToLoanAccount() {
        val result = GmailNotificationParser.parse(
            "Axis Bank Alerts",
            "Payment credited to your Loan account no. XX8590 INR 11100.00 on 11-12-26",
            null,
            null
        )
        assertNull(result)
    }

    @Test
    fun loanAccountCreditIsNotATransactionSms() {
        assertTrue(
            com.example.financesmstracker.parser.SenderTrustManager.isNonTransactionalFinancialMessage(
                "INR 11100.00 credited to your Loan A/c XX8590 on 11-12-26"
            )
        )
    }
}
