package com.example.financesmstracker.parser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class CardBillStatementParserTest {
    @Test
    fun parsesAxis9206StatementSms() {
        val result = CardBillStatementParser.parse(
            "AD-AXISBK",
            """
            Your statement for Axis Bank Credit Card no. XX9206 is generated.
            Due on: 21-10-26
            Total amt: INR Dr. 53136.06
            Min amt due: INR Dr. 1063.00
            """.trimIndent()
        )

        assertNotNull(result)
        assertEquals(5313606L, result!!.amountPaise)
        assertEquals("AXIS", result.bank)
        assertEquals("9206", result.accountLastFour)
    }

    @Test
    fun parsesAxis1175StatementSms() {
        val result = CardBillStatementParser.parse(
            "AD-AXISBK-S",
            """
            Your statement for Axis Bank Credit Card no. XX1175 is generated.
            Due on: 21-10-26
            Total amt: INR Dr. 45859.00
            Min amt due: INR Dr. 918.00
            """.trimIndent()
        )

        assertNotNull(result)
        assertEquals(4585900L, result!!.amountPaise)
        assertEquals("AXIS", result.bank)
        assertEquals("1175", result.accountLastFour)
    }

    @Test
    fun doesNotTreatCardPurchaseAsBill() {
        val result = CardBillStatementParser.parse(
            "AD-AXISBK-S",
            """
            Spent INR 9402
            Axis Bank Card no. XX9206
            02-10-26 17:31:24 IST
            BIOTECH PHA
            Avl Limit: INR 120491.14
            """.trimIndent()
        )

        assertNull(result)
    }

    @Test
    fun parsesExplicitCreditCardPaymentConfirmationSms() {
        val result = CardBillPaymentSmsParser.parse(
            "AD-SBICRD",
            "Payment of Rs.7,773.00 received towards SBI Credit Card XXXX-0065. Ref no. 1234567890."
        )

        assertNotNull(result)
        assertEquals(777300L, result!!.amountPaise)
        assertEquals("SBI", result.cardBank)
        assertEquals("0065", result.cardLastFour)
        assertEquals(PaymentMethod.UNKNOWN, result.paymentMethod)
        assertEquals("1234567890", result.reference)
    }

    @Test
    fun doesNotTreatBankDebitToCredAsCardBillPayment() {
        val result = CardBillPaymentSmsParser.parse(
            "AD-HDFCBK-T",
            """
            Sent Rs.7773.00
            From HDFC Bank A/C *9591
            To CRED Club
            On 02/10/26
            Ref 664110896238
            """.trimIndent()
        )

        assertNull(result)
    }

    @Test
    fun doesNotTreatStatementDueAsCardBillPayment() {
        val result = CardBillPaymentSmsParser.parse(
            "AD-AXISBK-S",
            """
            Your statement for Axis Bank Credit Card no. XX9206 is generated.
            Due on: 21-10-26
            Total amt: INR Dr. 53136.06
            """.trimIndent()
        )

        assertNull(result)
    }

    @Test
    fun parsesCredBillGeneratedSms() {
        val result = CardBillStatementParser.parse(
            "JK-CREDIN-S",
            "Your credit card bill for Axis Bank XXXX-1175 has been generated.\n\n" +
                "Total amount: INR 1,79,761.31\nDue date: November 21, 2026\n\n" +
                "Tap on the link to pay: https://link.cred.club/CREDIN/link/G8My__30 and avoid late payment fees. - CRED"
        )
        assertNotNull(result)
        assertEquals(17976131L, result!!.amountPaise)
        assertEquals("AXIS", result.bank)
        assertEquals("1175", result.accountLastFour)
    }

    @Test
    fun credBillWithoutCardIsNotGuessed() {
        val result = CardBillStatementParser.parse(
            "AX-CREDIN-S",
            "Update from CRED:\n\nYour credit card bill has been generated.\n\n" +
                "Total amount: INR 325.80\nDue Date: January 21, 2026"
        )
        assertNull(result)
    }

    @Test
    fun parsesIndusindBillDueSms() {
        val result = CardBillStatementParser.parse(
            "AX-INDUSB-S",
            "INR 47508.00 due on your Indusind Bank Credit Card XX3526 by 23/12/26. Min. Due: INR 951.00. " +
                "If dues unpaid or over limit, click here to pay online immediately: " +
                "https://pay.billdesk.com/cardnet-instapay/induscard or via the Mobile App: " +
                "https://indieapp-prod.onelink.me/QNjJ/imiiacf7"
        )

        assertNotNull(result)
        assertEquals(4750800L, result!!.amountPaise)
        assertEquals("INDUSIND", result.bank)
        assertEquals("3526", result.accountLastFour)
    }

    @Test
    fun parsesCredIndusindBillGeneratedSms() {
        val result = CardBillStatementParser.parse(
            "JK-CREDIN-S",
            "Your credit card bill for IndusInd Bank XXXX-3526 has been generated.\n\n" +
                "Total amount: INR 47,508.00\nDue date: December 23, 2026\n\n" +
                "Tap on the link to pay: https://link.cred.club/CREDIN/link/G8My__30 and avoid late payment fees. - CRED"
        )

        assertNotNull(result)
        assertEquals(4750800L, result!!.amountPaise)
        assertEquals("INDUSIND", result.bank)
        assertEquals("3526", result.accountLastFour)
    }

    @Test
    fun indusindNilDueSmsIsNotABill() {
        val result = CardBillStatementParser.parse(
            "AX-INDUSB-S",
            "INR 0.00 CR due on your Indusind Bank Credit Card XX3526 by 23/11/26. Min. Due: INR 0.00. " +
                "If dues unpaid or over limit, click here to pay online immediately: " +
                "https://pay.billdesk.com/cardnet-instapay/induscard"
        )

        assertNull(result)
    }

    @Test
    fun indusindLoanOfferSmsIsNotABill() {
        assertNull(
            CardBillStatementParser.parse(
                "AX-INDUSB-S",
                "CUSTOMER UPDATE Your Credit Card is ready with a Loan Against Credit Limit. " +
                    "Check details of service: https://inbl.in/INDUSB/MN1za2ELtY - IndusInd Bank"
            )
        )
    }
}
