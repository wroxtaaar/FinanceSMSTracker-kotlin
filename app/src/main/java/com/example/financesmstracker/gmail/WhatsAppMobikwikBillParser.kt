package com.example.financesmstracker.gmail

import java.math.BigDecimal
import java.math.RoundingMode

/**
 * MobiKwik sends card bills on WhatsApp as:
 *
 *   "Hi Abdul,
 *    Your AXIS BANK Credit Card bill for card ending XX1175 is now ready.
 *    Amount Due: ₹79003.31
 *    Due Date: 21 Dec 2026
 *    Pay via MobiKwik. Fast, secure and rewarding. Ignore if already paid."
 *
 * The bank can be spelled out ("STATE BANK OF INDIA") and the amount can have no decimals ("₹8191"). Pure text
 * rules, so they can be tested on the JVM. The result has the same shape as a CRED bill and goes the same way.
 */
object WhatsAppMobikwikBillParser {
    private val mobikwikChat = Regex("""(?i)^\W*MobiKwik\b""")

    /** The chat is MobiKwik's. A personal chat that merely mentions it never matches. */
    fun isMobikwikChat(title: String?): Boolean = title != null && mobikwikChat.containsMatchIn(title.trim())

    private val banks = listOf(
        "HDFC" to Regex("""(?i)\bHDFC\b"""),
        "AXIS" to Regex("""(?i)\bAxis\b"""),
        "ICICI" to Regex("""(?i)\bICICI\b"""),
        "SBI" to Regex("""(?i)\bSBI\b|\bState\s+Bank\s+of\s+India\b"""),
        "INDUSIND" to Regex("""(?i)\bIndusInd\b"""),
        "KOTAK" to Regex("""(?i)\bKotak\b""")
    )

    private val card = Regex(
        """(?i)\byour\s+(.{1,60}?)\s+credit\s+card\s+bill\s+for\s+card\s+ending\s+[*_~]*(?:X+|•+)?[\s-]*(\d{4})(?!\d)[*_~]*\s+is\s+now\s+ready\b"""
    )

    // The amount must be followed by "Due Date": a notification cut short ("₹7900…", "₹79003.3…") has no such
    // tail, so it is never read as a smaller amount. Decimals are optional because MobiKwik drops them (₹8191).
    private val amountDue = Regex(
        """(?i)\bamount\s+due\s*:?\s*[*_~]*\s*(?:₹|Rs\.?|INR)\s*([0-9][0-9,]*(?:\.\d{1,2})?)[*_~]*\s+due\s+date\b"""
    )

    private val months = listOf(
        "jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec"
    )
    private val dueDate = Regex(
        """(?i)\bdue\s+date\s*:?\s*[*_~]*\s*(\d{1,2})\s+(Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec)[a-z]*\.?\s*,?\s*(\d{4})"""
    )

    fun parse(message: String?): CredBillMessage? {
        val text = message?.replace(" ", " ")?.replace(Regex("\\s+"), " ")?.trim().orEmpty()
        if (text.isEmpty()) return null

        val cardMatch = card.find(text) ?: return null
        val bankText = cardMatch.groupValues[1]
        val bank = banks.firstOrNull { it.second.containsMatchIn(bankText) }?.first ?: return null
        val last4 = cardMatch.groupValues[2]

        val amountText = amountDue.find(text)?.groupValues?.get(1) ?: return null
        val amountPaise = runCatching {
            BigDecimal(amountText.replace(",", "")).setScale(2, RoundingMode.HALF_UP).movePointRight(2).longValueExact()
        }.getOrNull() ?: return null
        if (amountPaise <= 0L) return null

        val due = dueDate.find(text)?.let { m ->
            val day = m.groupValues[1].toInt()
            val month = months.indexOf(m.groupValues[2].lowercase()) + 1
            if (month in 1..12 && day in 1..31) "%s-%02d-%02d".format(m.groupValues[3], month, day) else null
        }
        return CredBillMessage(bank, last4, amountPaise, due, statement = false)
    }
}
