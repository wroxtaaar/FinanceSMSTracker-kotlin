package com.example.financesmstracker.parser

import java.math.BigDecimal
import java.math.RoundingMode
import java.util.regex.Pattern

/**
 * HSBC credit card spend alerts, e.g.
 * "HSBC Credit Card xx5145 used at GOOGLE CLOUD for INR 2.00 on 17/11/26. Avl limit INR 169998.00; due INR 2.00."
 * Older layout: "HSBC creditcard xxxxx5145 used at district movie ticket for INR 325.80 on 06/12/25.Limit Rs ..."
 * The charge may be in a foreign currency ("for USD 4.00").
 */
class HsbcSmsParser : SmsParser {
    private val used = Pattern.compile(
        "HSBC\\s+Credit\\s*Card\\s+[Xx*]*\\s*([0-9]{4})\\s+used\\s+at\\s+(.+?)\\s+for\\s+(INR|USD|EUR|GBP|SGD|AUD|CAD)\\s*([0-9][0-9,]*(?:\\.[0-9]{1,2})?)",
        Pattern.CASE_INSENSITIVE or Pattern.DOTALL
    )

    override fun parse(sender: String, messageBody: String): ParserResult? {
        val m = used.matcher(messageBody)
        if (!m.find()) return null
        if (SenderTrustManager.isNonTransactionalFinancialMessage(messageBody)) return ParserResult(isTransaction = false)

        val amountPaise = runCatching {
            BigDecimal(m.group(4).replace(",", "")).setScale(2, RoundingMode.HALF_UP).movePointRight(2).longValueExact()
        }.getOrNull() ?: return null

        return ParserResult(
            isTransaction = true,
            amountPaise = amountPaise,
            currency = m.group(3).uppercase(),
            transactionType = TransactionType.DEBIT,
            paymentMethod = PaymentMethod.CARD,
            accountType = AccountType.CREDIT_CARD,
            bank = "HSBC",
            merchantName = m.group(2).trim().takeIf { it.isNotBlank() },
            accountLastFour = m.group(1),
            confidence = 0.95f
        )
    }
}
