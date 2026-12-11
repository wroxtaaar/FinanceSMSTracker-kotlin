package com.example.financesmstracker.data

import com.example.financesmstracker.util.TransactionReferenceNormalizer

/**
 * What one source knows about a payment, in the shape every merge decision compares. Phone rows, server (Oracle)
 * rows and notification fragments all map onto this, so there is one place that says when two of them clash.
 */
data class MergeEvidence(
    val bank: String?,
    val last4: String?,
    val reference: String?,
    val merchant: String?
)

/**
 * The identity checks every merge path shares: bank, account last four, reference and merchant. Each check only
 * counts when BOTH sides know the fact: an unknown never clashes. Callers keep their own rules for direction,
 * time windows and scoring; they must not re-implement these four.
 */
object MergeRules {
    fun bankClash(a: MergeEvidence, b: MergeEvidence): Boolean {
        val first = TransactionDuplicateRules.normalizedBank(a.bank)
        val second = TransactionDuplicateRules.normalizedBank(b.bank)
        return first != null && second != null && first != second
    }

    fun last4Clash(a: MergeEvidence, b: MergeEvidence): Boolean {
        val first = a.last4?.trim().orEmpty()
        val second = b.last4?.trim().orEmpty()
        return first.isNotEmpty() && second.isNotEmpty() && first != second
    }

    fun referenceClash(a: MergeEvidence, b: MergeEvidence): Boolean {
        val first = TransactionReferenceNormalizer.normalize(a.reference)?.lowercase()
        val second = TransactionReferenceNormalizer.normalize(b.reference)?.lowercase()
        return first != null && second != null && first != second
    }

    fun merchantClash(a: MergeEvidence, b: MergeEvidence): Boolean =
        !TransactionDuplicateRules.merchantsCompatible(a.merchant, b.merchant)

    /** True when any known fact says these are two different payments. */
    fun clash(a: MergeEvidence, b: MergeEvidence): Boolean =
        bankClash(a, b) || last4Clash(a, b) || referenceClash(a, b) || merchantClash(a, b)
}
