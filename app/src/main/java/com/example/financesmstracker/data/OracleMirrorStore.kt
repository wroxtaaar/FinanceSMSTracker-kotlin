package com.example.financesmstracker.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import com.example.financesmstracker.parser.PaymentMethod
import com.example.financesmstracker.integration.OracleTransaction
import com.example.financesmstracker.util.TransactionReferenceNormalizer

internal class OracleMirrorStore(
    private val dbHelper: FinanceDatabaseHelper,
    private val context: Context,
    private val queries: TransactionQueries
) {

    /**
     * Bring back server history that the phone no longer has (for example
     * after a reinstall). Rows already on the phone are never touched:
     * a server row is skipped when a local row already maps to its id, when
     * it is a Gmail row (the normal pull handles those), or when an equal
     * amount/direction/bank event within two minutes is already here.
     * Restored rows carry the "oracle:gmail:<id>" marker so deleting or
     * correcting them reaches the right server row. Nothing is sent back.
     */
    fun restoreMissingFromOracle(
        remote: List<OracleTransaction>,
        scheme: com.example.financesmstracker.integration.OracleIds.Scheme,
        isCleared: (OracleTransaction) -> Boolean
    ): Int {
        val db = dbHelper.writableDatabase
        val local = queries.getAllTransactions()
        val represented = local
            .map { com.example.financesmstracker.integration.FinanceSyncBridge.oracleVoidId(it.id, it.smsHash, scheme) }
            .toHashSet()
        var restored = 0

        remote.forEach { r ->
            if (r.id.startsWith("gmail:") || r.id in represented || isCleared(r)) return@forEach

            val sameEventPresent = local.any { l ->
                l.amountPaise == r.amountMinor &&
                    l.transactionType.name.equals(r.transactionType, ignoreCase = true) &&
                    kotlin.math.abs(l.timestamp - r.timestamp) <= 120_000L &&
                    (normalizedBank(l.bank) == null || normalizedBank(r.bank) == null ||
                        normalizedBank(l.bank) == normalizedBank(r.bank)) &&
                    (l.accountLastFour.isNullOrBlank() || r.accountLast4.isNullOrBlank() ||
                        l.accountLastFour == r.accountLast4)
            }
            if (sameEventPresent) return@forEach

            val values = ContentValues().apply {
                put(FinanceDatabaseHelper.COLUMN_AMOUNT_PAISE, r.amountMinor)
                put(FinanceDatabaseHelper.COLUMN_CURRENCY, r.currency)
                put(FinanceDatabaseHelper.COLUMN_TRANSACTION_TYPE, r.transactionType)
                put(FinanceDatabaseHelper.COLUMN_PAYMENT_METHOD, r.paymentMethod)
                put(FinanceDatabaseHelper.COLUMN_ACCOUNT_TYPE, r.accountType)
                put(FinanceDatabaseHelper.COLUMN_BANK, r.bank)
                put(FinanceDatabaseHelper.COLUMN_MERCHANT_NAME, r.merchantOrPayee)
                put(FinanceDatabaseHelper.COLUMN_ACCOUNT_LAST_FOUR, r.accountLast4)
                put(FinanceDatabaseHelper.COLUMN_REF_NUMBER, r.reference)
                put(FinanceDatabaseHelper.COLUMN_TIMESTAMP, r.timestamp)
                put(FinanceDatabaseHelper.COLUMN_SMS_HASH, "oracle:gmail:" + r.id)
                put(FinanceDatabaseHelper.COLUMN_CATEGORY, r.category)
                put(FinanceDatabaseHelper.COLUMN_PARSER_CONFIDENCE, r.confidence)
            }
            val rowId = db.insertWithOnConflict(
                FinanceDatabaseHelper.TABLE_TRANSACTIONS, null, values, SQLiteDatabase.CONFLICT_IGNORE
            )
            if (rowId != -1L) restored++
        }
        return restored
    }

    /**
     * One-time repair for rows that an older look-alike merge gave another
     * row's time. A local row is corrected only when the server holds the very
     * same row (same id, amount, direction, compatible merchant) at a time
     * more than ten minutes away; then the server's time wins. Nothing is
     * sent back to the server.
     */
    fun repairWrongTimesFromOracle(
        remote: List<OracleTransaction>,
        scheme: com.example.financesmstracker.integration.OracleIds.Scheme
    ): Int {
        val db = dbHelper.writableDatabase
        val byId = remote.associateBy { it.id }
        var fixed = 0
        queries.getAllTransactions().forEach { l ->
            if (l.smsHash.startsWith("oracle:gmail:")) return@forEach
            val r = byId[scheme.transactionId(l.id)] ?: return@forEach
            if (r.amountMinor != l.amountPaise) return@forEach
            if (!l.transactionType.name.equals(r.transactionType, ignoreCase = true)) return@forEach
            if (!TransactionDuplicateRules.merchantsCompatible(l.merchantName, r.merchantOrPayee)) return@forEach
            if (kotlin.math.abs(l.timestamp - r.timestamp) <= 600_000L) return@forEach
            val values = ContentValues().apply { put(FinanceDatabaseHelper.COLUMN_TIMESTAMP, r.timestamp) }
            fixed += db.update(
                FinanceDatabaseHelper.TABLE_TRANSACTIONS, values,
                "${FinanceDatabaseHelper.COLUMN_ID} = ?", arrayOf(l.id.toString())
            )
        }
        return fixed
    }

    /**
     * Card credits the phone filed under the wrong last four (a card number's first digits) or with no payee:
     * when the server holds the same row (same id, amount, direction) with a different last four or a payee,
     * the server's values win. Nothing is sent back.
     */
    fun repairCardDetailsFromOracle(
        remote: List<OracleTransaction>,
        scheme: com.example.financesmstracker.integration.OracleIds.Scheme
    ): Int {
        val db = dbHelper.writableDatabase
        val byId = remote.associateBy { it.id }
        var fixed = 0
        queries.getAllTransactions().forEach { l ->
            val isCard = l.accountType == com.example.financesmstracker.parser.AccountType.CREDIT_CARD
            if (!isCard && !l.merchantName.isNullOrBlank()) return@forEach // other accounts: only a missing payee is filled
            val r = byId[l.smsHash.removePrefix("oracle:gmail:").takeIf { l.smsHash.startsWith("oracle:gmail:") }]
                ?: byId[scheme.transactionId(l.id)] ?: return@forEach
            if (r.amountMinor != l.amountPaise) return@forEach
            if (!l.transactionType.name.equals(r.transactionType, ignoreCase = true)) return@forEach
            val values = ContentValues()
            val last4 = r.accountLast4
            if (isCard && !last4.isNullOrBlank() && last4 != l.accountLastFour) {
                values.put(FinanceDatabaseHelper.COLUMN_ACCOUNT_LAST_FOUR, last4)
            }
            val payee = r.merchantOrPayee
            if (l.merchantName.isNullOrBlank() && !payee.isNullOrBlank()) {
                values.put(FinanceDatabaseHelper.COLUMN_MERCHANT_NAME, payee)
            }
            if (values.size() == 0) return@forEach
            fixed += db.update(
                FinanceDatabaseHelper.TABLE_TRANSACTIONS, values,
                "${FinanceDatabaseHelper.COLUMN_ID} = ?", arrayOf(l.id.toString())
            )
        }
        return fixed
    }

    /**
     * Upserts a transaction received from the durable Oracle Gmail ledger into the phone's list. The remote Gmail
     * id is stored in the unique sms_hash column with an explicit prefix, so this needs no destructive migration
     * and stays idempotent.
     */
    fun upsertOracleGmailTransaction(transaction: OracleTransaction): Long =
        GmailRowUpsert(dbHelper.writableDatabase, context, transaction).run()
}

/** A local transaction row considered as the counterpart of a Gmail ledger row. */
private data class LocalCandidate(
    val id: Long,
    val amountPaise: Long,
    val transactionType: String,
    val merchant: String?,
    val bank: String?,
    val last4: String?,
    val reference: String?,
    val payeeId: String?,
    val paymentMethod: String?,
    val accountType: String?,
    val confidence: Float,
    val timestamp: Long,
    val smsHash: String?,
    val isNotification: Boolean
)

private val CANDIDATE_COLUMNS = arrayOf(
    FinanceDatabaseHelper.COLUMN_ID,
    FinanceDatabaseHelper.COLUMN_AMOUNT_PAISE,
    FinanceDatabaseHelper.COLUMN_TRANSACTION_TYPE,
    FinanceDatabaseHelper.COLUMN_MERCHANT_NAME,
    FinanceDatabaseHelper.COLUMN_BANK,
    FinanceDatabaseHelper.COLUMN_ACCOUNT_LAST_FOUR,
    FinanceDatabaseHelper.COLUMN_REF_NUMBER,
    FinanceDatabaseHelper.COLUMN_PAYEE_ID,
    FinanceDatabaseHelper.COLUMN_PAYMENT_METHOD,
    FinanceDatabaseHelper.COLUMN_ACCOUNT_TYPE,
    FinanceDatabaseHelper.COLUMN_PARSER_CONFIDENCE,
    FinanceDatabaseHelper.COLUMN_TIMESTAMP,
    FinanceDatabaseHelper.COLUMN_SMS_HASH
)

private fun readCandidate(it: android.database.Cursor) = LocalCandidate(
    id = it.getLong(0),
    amountPaise = it.getLong(1),
    transactionType = it.getString(2),
    merchant = it.getString(3),
    bank = it.getString(4),
    last4 = it.getString(5),
    reference = it.getString(6),
    payeeId = it.getString(7),
    paymentMethod = it.getString(8),
    accountType = it.getString(9),
    confidence = it.getFloat(10),
    timestamp = it.getLong(11),
    smsHash = it.getString(12),
    isNotification = it.getString(12)?.startsWith("notification:") == true
)

/**
 * One upsert of a Gmail row from Oracle into the phone's list: find the local
 * SMS/notification row for the same payment (and merge into it), otherwise
 * insert or refresh the "oracle:gmail:<id>" row.
 */
private class GmailRowUpsert(
    private val db: SQLiteDatabase,
    private val context: Context,
    private val transaction: OracleTransaction
) {
    private val remoteMarker = "oracle:gmail:" + transaction.id

    fun run(): Long {
        val existingRemoteId = findExistingRemoteId()

        val matchingLocal = findBestCandidate(
            isNotification = false,
            maxAgeMs = 24L * 60L * 60L * 1000L
        )
        val notificationLocal = findBestCandidate(
            isNotification = true,
            maxAgeMs = 6L * 60L * 60L * 1000L
        )

        val resolvedLocal = matchingLocal ?: notificationLocal
        if (resolvedLocal != null) {
            val merged = mergeIntoLocal(resolvedLocal, matchingLocal, notificationLocal, existingRemoteId)
            if (merged != null) return merged
        }
        return insertOrRefreshRemoteRow(existingRemoteId)
    }

    private fun findExistingRemoteId(): Long? = db.query(
        FinanceDatabaseHelper.TABLE_TRANSACTIONS,
        arrayOf(FinanceDatabaseHelper.COLUMN_ID),
        FinanceDatabaseHelper.COLUMN_SMS_HASH + " = ?",
        arrayOf(remoteMarker),
        null,
        null,
        null,
        "1"
    ).use {
        if (it.moveToFirst()) it.getLong(0) else null
    }

    private fun normalized(value: String?): String? =
        value?.trim()
            ?.takeIf { it.isNotEmpty() && !it.equals("null", true) && !it.equals("none", true) }
            ?.lowercase()

    private fun normalizedReference(value: String?): String? =
        com.example.financesmstracker.util.TransactionReferenceNormalizer.normalize(value)?.lowercase()

    private fun candidateScore(candidate: LocalCandidate, maxAgeMs: Long): Int? {
        val remoteBank = normalizedBank(transaction.bank)?.lowercase()
        val remoteLast4 = normalized(transaction.accountLast4)
        val remoteReference = normalizedReference(transaction.reference)
        val localBank = normalizedBank(candidate.bank)?.lowercase()
        val localLast4 = normalized(candidate.last4)
        val localReference = normalizedReference(candidate.reference)

        if (candidate.amountPaise != transaction.amountMinor) return null

        // A Gmail notification is only a provisional hint. Some bank
        // notifications expose the account last-4 but omit the bank and
        // can even be directionally ambiguous. Allow the authoritative
        // Gmail/IMAP row to replace the direction when it matches that
        // provisional notification by amount + account, rather than
        // leaving a bogus debit/credit stranded forever.
        val provisionalNotification =
            candidate.isNotification &&
                localReference == null &&
                candidate.accountType.equals(transaction.accountType, ignoreCase = true) &&
                candidate.paymentMethod.equals(PaymentMethod.UNKNOWN.name, ignoreCase = true) &&
                (
                    (remoteLast4 != null && localLast4 == remoteLast4) ||
                        (remoteBank != null && localBank == null)
                )

        if (
            !candidate.transactionType.equals(transaction.transactionType, ignoreCase = true) &&
            !provisionalNotification
        ) return null

        val sameReference = remoteReference != null &&
            localReference != null &&
            remoteReference == localReference

        // An exact reference is allowed to resolve a transaction regardless
        // of age. Without a reference, retain the bounded fallback window.
        val age = kotlin.math.abs(candidate.timestamp - transaction.timestamp)
        if (!sameReference && age > maxAgeMs) return null

        val remoteEvidence = MergeEvidence(
            transaction.bank, transaction.accountLast4, transaction.reference, transaction.merchantOrPayee
        )
        val localEvidence = MergeEvidence(candidate.bank, candidate.last4, candidate.reference, candidate.merchant)
        if (MergeRules.referenceClash(remoteEvidence, localEvidence)) return null

        // Two different named merchants are two different payments, even for
        // the same amount on the same card. Without this, several equal
        // spends fought over one local row and rewrote its time on every pull.
        if (!sameReference && MergeRules.merchantClash(remoteEvidence, localEvidence)) return null

        // The same UPI RRN can legitimately appear on both ledger sides of
        // an internal transfer. Reference identity therefore never overrides
        // a contradictory bank/account identity.
        if (MergeRules.bankClash(remoteEvidence, localEvidence)) return null
        if (MergeRules.last4Clash(remoteEvidence, localEvidence)) return null

        var score = 0
        if (sameReference) score += 1000
        if (remoteBank != null && localBank != null && remoteBank == localBank) score += 25
        if (remoteLast4 != null && localLast4 != null && remoteLast4 == localLast4) score += 30

        if (TransactionDuplicateRules.merchantsAgree(candidate.merchant, transaction.merchantOrPayee)) score += 25

        if (transaction.accountType.equals(candidate.accountType, ignoreCase = true)) score += 8
        if (transaction.paymentMethod.equals(candidate.paymentMethod, ignoreCase = true)) score += 5
        score += (20 - (age / (15L * 60L * 1000L)).toInt()).coerceAtLeast(0)

        val bankCompatible = remoteBank == null || localBank == null || remoteBank == localBank
        val last4Compatible = remoteLast4 == null || localLast4 == null || remoteLast4 == localLast4
        val hasBankIdentity = remoteBank != null && localBank != null
        val hasAccountIdentity = remoteLast4 != null && localLast4 != null

        val compatibleIdentity =
            sameReference ||
                (bankCompatible && last4Compatible && (hasBankIdentity || hasAccountIdentity))

        if (!compatibleIdentity) return null
        return score
    }

    private fun findBestCandidate(isNotification: Boolean, maxAgeMs: Long): LocalCandidate? {
        val remoteReference = normalizedReference(transaction.reference)

        val selection: String
        val args: Array<String>

        if (!isNotification && remoteReference != null) {
            // Reference-first lookup: deliberately no amount/type/time
            // restriction in SQL. candidateScore performs the side-aware
            // validation after normalization.
            // A Gmail RRN is authoritative, but the earlier SMS/notification
            // transaction often has no RRN yet. Do not require a local reference
            // here; candidateScore will prefer an exact RRN and otherwise match
            // the same bank/account/amount/direction within the fallback window.
            selection =
                FinanceDatabaseHelper.COLUMN_TRANSACTION_STATUS + " = ? AND " +
                FinanceDatabaseHelper.COLUMN_SMS_HASH + " NOT LIKE ? AND " +
                FinanceDatabaseHelper.COLUMN_SMS_HASH + " NOT LIKE ?"
            args = arrayOf("ACTIVE", "oracle:gmail:%", "notification:%")
        } else if (isNotification) {
            // Notifications are provisional and may have the wrong direction
            // before Gmail/IMAP supplies the authoritative bank email. Do not
            // filter by transaction type here; candidateScore handles the normal
            // same-direction case and the explicit provisional-notification
            // exception handles a bankless/wrong-direction notification.
            selection =
                FinanceDatabaseHelper.COLUMN_TRANSACTION_STATUS + " = ? AND " +
                FinanceDatabaseHelper.COLUMN_AMOUNT_PAISE + " = ? AND " +
                FinanceDatabaseHelper.COLUMN_CURRENCY + " = ? AND " +
                FinanceDatabaseHelper.COLUMN_SMS_HASH + " LIKE ?"
            args = arrayOf(
                "ACTIVE",
                transaction.amountMinor.toString(),
                transaction.currency,
                "notification:%"
            )
        } else {
            selection =
                FinanceDatabaseHelper.COLUMN_TRANSACTION_STATUS + " = ? AND " +
                FinanceDatabaseHelper.COLUMN_AMOUNT_PAISE + " = ? AND " +
                FinanceDatabaseHelper.COLUMN_CURRENCY + " = ? AND " +
                FinanceDatabaseHelper.COLUMN_TRANSACTION_TYPE + " = ? AND " +
                FinanceDatabaseHelper.COLUMN_SMS_HASH + " NOT LIKE ? AND " +
                FinanceDatabaseHelper.COLUMN_SMS_HASH + " NOT LIKE ?"
            args = arrayOf(
                "ACTIVE",
                transaction.amountMinor.toString(),
                transaction.currency,
                transaction.transactionType,
                "oracle:gmail:%",
                "notification:%"
            )
        }

        var best: LocalCandidate? = null
        var bestScore = Int.MIN_VALUE

        db.query(
            FinanceDatabaseHelper.TABLE_TRANSACTIONS,
            CANDIDATE_COLUMNS,
            selection,
            args,
            null,
            null,
            FinanceDatabaseHelper.COLUMN_TIMESTAMP + " DESC",
            if (!isNotification && remoteReference != null) null else "50"
        ).use {
            while (it.moveToNext()) {
                val candidate = readCandidate(it)
                val score = candidateScore(candidate, maxAgeMs) ?: continue
                if (score > bestScore) {
                    bestScore = score
                    best = candidate
                }
            }
        }

        return best
    }

    /** Returns the local row id on success, or null when nothing was updated. */
    private fun mergeIntoLocal(
        resolvedLocal: LocalCandidate,
        matchingLocal: LocalCandidate?,
        notificationLocal: LocalCandidate?,
        existingRemoteId: Long?
    ): Long? {
        val localId = resolvedLocal.id
        val localMerchant = resolvedLocal.merchant

        val values = ContentValues().apply {
            put(FinanceDatabaseHelper.COLUMN_AMOUNT_PAISE, transaction.amountMinor)
            put(FinanceDatabaseHelper.COLUMN_CURRENCY, transaction.currency)
            put(FinanceDatabaseHelper.COLUMN_TRANSACTION_TYPE, transaction.transactionType)
            put(FinanceDatabaseHelper.COLUMN_PAYMENT_METHOD, transaction.paymentMethod)
            put(FinanceDatabaseHelper.COLUMN_ACCOUNT_TYPE, transaction.accountType)
            put(FinanceDatabaseHelper.COLUMN_TIMESTAMP, transaction.timestamp)
            put(FinanceDatabaseHelper.COLUMN_TRANSACTION_STATUS, "ACTIVE")

            if (!transaction.bank.isNullOrBlank()) {
                put(FinanceDatabaseHelper.COLUMN_BANK, transaction.bank)
            }
            if (!transaction.accountLast4.isNullOrBlank()) {
                put(FinanceDatabaseHelper.COLUMN_ACCOUNT_LAST_FOUR, transaction.accountLast4)
            }
            if (!transaction.reference.isNullOrBlank()) {
                put(
                    FinanceDatabaseHelper.COLUMN_REF_NUMBER,
                    com.example.financesmstracker.util.TransactionReferenceNormalizer.normalize(transaction.reference)
                )
            }
            if (!transaction.merchantOrPayee.isNullOrBlank() && localMerchant.isNullOrBlank()) {
                put(FinanceDatabaseHelper.COLUMN_MERCHANT_NAME, transaction.merchantOrPayee)
            }
            if (transaction.confidence >= resolvedLocal.confidence) {
                put(FinanceDatabaseHelper.COLUMN_PARSER_CONFIDENCE, transaction.confidence)
            }
        }

        if (resolvedLocal.isNotification) {
            // The same Gmail row may already exist locally from an earlier
            // sync. We are about to move the provisional notification row
            // onto that Gmail marker. Remove the older Gmail copy first so
            // the unique sms_hash constraint cannot crash the app.
            if (existingRemoteId != null && existingRemoteId != localId) {
                deleteRow(existingRemoteId)
            }
            values.put(FinanceDatabaseHelper.COLUMN_SMS_HASH, remoteMarker)
        }

        val updated = db.update(
            FinanceDatabaseHelper.TABLE_TRANSACTIONS,
            values,
            FinanceDatabaseHelper.COLUMN_ID + " = ?",
            arrayOf(localId.toString())
        )
        if (updated <= 0) return null

        voidConflictingReferenceRows(localId)
        voidSupersededNotification(localId, matchingLocal, notificationLocal)

        if (existingRemoteId != null && existingRemoteId != localId) {
            deleteRow(existingRemoteId)
        }
        return localId
    }

    private fun deleteRow(id: Long) {
        db.delete(
            FinanceDatabaseHelper.TABLE_TRANSACTIONS,
            FinanceDatabaseHelper.COLUMN_ID + " = ?",
            arrayOf(id.toString())
        )
    }

    private fun voidRow(id: Long) {
        val voided = db.update(
            FinanceDatabaseHelper.TABLE_TRANSACTIONS,
            ContentValues().apply {
                put(FinanceDatabaseHelper.COLUMN_TRANSACTION_STATUS, "VOIDED")
            },
            FinanceDatabaseHelper.COLUMN_ID + " = ?",
            arrayOf(id.toString())
        )
        if (voided > 0) {
            com.example.financesmstracker.integration.FinanceSyncBridge
                .enqueueVoidedTransaction(context, id)
        }
    }

    /**
     * A reference can arrive after a bad provisional row was created. Void any
     * active same-bank/same-account row carrying the same reference but the
     * wrong amount or ledger direction.
     */
    private fun voidConflictingReferenceRows(localId: Long) {
        val remoteReference = normalizedReference(transaction.reference) ?: return
        val conflicts = mutableListOf<LocalCandidate>()
        db.query(
            FinanceDatabaseHelper.TABLE_TRANSACTIONS,
            CANDIDATE_COLUMNS,
            FinanceDatabaseHelper.COLUMN_TRANSACTION_STATUS + " = ? AND " +
                FinanceDatabaseHelper.COLUMN_REF_NUMBER + " IS NOT NULL",
            arrayOf("ACTIVE"),
            null,
            null,
            FinanceDatabaseHelper.COLUMN_TIMESTAMP + " DESC",
            null
        ).use {
            while (it.moveToNext()) {
                val candidate = readCandidate(it)
                val sameReference = normalizedReference(candidate.reference) == remoteReference
                val sameBank = !transaction.bank.isNullOrBlank() &&
                    !candidate.bank.isNullOrBlank() &&
                    normalized(transaction.bank) == normalized(candidate.bank)
                val sameAccount = transaction.accountLast4.isNullOrBlank() ||
                    candidate.last4.isNullOrBlank() ||
                    normalized(transaction.accountLast4) == normalized(candidate.last4)
                val wrongSide = !candidate.transactionType.equals(transaction.transactionType, ignoreCase = true)
                val wrongAmount = candidate.amountPaise != transaction.amountMinor

                if (
                    candidate.id != localId &&
                    sameReference &&
                    sameBank &&
                    sameAccount &&
                    (wrongSide || wrongAmount)
                ) {
                    conflicts += candidate
                }
            }
        }
        for (conflict in conflicts) voidRow(conflict.id)
    }

    /** Once a real SMS row is matched, the provisional notification copy is void. */
    private fun voidSupersededNotification(
        localId: Long,
        matchingLocal: LocalCandidate?,
        notificationLocal: LocalCandidate?
    ) {
        if (matchingLocal == null || notificationLocal == null || notificationLocal.id == localId) return
        val notificationAge = kotlin.math.abs(notificationLocal.timestamp - matchingLocal.timestamp)
        if (
            notificationAge <= 2L * 60L * 60L * 1000L ||
            !transaction.reference.isNullOrBlank()
        ) {
            voidRow(notificationLocal.id)
        }
    }

    private fun insertOrRefreshRemoteRow(existingRemoteId: Long?): Long {
        val values = ContentValues().apply {
            put(FinanceDatabaseHelper.COLUMN_AMOUNT_PAISE, transaction.amountMinor)
            put(FinanceDatabaseHelper.COLUMN_CURRENCY, transaction.currency)
            put(FinanceDatabaseHelper.COLUMN_TRANSACTION_TYPE, transaction.transactionType)
            put(FinanceDatabaseHelper.COLUMN_PAYMENT_METHOD, transaction.paymentMethod)
            put(FinanceDatabaseHelper.COLUMN_ACCOUNT_TYPE, transaction.accountType)
            put(FinanceDatabaseHelper.COLUMN_BANK, transaction.bank)
            put(FinanceDatabaseHelper.COLUMN_MERCHANT_NAME, transaction.merchantOrPayee)
            putNull(FinanceDatabaseHelper.COLUMN_PAYEE_ID)
            put(FinanceDatabaseHelper.COLUMN_ACCOUNT_LAST_FOUR, transaction.accountLast4)
            put(
                FinanceDatabaseHelper.COLUMN_REF_NUMBER,
                com.example.financesmstracker.util.TransactionReferenceNormalizer.normalize(transaction.reference)
            )
            put(FinanceDatabaseHelper.COLUMN_TIMESTAMP, transaction.timestamp)
            put(FinanceDatabaseHelper.COLUMN_SMS_HASH, remoteMarker)
            put(FinanceDatabaseHelper.COLUMN_CATEGORY, transaction.category ?: "OTHER")
            put(FinanceDatabaseHelper.COLUMN_PARSER_CONFIDENCE, transaction.confidence)
            put(FinanceDatabaseHelper.COLUMN_TRANSACTION_STATUS, "ACTIVE")
        }

        if (existingRemoteId != null) {
            val updated = db.update(
                FinanceDatabaseHelper.TABLE_TRANSACTIONS,
                values,
                FinanceDatabaseHelper.COLUMN_ID + " = ?",
                arrayOf(existingRemoteId.toString())
            )
            return if (updated > 0) existingRemoteId else 0L
        }

        return db.insertWithOnConflict(
            FinanceDatabaseHelper.TABLE_TRANSACTIONS,
            null,
            values,
            SQLiteDatabase.CONFLICT_IGNORE
        )
    }
}
