package com.example.financesmstracker.gmail

import com.example.financesmstracker.parser.AccountType
import com.example.financesmstracker.parser.PaymentMethod
import com.example.financesmstracker.parser.TransactionType
import com.example.financesmstracker.util.TransactionReferenceExtractor
import java.math.BigDecimal
import java.math.RoundingMode

/**
 * Parses the transaction details that are already present in a Gmail notification.
 *
 * Gmail remains the authoritative clarification source. The notification parser
 * is deliberately scoped to the transaction line containing the amount so that
 * unrelated footer text such as "credit card", "card payment", or bill-payment
 * instructions cannot change the transaction's direction/account type.
 */
data class GmailNotificationTransaction(
    val amountPaise: Long,
    val currency: String = "INR",
    val transactionType: TransactionType,
    val paymentMethod: PaymentMethod,
    val accountType: AccountType,
    val bank: String?,
    val merchantName: String?,
    val payeeId: String?,
    val accountLastFour: String?,
    val refNumber: String?,
    val confidence: Float
)

object GmailNotificationParser {
    // Group 1 = currency marker, group 2 = amount. Foreign-currency spends
    // ("Spent USD 205.7") must be read as that currency, otherwise the first
    // INR figure in the alert (the available limit) is mistaken for the spend.
    private val amountRegex = Regex(
        """(?i)(INR|Rs\.?|₹|USD|EUR|GBP|SGD|AUD|CAD|AED)\s*([0-9][0-9,]*(?:\.\d{1,2})?)"""
    )
    private val balanceContextWords = listOf(
        "limit", "balance", "avl bal", "avbl", "available", "outstanding", "due"
    )

    /** First amount that is not an available limit / balance / due figure. */
    private fun findTransactionAmount(haystack: String): MatchResult? =
        amountRegex.findAll(haystack).firstOrNull { match ->
            val prefix = haystack
                .substring(maxOf(0, match.range.first - 35), match.range.first)
                .lowercase()
            balanceContextWords.none { prefix.contains(it) }
        }

    private fun currencyFor(marker: String): String =
        when (marker.uppercase().trimEnd('.')) {
            "INR", "RS", "₹" -> "INR"
            else -> marker.uppercase()
        }
    private val lastFourRegex = Regex(
        """(?i)(?:(?:account|a/c)\s*(?:ending|no\.?|number)?|(?:credit\s+)?card\s*(?:ending|no\.?|number)?)\s*[:#-]?\s*(?:x{2,}|\*{2,})?\s*(\d{4})"""
    )
    // A whole masked card number ("4035XXXXXXXX8001") names the card by its last digits, not its first.
    private val maskedCardRegex = Regex("""(?<!\d)\d{4}[\sXx*\-]{4,16}(\d{4})(?!\d)""")
    private val vpaRegex = Regex(
        """(?i)(?:towards|to)\s+(?:VPA\s+)?([A-Za-z0-9._-]+@[A-Za-z0-9._-]+)"""
    )
    private val parenthesizedNameRegex = Regex("""\(([^()]{2,80})\)""")

    // Card alerts such as "...used for a transaction of USD 4.00 at HUGGINGFACE on 21/10/26."
    private val cardMerchantRegex = Regex(
        """(?i)\b(?:transaction|purchase|spend|payment)\s+of\s+(?:INR|Rs\.?|₹|USD|EUR|GBP|SGD|AUD|CAD|AED)\s*[0-9][0-9,]*(?:\.\d{1,2})?\s+at\s+(.+?)(?=\s+on\b|[.,;]|$)"""
    )

    private val billPaidConfirmationRegex = Regex(
        """(?i)\bbill\b.{0,60}\bhas\s+(?:now\s+)?been\s+paid\b"""
    )

    private val explicitDebitRegex = Regex(
        """(?i)\b(?:was|has been|is|is being)?\s*debited\b|\b(?:spent|purchased|purchase|charged|paid|withdrawn)\b|\bused\s+for\s+(?:a\s+)?(?:transaction|purchase)\b"""
    )
    // IndusInd card alerts never say "debited" or "spent": "The transaction on your IndusInd Bank Credit Card
    // ending 3526 for INR 47,508.00 on 29-11-2026 02:50:44 pm at Cleartrip Private L is Approved."
    // An approved card transaction is a spend. "Approved" must be in the notification, and a declined or
    // failed one is never read as a spend.
    private val cardTransactionLineRegex = Regex(
        """(?i)\btransaction\s+on\s+your\s+.{0,40}?credit\s+card\s+ending\s+(?:in\s+)?\d{4}\s+for\s+(?:INR|Rs\.?|₹)\s*[0-9]"""
    )
    // A marketing campaign ("Shop for at least Rs.5000 each across 2 transactions with your SBI Credit Card
    // XX7345 during the offer period and get a Flipkart e-gift voucher") has a card, an amount and the word
    // "transactions", but no spend. Wording only campaigns use rejects it unless a spend is also stated.
    private val campaignRegex = Regex(
        """(?i)e-?vouchers?|e-?gift|gift\s+vouchers?|offer\s+period|during\s+the\s+offer|shop\s+for\s+at\s+least|validity\s*:\s*\d{1,2}\s*[a-z]{3}|(?:spend|shop)\s+(?:at\s+least\s+)?(?:rs\.?|inr|₹)\s*[0-9,]+\s+(?:each|across|and\s+get|to\s+get|or\s+more)"""
    )
    private val completedSpendRegex = Regex(
        """(?i)\b(?:was|were|has\s+been|have\s+been|is)\s+(?:debited|spent|charged|used\s+for)\b|\b(?:debited|spent)\s+(?:on|at|from|for)\b|\bwithdrawn\s+from\b|\btransaction\s+on\s+your\b"""
    )
    private val approvedRegex = Regex("""(?i)\bapproved\b""")
    private val notCompletedRegex = Regex("""(?i)declin|\bfail|unsuccess|reject|not\s+approved""")
    private val indusindMerchantRegex = Regex(
        """(?i)\bon\s+\d{1,2}[-/]\d{1,2}[-/]\d{2,4}(?:\s+\d{1,2}:\d{2}(?::\d{2})?\s*(?:am|pm)?)?\s+at\s+(.+?)(?=\s+is\s+approved\b|[.…]|$)"""
    )
    private val explicitCreditRegex = Regex(
        """(?i)\b(?:was|has been|is|is being)?\s*credited\b|\b(?:received|deposited)\b"""
    )

    /**
     * Keep classification scoped to the line that contains the first amount.
     * Gmail notifications frequently append unrelated card/bill information
     * after the transaction line.
     */
    private fun transactionLine(haystack: String, amountMatch: MatchResult): String {
        val start = amountMatch.range.first
        val lineStart = haystack.lastIndexOf('\n', start).let { if (it < 0) 0 else it + 1 }
        val lineEnd = haystack.indexOf('\n', start).let { if (it < 0) haystack.length else it }
        return haystack.substring(lineStart, lineEnd)
    }

    private fun hasAccountIdentity(line: String): Boolean = lastFourRegex.containsMatchIn(line)

    // Axis card alert email, one field per line, with no "spent"/"debited" wording at all:
    //   Transaction amount (INR): INR 87440 / Merchant name: AKBAR ONLIN / Axis Bank Credit Card No.: XX1175
    //   Date and time: ... / Available limit (INR): 1547.15 / Total credit limit (INR): 245000
    // A "Transaction alert" with a labelled transaction amount and a card number is a card spend. The labelled
    // amount is read, so the available or total limit is never mistaken for it.
    private val fieldAmountRegex = Regex(
        """(?i)\btransaction\s+amount\s*(?:\([^)\n]*\))?\s*:\s*(INR|Rs\.?|₹)?\s*([0-9][0-9,]*(?:\.\d{1,2})?)"""
    )
    private val fieldMerchantRegex = Regex("""(?i)\bmerchant\s+name\s*:\s*([^\n]+)""")
    private val fieldCardRegex = Regex(
        """(?i)\bcredit\s+card\s+(?:no\.?|number)\s*:?\s*(?:X+|\*+)?\s*(\d{4})\b"""
    )

    private fun parseFieldLayoutCardAlert(title: String?, haystack: String): GmailNotificationTransaction? {
        val amountText = fieldAmountRegex.find(haystack)?.groupValues?.get(2) ?: return null
        val card = fieldCardRegex.find(haystack)?.groupValues?.get(1) ?: return null
        if (notCompletedRegex.containsMatchIn(haystack)) return null
        val amountPaise = runCatching {
            BigDecimal(amountText.replace(",", "")).setScale(2, RoundingMode.HALF_UP)
                .movePointRight(2).longValueExact()
        }.getOrNull()?.takeIf { it > 0L } ?: return null
        val issuer = (title.orEmpty() + "\n" + haystack).lowercase()
        val bank = when {
            Regex("""\baxis\b""").containsMatchIn(issuer) -> "AXIS"
            Regex("""\bhdfc\b""").containsMatchIn(issuer) -> "HDFC"
            Regex("""\bicici\b""").containsMatchIn(issuer) -> "ICICI"
            Regex("""\bsbi\b""").containsMatchIn(issuer) -> "SBI"
            Regex("""\bindusind\b""").containsMatchIn(issuer) -> "INDUSIND"
            else -> null
        }
        val merchant = fieldMerchantRegex.find(haystack)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }
        val reference = TransactionReferenceExtractor.extract(haystack)
        var confidence = 0.88f
        if (bank != null) confidence += 0.06f
        if (reference != null) confidence += 0.04f
        return GmailNotificationTransaction(
            amountPaise = amountPaise,
            transactionType = TransactionType.DEBIT,
            paymentMethod = PaymentMethod.CARD,
            accountType = AccountType.CREDIT_CARD,
            bank = bank,
            merchantName = merchant,
            payeeId = null,
            accountLastFour = card,
            refNumber = reference,
            confidence = confidence.coerceAtMost(0.98f)
        )
    }

    fun parse(title: String?, text: String?, bigText: String?, subText: String?): GmailNotificationTransaction? {
        val haystack = listOfNotNull(title, text, bigText, subText)
            .joinToString("\n")
            .replace("\u00A0", " ")
            .trim()

        if (haystack.isBlank()) return null
        if (com.example.financesmstracker.parser.SenderTrustManager.isLoanAccountCredit(haystack)) return null
        parseFieldLayoutCardAlert(title, haystack)?.let { return it }
        if (campaignRegex.containsMatchIn(haystack) && !completedSpendRegex.containsMatchIn(haystack)) return null

        val amountMatch = findTransactionAmount(haystack) ?: return null
        val amountPaise = runCatching {
            BigDecimal(amountMatch.groupValues[2].replace(",", ""))
                .setScale(2, RoundingMode.HALF_UP)
                .movePointRight(2)
                .longValueExact()
        }.getOrNull() ?: return null

        val line = transactionLine(haystack, amountMatch)
        val lowerLine = line.lowercase()

        // "Your AXIS BANK Credit Card bill of Rs 5000 has now been paid" is a
        // payment app confirming a bill payment, not a spend on the card. The
        // bank debit and the card's own "payment received" message are the
        // evidence; reading this as a card debit raised spending by the amount.
        if (billPaidConfirmationRegex.containsMatchIn(lowerLine)) return null
        val issuerText = listOfNotNull(title, line).joinToString(" ").lowercase()

        // Direction is determined from the transaction line, never from the
        // entire notification. This prevents a bank-account credit from being
        // changed into a debit merely because the Gmail footer says "credit card".
        val approvedCardSpend = cardTransactionLineRegex.containsMatchIn(lowerLine) &&
            approvedRegex.containsMatchIn(haystack) &&
            !notCompletedRegex.containsMatchIn(haystack)
        val hasDebit = explicitDebitRegex.containsMatchIn(lowerLine) || approvedCardSpend
        val hasCredit = explicitCreditRegex.containsMatchIn(lowerLine)
        val direction = when {
            hasDebit && !hasCredit -> TransactionType.DEBIT
            hasCredit && !hasDebit -> TransactionType.CREDIT
            hasDebit && hasCredit -> {
                when {
                    Regex("""(?i)\bdebited\b""").containsMatchIn(lowerLine) -> TransactionType.DEBIT
                    Regex("""(?i)\bcredited\b""").containsMatchIn(lowerLine) -> TransactionType.CREDIT
                    else -> TransactionType.UNKNOWN
                }
            }
            else -> TransactionType.UNKNOWN
        }

        if (direction == TransactionType.UNKNOWN || amountPaise <= 0L) return null

        // Identify the issuer from the complete notification. Counterparty VPAs
        // can contain bank names (for example @axisb) and must not override the
        // issuer inferred from the notification itself.
        val bank = when {
            Regex("""\baxis(?:\s+bank)?\b""").containsMatchIn(issuerText) -> "AXIS"
            Regex("""\bhdfc(?:\s+bank)?\b""").containsMatchIn(issuerText) -> "HDFC"
            Regex("""\bicici(?:\s+bank)?\b""").containsMatchIn(issuerText) -> "ICICI"
            Regex("""\bsbi(?:\s+card|\s+bank)?\b""").containsMatchIn(issuerText) -> "SBI"
            Regex("""\bindusind(?:\s+bank)?\b""").containsMatchIn(issuerText) -> "INDUSIND"
            else -> null
        }

        // A bank or card alert always names the bank or the card digits. A
        // merchant's receipt ("your Airtel payment receipt ... received") has
        // neither, and is not a movement on any account of ours.
        if (bank == null && !hasAccountIdentity(line)) return null

        // Account/card identity must come from the transaction line too. A
        // footer can mention another card and should not become this transaction's
        // account number.
        val accountLastFour = maskedCardRegex.find(line)?.groupValues?.getOrNull(1)
            ?: lastFourRegex.find(line)?.groupValues?.getOrNull(1)
        // A notification may put the reference on the transaction line, title,
        // or a separate notification field. Search the whole payload after
        // preferring the transaction line so the stable RRN survives source
        // formatting differences.
        val reference = TransactionReferenceExtractor.extract(line)
            ?: TransactionReferenceExtractor.extract(haystack)
        val vpa = vpaRegex.find(line)?.groupValues?.getOrNull(1)

        val merchantName = if (vpa != null) {
            parenthesizedNameRegex.find(line)?.groupValues?.getOrNull(1)?.trim()
        } else {
            cardMerchantRegex.find(line)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }
                ?: indusindMerchantRegex.find(line)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }
        }

        val isCreditCard = Regex(
            """(?i)\bcredit\s+card\b|\bcard\s+(?:no\.?|number|ending)\b"""
        ).containsMatchIn(lowerLine)

        val accountType = if (isCreditCard) {
            AccountType.CREDIT_CARD
        } else {
            AccountType.BANK_ACCOUNT
        }
        // The card's own "payment received" notice names no payee: it is a card bill payment.
        val merchantOrBillPayment = merchantName
            ?: if (direction == TransactionType.CREDIT && isCreditCard &&
                Regex("""(?i)\bpayment\s+(?:received|of)\b""").containsMatchIn(lowerLine)
            ) "Credit Card Bill Payment" else null

        val paymentMethod = when {
            vpa != null || Regex("""(?i)\bUPI\b""").containsMatchIn(lowerLine) -> PaymentMethod.UPI
            isCreditCard -> PaymentMethod.CARD
            Regex("""(?i)\bNEFT\b""").containsMatchIn(lowerLine) -> PaymentMethod.NEFT
            Regex("""(?i)\bIMPS\b""").containsMatchIn(lowerLine) -> PaymentMethod.IMPS
            Regex("""(?i)\bRTGS\b""").containsMatchIn(lowerLine) -> PaymentMethod.RTGS
            else -> PaymentMethod.UNKNOWN
        }

        var confidence = 0.70f
        if (bank != null) confidence += 0.10f
        if (accountLastFour != null) confidence += 0.08f
        if (reference != null) confidence += 0.08f
        if (vpa != null) confidence += 0.04f

        return GmailNotificationTransaction(
            amountPaise = amountPaise,
            currency = currencyFor(amountMatch.groupValues[1]),
            transactionType = direction,
            paymentMethod = paymentMethod,
            accountType = accountType,
            bank = bank,
            merchantName = merchantOrBillPayment,
            payeeId = vpa,
            accountLastFour = accountLastFour,
            refNumber = reference,
            confidence = confidence.coerceAtMost(0.98f)
        )
    }
}
