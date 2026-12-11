package com.example.financesmstracker.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MergeRulesTest {
    private fun e(bank: String? = null, last4: String? = null, ref: String? = null, merchant: String? = null) =
        MergeEvidence(bank, last4, ref, merchant)

    @Test
    fun unknownFactsNeverClash() {
        assertFalse(MergeRules.clash(e(), e("AXIS", "9206", "123456789012", "SAHIB")))
        assertFalse(MergeRules.clash(e("AXIS"), e()))
    }

    @Test
    fun differentKnownFactsClash() {
        assertTrue(MergeRules.bankClash(e(bank = "AXIS"), e(bank = "HDFC")))
        assertTrue(MergeRules.last4Clash(e(last4 = "9206"), e(last4 = "1175")))
        assertTrue(MergeRules.referenceClash(e(ref = "123456789012"), e(ref = "999999999999")))
        assertTrue(MergeRules.merchantClash(e(merchant = "Dr dilshad"), e(merchant = "Mr ISRAR")))
    }

    @Test
    fun sameFactsDoNotClashDespiteCaseAndBankSuffix() {
        assertFalse(MergeRules.bankClash(e(bank = "Axis Bank"), e(bank = "AXIS")))
        assertFalse(MergeRules.referenceClash(e(ref = "ABC123456789"), e(ref = "abc123456789")))
        assertFalse(MergeRules.clash(e("AXIS", "9206", merchant = "AKHILESH KU"), e("axis", "9206", merchant = "akhilesh kumar")))
    }
}
