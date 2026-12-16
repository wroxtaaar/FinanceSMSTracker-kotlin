package com.example.financesmstracker.parser

class SmsParserManager {
    private val parsers = listOf(
        HdfcSmsParser(),
        AxisSmsParser(),
        IciciSmsParser(),
        IndusIndSmsParser(),
        HsbcSmsParser(),
        SbiCardSmsParser(),
        BankAccountSmsParser(),
        GenericSmsParser()
    )

    fun parse(sender: String, rawMessageBody: String): ParserResult {
        // Some senders style their text with mathematical letters ("𝗌𝗉𝖾𝗇𝗍 𝗈𝗇"); fold them to plain letters first.
        val messageBody = java.text.Normalizer.normalize(rawMessageBody, java.text.Normalizer.Form.NFKC)
        // Hard rejection happens before bank-specific parsing. This is the key
        // safety boundary: a trusted bank sender must not override an OTP,
        // promotion, future/failed payment, or informational message.
        if (SenderTrustManager.isNonTransactionalFinancialMessage(messageBody)) {
            return ParserResult(isTransaction = false)
        }

        for (parser in parsers) {
            val result = parser.parse(sender, messageBody)
            if (result != null) {
                // A parser must never turn malformed text into a ledger transaction.
                // Amount extraction is mandatory for every canonical transaction.
                if (!result.isTransaction || result.amountPaise <= 0L) {
                    return ParserResult(isTransaction = false)
                }
                return result
            }
        }

        return ParserResult(isTransaction = false)
    }
}
