package com.example.financesmstracker.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MerchantRulesTest {
    @Test
    fun unknownMerchantsAreCompatibleButDoNotAgree() {
        assertTrue(TransactionDuplicateRules.merchantsCompatible(null, "SAHIB"))
        assertTrue(TransactionDuplicateRules.merchantsCompatible("-", "SAHIB"))
        assertFalse(TransactionDuplicateRules.merchantsAgree(null, "SAHIB"))
    }

    @Test
    fun differentNamedMerchantsNeitherAgreeNorAreCompatible() {
        assertFalse(TransactionDuplicateRules.merchantsCompatible("Dr dilshad", "Mr ISRAR"))
        assertFalse(TransactionDuplicateRules.merchantsAgree("Dr dilshad", "FOZIYA RIZV"))
    }

    @Test
    fun truncatedAndRecasedNamesAgree() {
        assertTrue(TransactionDuplicateRules.merchantsAgree("AKHILESH KU", "akhilesh kumar"))
    }

    @Test
    fun paddedAndUnpaddedSpellingsOfOneNameAreTheSameShop() {
        assertTrue(TransactionDuplicateRules.merchantsCompatible("Mr  ISRAR", "Mr ISRAR"))
        assertTrue(TransactionDuplicateRules.merchantsAgree("Mr  ISRAR", "MR ISRAR"))
    }
}
