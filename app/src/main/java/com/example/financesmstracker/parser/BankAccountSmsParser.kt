package com.example.financesmstracker.parser

import com.example.financesmstracker.util.TransactionReferenceExtractor
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.regex.Pattern

/**
 * Savings/current-account alerts of the banks that are not covered by a bank-specific parser, e.g.
 *  ICICI    "ICICI Bank Acct XX051 debited for Rs 180.00 on 10-Nov-25; HOTEL SARADHAS credited. UPI:531517664120. …"
 *           "ICICI Bank Account XX227 credited:Rs. 104.00 on 19-May-26. Info ACH*VARUNBEVERAGES LIMI*778. Available Balance is …"
 *  IndusInd "A/c *XX1234 debited by Rs 1234.00 towards xxxx.yyyy@icici. RRN: 510048508040. Not You? …"
 *           "Your IndusInd Account 20XXXXX1234 has been debited for INR 6440 towards IMPS/12345678901. …"
 *  SBI      "Rs.500 debited from A/c X1234 on 13Sep25. Avl Bal Rs.1000."
 *           "Your a/c no. XXXXXXXX1234 is credited by Rs.2500.50 on 12-11-26 by a/c linked to mobile …(IMPS Ref no …)"
 *  HSBC     "HSBC: A/c 074-260***-006 is credited with INR 5000.00 on 27NOV … as NEFT from …"
 *           "HSBC: INR 1000.50 is paid from account XXXXXX4567 to ELECTRICITY BOARD on 20APR with ref …"
 *  HDFC     "Payment Successful! Rs. 12345.67 from A/c ****4321 to ACMEPAYMENTS via HDFC Bank NetBanking."
 *
 * The wordings were collected from other people's open-source test fixtures; the patterns here are our own. A message is
 * only accepted when the bank is known (sender or text), an account is named, and an amount sits right beside a
 * debit or credit verb, so balance lines, deposits' interest notices and outward-transfer receipts are left alone.
 */
class BankAccountSmsParser : SmsParser {
    private val amt = "(?:Rs\\.?|INR|\\u20B9)\\s*([0-9][0-9,]*(?:\\.[0-9]{1,2})?)"
    private val debit = Pattern.compile(
        "\\bdebited\\b[\\s:;]*(?:for|by|with)?[\\s:;]*$amt|$amt\\s+(?:has\\s+been\\s+|is\\s+|was\\s+)?debited\\b|" +
            "$amt\\s+is\\s+paid\\s+from\\b|\\bPayment\\s+Successful!?\\s*$amt\\s+from\\b",
        Pattern.CASE_INSENSITIVE
    )
    private val credit = Pattern.compile(
        "\\bcredited\\b[\\s:;]*(?:for|by|with)?[\\s:;]*$amt|$amt\\s+(?:has\\s+been\\s+|is\\s+|was\\s+)?credited\\b|" +
            "$amt\\s+deposited\\b|\\bdeposited\\s+(?:of\\s+)?$amt",
        Pattern.CASE_INSENSITIVE
    )
    private val account = Pattern.compile(
        "(?:A/c|Acct?|Account)\\s*(?:no\\.?)?\\s*[:\\-]?\\s*([*Xx0-9\\-]{3,})",
        Pattern.CASE_INSENSITIVE
    )
    private val outwardReceipt = Pattern.compile("\\bbeneficiary\\b|\\bretention\\b", Pattern.CASE_INSENSITIVE)

    private val payeeCredited = Pattern.compile(";\\s*(.+?)\\s+credited\\b", Pattern.CASE_INSENSITIVE)
    private val info = Pattern.compile("\\bInfo\\s*[:\\-]?\\s*(.+?)\\s*\\.\\s*(?:Avl|Avb|Available|To\\s+dispute)", Pattern.CASE_INSENSITIVE or Pattern.DOTALL)
    private val towards = Pattern.compile("\\btowards\\s+(.+?)(?:\\.\\s|\\.$|\\s+RRN\\b|\\s+for\\s+AutoPay\\b)", Pattern.CASE_INSENSITIVE)
    private val toPayee = Pattern.compile("\\bto\\s+([A-Za-z0-9][A-Za-z0-9 &.\\-]*?)\\s+(?:on|via|with)\\b", Pattern.CASE_INSENSITIVE)
    private val atPlace = Pattern.compile("\\bat\\s+(.+?)\\s*(?:\\bRef\\b|\\.\\s|\\.$)", Pattern.CASE_INSENSITIVE)
    private val dateTail = Pattern.compile(
        "\\bon\\s+[0-9]{1,2}[- ]?[A-Za-z]{3}[- ]?[0-9]{2,4}\\s+([A-Za-z*][A-Za-z0-9* ]+?)\\s*\\.\\s*(?:Avl|Avb|Available)",
        Pattern.CASE_INSENSITIVE
    )
    private val fromVpa = Pattern.compile("\\bfrom\\s+([A-Za-z0-9._\\-]+@[A-Za-z0-9.\\-]+)", Pattern.CASE_INSENSITIVE)

    override fun parse(sender: String, messageBody: String): ParserResult? {
        val bank = bankOf(sender, messageBody) ?: return null
        if (outwardReceipt.matcher(messageBody).find()) return null

        val d = debit.matcher(messageBody)
        val c = credit.matcher(messageBody)
        val hasDebit = d.find()
        val hasCredit = c.find()
        if (!hasDebit && !hasCredit) return null
        val isDebit = hasDebit && (!hasCredit || d.start() < c.start())
        val amountText = (if (isDebit) d else c).let { m -> (1..m.groupCount()).mapNotNull { m.group(it) }.firstOrNull() } ?: return null
        val amountPaise = runCatching {
            BigDecimal(amountText.replace(",", "")).setScale(2, RoundingMode.HALF_UP).movePointRight(2).longValueExact()
        }.getOrNull() ?: return null

        val acc = account.matcher(messageBody)
        if (!acc.find()) return null
        val token = acc.group(1)
        val trailingDigits = Regex("[0-9]+$").find(token)?.value.orEmpty()
        val last4 = trailingDigits.takeIf { it.length >= 4 }?.takeLast(4)

        val lower = messageBody.lowercase()
        val method = when {
            lower.contains("upi") || messageBody.contains("@") -> PaymentMethod.UPI
            lower.contains("imps") -> PaymentMethod.IMPS
            lower.contains("neft") -> PaymentMethod.NEFT
            lower.contains("rtgs") -> PaymentMethod.RTGS
            lower.contains("atm") || lower.contains("wdl") -> PaymentMethod.ATM
            lower.contains("debit card") -> PaymentMethod.CARD
            else -> PaymentMethod.BANK_TRANSFER
        }

        val merchant = merchantOf(messageBody, isDebit)

        return ParserResult(
            isTransaction = true,
            amountPaise = amountPaise,
            currency = "INR",
            transactionType = if (isDebit) TransactionType.DEBIT else TransactionType.CREDIT,
            paymentMethod = method,
            accountType = AccountType.BANK_ACCOUNT,
            bank = bank,
            merchantName = merchant?.takeIf { !it.contains('@') },
            payeeId = merchant?.takeIf { it.contains('@') },
            accountLastFour = last4,
            refNumber = TransactionReferenceExtractor.extract(messageBody),
            confidence = if (last4 != null) 0.93f else 0.91f
        )
    }

    private fun merchantOf(body: String, isDebit: Boolean): String? {
        fun clean(s: String?): String? = s?.trim()?.trimEnd('.', ',', ';')?.trim()
            ?.takeIf { it.length in 2..60 && !it.equals("your account", true) }
        if (isDebit) {
            clean(payeeCredited.matcher(body).let { if (it.find()) it.group(1) else null })?.let { return it }
        } else {
            clean(fromVpa.matcher(body).let { if (it.find()) it.group(1) else null })?.let { return it }
        }
        clean(towards.matcher(body).let { if (it.find()) it.group(1) else null })?.let { return it }
        clean(info.matcher(body).let { if (it.find()) it.group(1) else null })?.let { return it }
        clean(toPayee.matcher(body).let { if (it.find()) it.group(1) else null })?.let { return it }
        clean(atPlace.matcher(body).let { if (it.find()) it.group(1) else null })?.let { return it }
        clean(dateTail.matcher(body).let { if (it.find()) it.group(1) else null })?.let { return it }
        return MerchantParser.extractMerchantAndVpa(body).second
    }

    private fun bankOf(sender: String, body: String): String? {
        val s = sender.uppercase()
        val b = body.uppercase()
        return when {
            "ICICI" in s || "ICICI BANK" in b -> "ICICI"
            "INDUS" in s || "INDUSIND" in b -> "INDUSIND"
            "HSBC" in s || b.startsWith("HSBC") -> "HSBC"
            "HDFC" in s || "HDFC BANK" in b -> "HDFC"
            Regex("SBI(?:INB|PSG|UPI|BNK)?\\b").containsMatchIn(s.substringAfter('-').substringBeforeLast('-')) || "-SBI" in b || "SBI" in s && "CARD" !in s -> "SBI"
            else -> null
        }
    }
}
