package com.example.financesmstracker.parser

import java.math.BigDecimal
import java.math.RoundingMode
import java.util.regex.Pattern

/**
 * IndusInd card spend alerts, e.g.
 * "INR 407.38 spent on IndusInd Card XX3526 on 18-09-2026 11:35:53 am at BOOK MY SHOW SMART G.
 *  Avl Lmt: INR 59,593.06. To dispute, call 18602677777/SMS BLOCK 3526 to 5676757"
 *
 * Only the spend layout is read here. IndusInd's payment confirmations are a separate message and are not
 * handled by this parser.
 */
class IndusIndSmsParser : SmsParser {
    private val spend = Pattern.compile(
        "(INR|Rs\\.?)\\s*([0-9][0-9,]*(?:\\.[0-9]{1,2})?)\\s+spent\\s+on\\s+IndusInd\\s+(?:Bank\\s+)?(?:Credit\\s+)?Card\\s+[Xx*]*\\s*([0-9]{4})\\s+on\\s+" +
            "[0-9]{1,2}[-/][0-9]{1,2}[-/][0-9]{2,4}(?:\\s+[0-9]{1,2}:[0-9]{2}(?::[0-9]{2})?\\s*(?:am|pm)?)?\\s+at\\s+(.+?)\\s*\\.\\s*(?:Avl|Avbl|Available|To\\s+dispute)\\b",
        Pattern.CASE_INSENSITIVE or Pattern.DOTALL
    )

    override fun parse(sender: String, messageBody: String): ParserResult? {
        val m = spend.matcher(messageBody)
        if (!m.find()) return null
        if (SenderTrustManager.isNonTransactionalFinancialMessage(messageBody)) return ParserResult(isTransaction = false)

        val amountPaise = runCatching {
            BigDecimal(m.group(2).replace(",", "")).setScale(2, RoundingMode.HALF_UP).movePointRight(2).longValueExact()
        }.getOrNull() ?: return null

        return ParserResult(
            isTransaction = true,
            amountPaise = amountPaise,
            currency = "INR",
            transactionType = TransactionType.DEBIT,
            paymentMethod = PaymentMethod.CARD,
            accountType = AccountType.CREDIT_CARD,
            bank = "INDUSIND",
            merchantName = m.group(4).trim().trimEnd('.', ',').takeIf { it.isNotBlank() },
            accountLastFour = m.group(3),
            confidence = 0.95f
        )
    }
}
