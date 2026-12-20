package com.example.financesmstracker

import com.example.financesmstracker.util.IndianMoney
import java.util.Locale

internal fun displayAccountName(rawName: String): String {
    val withoutDigits = rawName.replace(Regex("""\s*\.{3}\s*\d{4}\s*$"""), "").trim()
    return withoutDigits.replace(
        Regex("""\b(icici|sbi|hdfc)\b""", RegexOption.IGNORE_CASE)
    ) { it.value.uppercase() }
}

/** Plain "1234.50" for text inputs (no grouping, so it can be edited and parsed back). */
internal fun formatDecimalMinor(minor: Long): String =
    String.format(Locale.US, "%.2f", minor / 100.0)

/** Display amount in Indian grouping: ₹1,52,922.05. */
internal fun formatMinor(minor: Long): String = IndianMoney.format(minor)

/** The card's own name instead of "<Bank> Credit Card": "Axis ACE 1175". Null for a card with no name set here. */
internal fun cardProductName(accountType: String, last4: String?): String? {
    if (!accountType.equals("CREDIT_CARD", ignoreCase = true) || last4 == null) return null
    val name = when (last4) {
        "1175" -> "Axis Ace"
        "9206" -> "Axis Airtel"
        "3526" -> "IndusInd Signature Legend"
        "0065" -> "SBI Octane"
        "7345" -> "SBI Simply Save"
        "5304" -> "HDFC Millennia"
        "8001" -> "ICICI Platinum"
        "0005" -> "ICICI Coral"
        "1012" -> "ICICI Amazon Pay"
        "5145" -> "HSBC Visa Platinum"
        else -> return null
    }
    return "$name - $last4"
}

/** "₹47,508" when the paise are zero, "₹47,508.50" otherwise, to save room in tight lines. */
internal fun formatMinorShort(minor: Long): String {
    val full = IndianMoney.format(minor)
    return if (minor % 100L == 0L) full.removeSuffix(".00") else full
}
