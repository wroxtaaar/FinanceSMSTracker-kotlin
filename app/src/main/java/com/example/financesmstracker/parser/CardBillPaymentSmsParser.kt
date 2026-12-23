package com.example.financesmstracker.parser

import java.math.BigDecimal
import java.math.RoundingMode

/**
 * Detects the destination-side confirmation that a credit-card bill payment
 * was actually applied to a card. This is intentionally stricter than normal
 * debit parsing: a bank-account debit alone is never treated as bill payment.
 */
data class CardBillPaymentSms(
    val amountPaise: Long,
    val cardBank: String,
    /** Null when the message names the issuer but not the card (resolved later if only one card fits). */
    val cardLastFour: String?,
    val paymentMethod: PaymentMethod,
    val reference: String?,
    val confidence: Float = 0.98f,
    /**
     * True for a card's later "was credited to your card" notice (HDFC "Online Payment of Rs.X vide Ref# … was credited to
     * your card ending 5304"): it usually settles a payment the card already confirmed once, so it is not a new credit.
     */
    val isSettlement: Boolean = false
)

object CardBillPaymentSmsParser {
    private val amountRegex = Regex(
        """(?i)(?:INR|Rs\.?|₹)\s*([0-9][0-9,]*(?:\.\d{1,2})?)"""
    )

    private val cardWithBankRegex = Regex(
        """(?i)\b(SBI|AXIS|HDFC|ICICI|INDUSIND|KOTAK)(?:\s+BANK)?\s+(?:CREDIT\s+CARD|CARD)\b[^.0-9₹]{0,40}?(?:NO\.?|NUMBER|ENDING(?:\s+(?:IN|WITH))?|XX+|X{2,}|\*{2,})?\s*[- ]?([0-9]{2,4})\b(?![-/]\d)"""
    )

    private val cardSuffixRegex = Regex(
        """(?i)\b(?:credit\s+card|card)\s+(?:no\.?|number|ending(?:\s+(?:in|with))?|ending)?\s*(?:XXXX|XXX|XX|X{2,}|\*{2,})?[- ]?([0-9]{4})\b"""
    )

    private val walletCardPayment = Regex("""(?is)\bpayment\s+of\b.{0,30}\breceived\s+for\s+your\b.{0,40}\bcard\s+ending""")

    private val settlementNotice = Regex("""(?is)\bpayment\s+of\b.{0,60}\bwas\s+credited\s+to\s+your\s+card\s+ending""")

    private val bankRegexes = listOf(
        "HDFC" to Regex("""(?i)\bHDFC(?:\s*Bank)?\b"""),
        "AXIS" to Regex("""(?i)\bAxis(?:\s+Bank)?\b"""),
        "ICICI" to Regex("""(?i)\bICICI(?:\s+Bank)?\b"""),
        "SBI" to Regex("""(?i)\bSBI(?:\s+Card|\s+Bank)?\b"""),
        "INDUSIND" to Regex("""(?i)\bIndusInd(?:\s+Bank)?\b"""),
        "KOTAK" to Regex("""(?i)\bKotak(?:\s+Bank)?\b""")
    )

    private val referenceRegex = Regex(
        """(?i)\b(?:ref(?:erence)?|txn(?:action)?\s+ref(?:erence)?|transaction\s+id)\s*(?:no\.?|number|:|#)\s*([A-Za-z0-9-]{6,})\b"""
    )

    fun parse(sender: String?, messageBody: String): CardBillPaymentSms? {
        if (messageBody.isBlank()) return null

        val text = messageBody.replace("\u00A0", " ").trim()
        val lower = text.lowercase()
        val mentionsCard = Regex("""\bcredit\s+card\b""").containsMatchIn(lower) ||
            Regex("""\bsbi\s+card\b""").containsMatchIn(lower) ||
            walletCardPayment.containsMatchIn(lower) ||
            settlementNotice.containsMatchIn(lower)
        if (!mentionsCard) return null
        if (lower.contains("cashback")) return null // a reward credit, handled by CashbackSmsParser

        val destinationPaymentSignal =
            Regex("""(?is)(?:credited\s+to|payment\s+(?:received|processed|successful|completed|credited)|received\s+(?:your\s+)?payment|received\s+(?:towards|for|on)|paid\s+(?:towards|for|on|to)).{0,120}\bcredit\s+card\b""").containsMatchIn(lower) ||
            Regex("""(?is)\bcredit\s+card\b.{0,100}(?:payment\s+(?:received|processed|successful|completed)|has\s+been\s+(?:processed|credited)|credited\s+to)""").containsMatchIn(lower)

        // Other issuers' wordings: ICICI "Payment of INR 5000 for your … Credit Card Account XX1012 has been received through Visa
        // Money Transfer", SBI "received payment … credited to your SBI Card no xxxx65", IndusInd "thank you for your payment of
        // INR … towards your … Credit Card", MobiKwik "Payment of Rs.100 received for your AXIS BANK LTD. card ending with …".
        val otherWording =
            Regex("""(?is)\bpayment\s+of\b.{0,80}\bcredit\s+card\b.{0,60}\bhas\s+been\s+received\b""").containsMatchIn(lower) ||
            Regex("""(?is)\breceived\s+payment\b.{0,160}\bcredited\s+to\s+your\s+sbi\s+card\b""").containsMatchIn(lower) ||
            Regex("""(?is)\bthank\s+you\s+for\s+your\s+payment\b.{0,80}\bcredit\s+card\b""").containsMatchIn(lower) ||
            walletCardPayment.containsMatchIn(lower) ||
            settlementNotice.containsMatchIn(lower)

        if (!destinationPaymentSignal && !otherWording) return null

        val amountMatch = amountRegex.find(text) ?: return null
        val amountPaise = runCatching {
            BigDecimal(amountMatch.groupValues[1].replace(",", ""))
                .setScale(2, RoundingMode.HALF_UP)
                .movePointRight(2)
                .longValueExact()
        }.getOrNull() ?: return null
        if (amountPaise <= 0L) return null

        val bankAndCard = cardWithBankRegex.find(text)
        val lastFour = bankAndCard?.groupValues?.getOrNull(2)
            ?: cardSuffixRegex.find(text)?.groupValues?.getOrNull(1)

        val bank = bankAndCard?.groupValues?.getOrNull(1)?.let(::normalizePaymentBank)
            ?: bankRegexes.firstOrNull { it.second.containsMatchIn(text) }?.first
            ?: return null

        val method = when {
            Regex("""(?i)\bUPI\b""").containsMatchIn(text) -> PaymentMethod.UPI
            Regex("""(?i)\bBBPS\b""").containsMatchIn(text) -> PaymentMethod.BANK_TRANSFER
            Regex("""(?i)\bNEFT\b""").containsMatchIn(text) -> PaymentMethod.NEFT
            Regex("""(?i)\bIMPS\b""").containsMatchIn(text) -> PaymentMethod.IMPS
            Regex("""(?i)\bRTGS\b""").containsMatchIn(text) -> PaymentMethod.RTGS
            else -> PaymentMethod.UNKNOWN
        }

        return CardBillPaymentSms(
            amountPaise = amountPaise,
            cardBank = bank,
            cardLastFour = lastFour,
            paymentMethod = method,
            reference = referenceRegex.find(text)?.groupValues?.getOrNull(1),
            isSettlement = settlementNotice.containsMatchIn(lower)
        )
    }

    private fun normalizePaymentBank(raw: String): String? {
        return when (raw.trim().lowercase()) {
            "sbi" -> "SBI"
            "axis" -> "AXIS"
            "hdfc" -> "HDFC"
            "icici" -> "ICICI"
            "indusind" -> "INDUSIND"
            "kotak" -> "KOTAK"
            else -> null
        }
    }
}
