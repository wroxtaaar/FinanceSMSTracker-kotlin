package com.example.financesmstracker.parser

import com.example.financesmstracker.util.TransactionReferenceExtractor
import java.util.regex.Pattern

class AxisSmsParser : SmsParser {
    private val autoDebitNarration = Regex("""(?i)A/c\s+[Xx]+\d{4}\s+\d{2}-\d{2}-\d{2,4}\s+\d{2}:\d{2}:\d{2}\s+(\S+?)\s+(?:WhatsApp|Not\s+You|SMS\s+BLOCK)""")

    override fun parse(sender: String, messageBody: String): ParserResult? {
        if (!sender.contains("AXIS", ignoreCase = true)) {
            return null
        }

        if (SenderTrustManager.isNonTransactionalFinancialMessage(messageBody)) {
            return ParserResult(isTransaction = false)
        }

        val lowerBody = messageBody.lowercase()

        val currency = AmountParser.parseCurrency(messageBody)
        val amountPaise = AmountParser.parseAmountToPaise(messageBody) ?: 0L

        // "Debit INR 11100.00 Axis Bank A/c XX3370 ..." (an auto-debit such as the loan EMI) and "Credit INR ..." lead with
        // the word instead of saying "debited"; "Txn reversal of ... was successful" is a card credit.
        val leadsWithDebit = Regex("""^\s*debit\s+(?:inr|rs)""").containsMatchIn(lowerBody)
        val leadsWithCredit = Regex("""^\s*credit\s+(?:inr|rs)""").containsMatchIn(lowerBody)
        val isCredit = lowerBody.contains("credited") || lowerBody.contains("received") || lowerBody.contains("added") || lowerBody.contains("refund") ||
            lowerBody.contains("txn reversal") || Regex("""\btxn\s+of\b.{0,120}\bis\s+reversed\b""").containsMatchIn(lowerBody) || leadsWithCredit
        val isDebit = leadsWithDebit || lowerBody.contains("debited") || lowerBody.contains("deducted") || lowerBody.contains("spent") || lowerBody.contains("paid") || lowerBody.contains("charged") || lowerBody.contains("transferred") || lowerBody.contains("transfer")

        if (!isCredit && !isDebit) {
            return null
        }

        val transactionType = when {
            isCredit && !isDebit -> TransactionType.CREDIT
            isDebit -> TransactionType.DEBIT
            else -> TransactionType.UNKNOWN
        }

        val paymentMethod = when {
            lowerBody.contains("upi") || messageBody.contains("@") -> PaymentMethod.UPI
            lowerBody.contains("atm") || lowerBody.contains("wdl") -> PaymentMethod.ATM
            lowerBody.contains("neft") -> PaymentMethod.NEFT
            lowerBody.contains("imps") -> PaymentMethod.IMPS
            lowerBody.contains("rtgs") -> PaymentMethod.RTGS
            lowerBody.contains("card") || lowerBody.contains("pos") || lowerBody.contains("ecom") -> PaymentMethod.CARD
            else -> PaymentMethod.UNKNOWN
        }

        val accountType = when {
            lowerBody.contains("card") -> AccountType.CREDIT_CARD
            lowerBody.contains("a/c") || lowerBody.contains("account") || paymentMethod == PaymentMethod.UPI -> AccountType.BANK_ACCOUNT
            else -> AccountType.UNKNOWN
        }

        val accMatcher = Pattern.compile("(?:a/c|account|ac|card)\\s*(?:no\\.)?\\s*(?:[xX]+|XXXX|\\*+)?([0-9]{4})", Pattern.CASE_INSENSITIVE).matcher(messageBody)
        val accountLastFour = if (accMatcher.find()) accMatcher.group(1) else null

        val (parsedMerchant, payeeId) = MerchantParser.extractMerchantAndVpa(messageBody)
        // "Debit INR 11100.00 Axis Bank A/c XX3370 10-12-26 09:05:12 PPR009312668590_EMI_10-12- WhatsApp BAL to ...":
        // the narration is what follows the time, up to the boilerplate.
        val narration = if (leadsWithDebit) autoDebitNarration.find(messageBody)?.groupValues?.get(1)?.trim()?.trimEnd('-', '_')?.takeIf { it.isNotBlank() } else null
        val merchantName = narration ?: parsedMerchant

        // Reference/RRN is the stable identity. Accept every common Axis
        // representation and normalize it to the same value used by email and
        // notification sources.
        val refNumber = TransactionReferenceExtractor.extract(messageBody)

        return ParserResult(
            isTransaction = true,
            amountPaise = amountPaise,
            currency = currency,
            transactionType = transactionType,
            paymentMethod = paymentMethod,
            accountType = accountType,
            bank = "AXIS",
            merchantName = merchantName,
            payeeId = payeeId,
            accountLastFour = accountLastFour,
            refNumber = refNumber,
            confidence = 0.95f
        )
    }
}
