package com.example.financesmstracker.parser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class AxisCardSpendSmsTest {
    @Test
    fun singleLineAxisCardSpendKeepsFullMerchant() {
        val sms = "Spent INR 87440 using Axis Bank Credit Card no. XX1175 on 05-12-26 02:46:59 IST at AKBAR ONLIN. " +
            "Avl limit: INR 1547.15. Not you? SMS BLOCK 1175 to +919951860002. " +
            "To convert the transaction to FLEXI EMI, visit https://ccm.axis.bank.in/AXISBK/MvBI4klm"
        val result = SmsParserManager().parse("AX-AXISBK-S", sms)

        assertNotNull(result)
        assertEquals(true, result.isTransaction)
        assertEquals(8744000L, result.amountPaise)
        assertEquals(TransactionType.DEBIT, result.transactionType)
        assertEquals("1175", result.accountLastFour)
        assertEquals("AKBAR ONLIN", result.merchantName)
    }
}
