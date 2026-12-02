package com.example.financesmstracker.gmail

import java.math.BigDecimal
import java.math.RoundingMode

/** A card bill read from a CRED WhatsApp message. [dueDate] is ISO ("2026-12-16") when the message gives one. */
data class CredBillMessage(
    val bank: String,
    val accountLastFour: String,
    val amountPaise: Long,
    val dueDate: String?,
    val statement: Boolean
)

/**
 * CRED sends two kinds of bill messages on WhatsApp:
 *
 *   "New smart statement for your HDFC Bank XXXX-5304 is here! ... Bill amount: ₹5,238.00 Due date: October 22, 2026"
 *   "Payment for your ICICI Bank card XXXX-1012 is due on December 16, 2026. Bill amount: ₹1,854.00 ..."
 *
 * Pure text rules, so they can be tested on the JVM. Only a message that names a bank, the card's last four
 * digits and a complete "Bill amount" is read; anything else from CRED (offers, rewards, receipts) is ignored.
 */
object WhatsAppCredBillParser {
    private val credChat = Regex("""(?i)^\W*CRED\b""")

    /** The chat is CRED's: "CRED" (a verified business may add marks around it). A personal chat never matches. */
    fun isCredChat(title: String?): Boolean = title != null && credChat.containsMatchIn(title.trim())

    private val banks = listOf(
        "HDFC" to Regex("""(?i)\bHDFC\b"""),
        "AXIS" to Regex("""(?i)\bAxis\b"""),
        "ICICI" to Regex("""(?i)\bICICI\b"""),
        "SBI" to Regex("""(?i)\bSBI\b"""),
        "INDUSIND" to Regex("""(?i)\bIndusInd\b"""),
        "KOTAK" to Regex("""(?i)\bKotak\b""")
    )

    private val lastFour = Regex("""(?i)(?:X{2,}|\*{2,}|•{2,})[\s-]*(\d{4})(?!\d)""")

    // Two decimals are required on purpose: a notification cut short ("₹5,2…", "₹5,238.0…") must never be
    // read as a smaller amount.
    private val billAmount = Regex(
        """(?i)\bbill\s+amount\s*:?\s*[*_~]*\s*(?:₹|Rs\.?|INR)\s*([0-9][0-9,]*\.\d{2})(?!\d)"""
    )

    private val billSignal = Regex("""(?i)smart\s+statement|statement\s+is\s+here|\bis\s+due\s+on\b|\bdue\s+date\b""")
    private val statementSignal = Regex("""(?i)smart\s+statement|statement\s+is\s+here""")

    private val months = listOf(
        "jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec"
    )
    private val dueDate = Regex(
        """(?i)\bdue\s+(?:date\s*:?|on)\s*[*_~]*\s*(Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec)[a-z]*\.?\s+(\d{1,2})\s*,?\s*(\d{4})"""
    )

    fun parse(message: String?): CredBillMessage? {
        val text = message?.replace(" ", " ")?.replace(Regex("\\s+"), " ")?.trim().orEmpty()
        if (text.isEmpty() || !billSignal.containsMatchIn(text)) return null

        val amountText = billAmount.find(text)?.groupValues?.get(1) ?: return null
        val amountPaise = runCatching {
            BigDecimal(amountText.replace(",", "")).setScale(2, RoundingMode.HALF_UP).movePointRight(2).longValueExact()
        }.getOrNull() ?: return null
        if (amountPaise < 0L) return null

        val bank = banks.firstOrNull { it.second.containsMatchIn(text) }?.first ?: return null
        val last4 = lastFour.find(text)?.groupValues?.get(1) ?: return null

        val due = dueDate.find(text)?.let { m ->
            val month = months.indexOf(m.groupValues[1].lowercase()) + 1
            val day = m.groupValues[2].toInt()
            if (month in 1..12 && day in 1..31) "%s-%02d-%02d".format(m.groupValues[3], month, day) else null
        }
        return CredBillMessage(bank, last4, amountPaise, due, statementSignal.containsMatchIn(text))
    }
}
