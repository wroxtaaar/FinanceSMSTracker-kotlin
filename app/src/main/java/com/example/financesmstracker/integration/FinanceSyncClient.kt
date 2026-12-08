package com.example.financesmstracker.integration

import com.example.financesmstracker.BuildConfig

import android.content.Context
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Small dependency-free HTTPS client for the Oracle finance API.
 *
 * The endpoint and token are runtime configuration, so this app never points
 * at Render or another hosted service implicitly.
 */
class FinanceSyncClient(
    private val context: Context,
    private val baseUrl: String = SyncSettings(context).baseUrl(),
    private val token: String = SyncSettings(context).token()
) {
    fun fetchAccounts(): Result<List<OracleAccount>> {
        if (baseUrl.isBlank()) return Result.failure(IllegalStateException("Oracle URL is not configured"))
        if (token.isBlank()) return Result.failure(IllegalStateException("Oracle sync token is not configured"))

        return get("/api/v1/accounts").map { body ->
            val accounts = JSONObject(body).getJSONArray("accounts")
            buildList(accounts.length()) {
                for (index in 0 until accounts.length()) {
                    val item = accounts.getJSONObject(index)
                    add(
                        OracleAccount(
                            id = item.optString("id"),
                            name = item.optString("name"),
                            currency = item.optString("currency", "INR"),
                            accountType = item.optString("account_type"),
                            bank = item.optString("bank").takeIf { it.isNotBlank() },
                            last4 = item.optString("last4").takeIf { it.isNotBlank() },
                            openingBalanceMinor = item.optLong("opening_balance_minor"),
                            balanceMinor = item.getLong("balance_minor"),
                            billBalanceMinor = item.optLong(
                                "bill_balance_minor",
                                if (item.optString("account_type") == "CREDIT_CARD") item.getLong("balance_minor") else 0L
                            )
                        )
                    )
                }
            }
        }
    }

    fun updateAccountBalance(
        account: OracleAccount,
        balanceMinor: Long,
        billBalanceMinor: Long? = null
    ): Result<String> {
        if (baseUrl.isBlank()) return Result.failure(IllegalStateException("Oracle URL is not configured"))
        if (token.isBlank()) return Result.failure(IllegalStateException("Oracle sync token is not configured"))

        val json = JSONObject().apply {
            put("id", account.id)
            put("name", account.name)
            put("currency", account.currency)
            put("accountType", account.accountType)
            account.bank?.let { put("bank", it) }
            account.last4?.let { put("last4", it) }
            put("balanceMinor", balanceMinor)
            if (account.accountType == "CREDIT_CARD" && billBalanceMinor != null) {
                put("billBalanceMinor", billBalanceMinor)
            }
        }

        val encodedId = java.net.URLEncoder.encode(account.id, "UTF-8")
        return put("/api/v1/accounts/" + encodedId + "/balance", json.toString())
    }

    fun fetchManualSplitwiseTotal(): Result<Long> {
        if (baseUrl.isBlank()) return Result.failure(IllegalStateException("Oracle URL is not configured"))
        if (token.isBlank()) return Result.failure(IllegalStateException("Oracle sync token is not configured"))
        return get("/api/v1/splitwise/manual-total").map { body ->
            JSONObject(body).getLong("amountMinor")
        }
    }

    fun updateManualSplitwiseTotal(amountMinor: Long): Result<String> {
        if (baseUrl.isBlank()) return Result.failure(IllegalStateException("Oracle URL is not configured"))
        if (token.isBlank()) return Result.failure(IllegalStateException("Oracle sync token is not configured"))
        val json = JSONObject().apply {
            put("amountMinor", amountMinor)
            put("currency", "INR")
        }
        return put("/api/v1/splitwise/manual-total", json.toString())
    }

    /** Groups and people of the Expense app, for the "Add to Expense" pickers. */
    fun fetchExpenseOptions(): Result<ExpenseOptions> {
        if (baseUrl.isBlank()) return Result.failure(IllegalStateException("Oracle URL is not configured"))
        if (token.isBlank()) return Result.failure(IllegalStateException("Oracle sync token is not configured"))
        return get("/api/v1/expense/options").map { raw ->
            // Kept on the phone so the Add sheet can open with the groups and people already filled in.
            context.getSharedPreferences("expense_options_cache", Context.MODE_PRIVATE).edit().putString("json", raw).apply()
            ExpenseOptions.parse(JSONObject(raw))
        }
    }

    /** The groups and people this phone saw last time (instant, may be a little old), or null. */
    fun cachedExpenseOptions(): ExpenseOptions? =
        context.getSharedPreferences("expense_options_cache", Context.MODE_PRIVATE).getString("json", null)
            ?.let { runCatching { ExpenseOptions.parse(JSONObject(it)) }.getOrNull() }
            ?.takeIf { it.people.isNotEmpty() }

    /** What each Expense account is owed, group by group. */
    fun fetchExpenseBalances(): Result<List<ExpenseBalancePerson>> {
        if (baseUrl.isBlank()) return Result.failure(IllegalStateException("Oracle URL is not configured"))
        if (token.isBlank()) return Result.failure(IllegalStateException("Oracle sync token is not configured"))
        return get("/api/v1/expense/balances").map { raw ->
            // Keep a copy on the phone so the Splitwise screen can open instantly next time.
            cacheExpenseBalances(raw)
        }
    }

    /** The transactions (since the Expense start date) that are not in Expense yet and not skipped. */
    fun fetchExpenseMissing(): Result<ExpenseMissing> {
        if (baseUrl.isBlank()) return Result.failure(IllegalStateException("Oracle URL is not configured"))
        if (token.isBlank()) return Result.failure(IllegalStateException("Oracle sync token is not configured"))
        return get("/api/v1/expense/missing").map { raw ->
            val json = JSONObject(raw)
            val array = json.optJSONArray("ids")
            ExpenseMissing(
                configured = json.optBoolean("configured", false),
                ids = (0 until (array?.length() ?: 0)).map { array!!.getString(it) }.toSet()
            )
        }
    }

    /** Which of these transactions are already in Expense (asked of the server, which also resolves duplicates). */
    fun fetchExpenseLinked(ids: List<String>): Result<Set<String>> {
        if (baseUrl.isBlank()) return Result.failure(IllegalStateException("Oracle URL is not configured"))
        if (token.isBlank()) return Result.failure(IllegalStateException("Oracle sync token is not configured"))
        val body = JSONObject().put("ids", org.json.JSONArray(ids)).toString()
        return post("/api/v1/expense/linked", body).map { raw ->
            val array = JSONObject(raw).optJSONArray("linked")
            (0 until (array?.length() ?: 0)).map { array!!.getString(it) }.toSet()
        }
    }

    /** Reads the Expense app again right now (not the server's copy) and returns fresh balances. */
    fun refreshExpenseBalances(): Result<List<ExpenseBalancePerson>> {
        if (baseUrl.isBlank()) return Result.failure(IllegalStateException("Oracle URL is not configured"))
        if (token.isBlank()) return Result.failure(IllegalStateException("Oracle sync token is not configured"))
        return post("/api/v1/expense/balances/refresh", "{}").map { raw ->
            cacheExpenseBalances(raw)
        }
    }

    /**
     * Switches one Expense group on or off for the Splitwise total. The server recounts at once, and rows recorded
     * under a switched-off group also stop counting in the home Splitwise total. Returns the recounted balances.
     */
    fun setExpenseGroupCounted(groupId: String, counted: Boolean): Result<List<ExpenseBalancePerson>> {
        if (baseUrl.isBlank()) return Result.failure(IllegalStateException("Oracle URL is not configured"))
        if (token.isBlank()) return Result.failure(IllegalStateException("Oracle sync token is not configured"))
        val body = JSONObject().put("groupId", groupId).put("counted", counted).toString()
        return post("/api/v1/expense/groups/counted", body).map { raw ->
            cacheExpenseBalances(raw)
        }
    }

    private fun cacheExpenseBalances(raw: String): List<ExpenseBalancePerson> {
        val people = ExpenseBalancePerson.parseAll(JSONObject(raw))
        val prefs = context.getSharedPreferences("expense_balance_view", Context.MODE_PRIVATE)
        val selectedId = prefs.getString("person", null)
        val selected = people.firstOrNull { it.id == selectedId } ?: people.maxByOrNull { it.totalMinor }
        prefs.edit().putString("json", raw).apply()
        context.getSharedPreferences("splitwise_comparison", Context.MODE_PRIVATE).edit().apply {
            if (selected == null) remove("expense_amount_minor")
            else putLong("expense_amount_minor", selected.totalMinor)
            // When the phone last read it, so Home can tell a fresh comparison from an old one.
            putLong("expense_checked_at", System.currentTimeMillis())
        }.apply()
        return people
    }

    /** When the Expense total on this phone was last read from the server (0 if never). No network request. */
    fun expenseCheckedAtMillis(): Long =
        context.getSharedPreferences("splitwise_comparison", Context.MODE_PRIVATE).getLong("expense_checked_at", 0L)

    /** Last successful Expense-app total; this accessor never performs a network request. */
    fun cachedExpenseAppTotalMinor(): Long? {
        val prefs = context.getSharedPreferences("splitwise_comparison", Context.MODE_PRIVATE)
        return if (prefs.contains("expense_amount_minor")) prefs.getLong("expense_amount_minor", 0L) else null
    }

    /** Keep the comparison cache aligned when the displayed Expense account changes. */
    fun selectCachedExpensePerson(personId: String) {
        val viewPrefs = context.getSharedPreferences("expense_balance_view", Context.MODE_PRIVATE)
        viewPrefs.edit().putString("person", personId).apply()
        val selected = cachedExpenseBalances()?.firstOrNull { it.id == personId }
        context.getSharedPreferences("splitwise_comparison", Context.MODE_PRIVATE).edit().apply {
            if (selected == null) remove("expense_amount_minor")
            else putLong("expense_amount_minor", selected.totalMinor)
        }.apply()
    }

    /** The last balances this phone saw (instant, may be a little old), or null. */
    fun cachedExpenseBalances(): List<ExpenseBalancePerson>? =
        context.getSharedPreferences("expense_balance_view", Context.MODE_PRIVATE).getString("json", null)
            ?.let { runCatching { ExpenseBalancePerson.parseAll(JSONObject(it)) }.getOrNull() }
            ?.takeIf { it.isNotEmpty() }

    /** Whether this transaction can be added to Expense, and whether it already was or was skipped. */
    fun fetchExpenseLink(transactionId: String): Result<ExpenseLink> {
        if (baseUrl.isBlank()) return Result.failure(IllegalStateException("Oracle URL is not configured"))
        if (token.isBlank()) return Result.failure(IllegalStateException("Oracle sync token is not configured"))
        val id = java.net.URLEncoder.encode(transactionId, "UTF-8")
        return get("/api/v1/expense/link?transactionId=$id").map { ExpenseLink.parse(JSONObject(it)) }
    }

    /** One Expense expense for one or more transactions (their total). */
    fun addToExpense(transactionIds: List<String>, description: String, groupId: String?, payerId: String): Result<String> {
        if (baseUrl.isBlank()) return Result.failure(IllegalStateException("Oracle URL is not configured"))
        if (token.isBlank()) return Result.failure(IllegalStateException("Oracle sync token is not configured"))
        val json = JSONObject().apply {
            put("transactionIds", org.json.JSONArray(transactionIds))
            put("description", description)
            if (groupId != null) put("groupId", groupId)
            put("payerId", payerId)
        }
        return post("/api/v1/expense/add", json.toString())
    }

    fun removeFromExpense(transactionId: String): Result<String> =
        post("/api/v1/expense/remove", JSONObject().put("transactionId", transactionId).toString())

    fun markExpenseHandled(transactionId: String, handled: Boolean): Result<String> =
        post(
            "/api/v1/expense/handled",
            JSONObject().put("transactionId", transactionId).put("handled", handled).toString()
        )

    /** Ledger expenses with no matching expense in the Expense app, and Expense expenses with no ledger row. */
    fun fetchExpenseCheck(): Result<ExpenseCheck> {
        if (baseUrl.isBlank()) return Result.failure(IllegalStateException("Oracle URL is not configured"))
        if (token.isBlank()) return Result.failure(IllegalStateException("Oracle sync token is not configured"))
        return get("/api/v1/expense/check?currency=INR").map { body -> ExpenseCheck.parse(JSONObject(body)) }
    }

    /** Rows counted toward Splitwise since the total was last set, for comparing with the Splitwise app. */
    fun fetchSplitwiseChanges(): Result<SplitwiseChanges> {
        if (baseUrl.isBlank()) return Result.failure(IllegalStateException("Oracle URL is not configured"))
        if (token.isBlank()) return Result.failure(IllegalStateException("Oracle sync token is not configured"))
        return get("/api/v1/splitwise/changes?currency=INR").map { body ->
            val json = JSONObject(body)
            val array = json.optJSONArray("items")
            SplitwiseChanges(
                setAt = if (json.isNull("setAt")) null else json.getLong("setAt"),
                baselineMinor = if (json.isNull("baselineMinor")) null else json.getLong("baselineMinor"),
                changeMinor = json.optLong("changeMinor", 0),
                otherChangeMinor = json.optLong("otherChangeMinor", 0),
                items = (0 until (array?.length() ?: 0)).map { i ->
                    val item = array!!.getJSONObject(i)
                    SplitwiseChangeItem(
                        timestamp = item.getLong("timestamp"),
                        description = cleanRemoteString(item.optString("description")),
                        type = item.optString("type"),
                        bank = item.optString("bank"),
                        category = item.optString("category"),
                        amountMinor = item.getLong("amountMinor"),
                        deltaMinor = item.getLong("deltaMinor")
                    )
                },
                edits = json.optJSONArray("edits").let { edits ->
                    (0 until (edits?.length() ?: 0)).map { i ->
                        val e = edits!!.getJSONObject(i)
                        SplitwiseChangeEdit(
                            timestamp = e.getLong("timestamp"),
                            description = cleanRemoteString(e.optString("description")),
                            bank = e.optString("bank"),
                            category = e.optString("category"),
                            wasMinor = e.optLong("wasDeltaMinor", 0),
                            deltaMinor = e.getLong("deltaMinor")
                        )
                    }
                }
            )
        }
    }

    fun triggerGmailSync(): Result<GmailSyncResult> {
        if (baseUrl.isBlank()) return Result.failure(IllegalStateException("Oracle URL is not configured"))
        if (token.isBlank()) return Result.failure(IllegalStateException("Oracle sync token is not configured"))

        // Manual Gmail checks use a bounded 30-day historical window so emails
        // missed during an earlier UIDVALIDITY/incremental-scan period can be
        // recovered, while the scheduled worker continues to use incremental mode.
        return post(
            "/api/v1/gmail/sync?query=newer_than%3A30d&historical=true",
            "{}"
        ).map { body ->
            val json = JSONObject(body)
            GmailSyncResult(
                messagesScanned = json.optInt("messagesScanned", 0),
                alreadyProcessed = json.optInt("alreadyProcessed", 0),
                parsedTransactions = json.optInt("parsedTransactions", 0),
                axisCredits = json.optInt("axisCredits", 0),
                duplicateTransactions = json.optInt("duplicateTransactions", 0),
                reviewCount = json.optInt("reviewCount", 0),
                ignoredCount = json.optInt("ignoredCount", 0),
                createdEvidence = json.optInt("createdEvidence", 0),
                repairedTransactions = json.optInt("repairedTransactions", 0),
                messageLog = json.optJSONArray("messageLog")?.let { arr ->
                    (0 until arr.length()).map { i ->
                        val o = arr.getJSONObject(i)
                        o.optString("sender") + " | " + o.optString("subject") +
                            "\n→ " + o.optString("outcome")
                    }
                } ?: emptyList(),
                searchSummary = json.optJSONObject("gmailDiagnostics")?.let { d ->
                    val counts = d.optJSONObject("senderSearchCounts")
                    val hits = counts?.keys()?.asSequence()
                        ?.filter { counts.optInt(it, 0) > 0 }
                        ?.joinToString(", ") { it + "=" + counts.optInt(it) }
                        .orEmpty()
                    "folder=" + d.optString("folder") + ", candidates=" +
                        d.optInt("candidateUidCount") + ", senders with mail: " +
                        hits.ifEmpty { "none" }
                }.orEmpty()
            )
        }
    }

    fun fetchGmailTransactions(): Result<List<OracleTransaction>> =
        fetchOracleTransactions(onlyGmail = true)

    /** Every active transaction the server holds, for "Restore history from server". */
    fun fetchAllOracleTransactions(): Result<List<OracleTransaction>> =
        fetchOracleTransactions(onlyGmail = false)

    private fun fetchOracleTransactions(onlyGmail: Boolean): Result<List<OracleTransaction>> {
        if (baseUrl.isBlank()) return Result.failure(IllegalStateException("Oracle URL is not configured"))
        if (token.isBlank()) return Result.failure(IllegalStateException("Oracle sync token is not configured"))

        return get("/api/v1/transactions?limit=1000").map { body ->
            val items = JSONObject(body).getJSONArray("transactions")
            buildList {
                for (index in 0 until items.length()) {
                    val item = items.getJSONObject(index)
                    val id = item.optString("id")
                    if (id.isBlank()) continue
                    if (onlyGmail && !id.startsWith("gmail:")) continue

                    add(
                        OracleTransaction(
                            id = id,
                            amountMinor = item.getLong("amount_minor"),
                            currency = item.optString("currency", "INR"),
                            transactionType = item.optString("type", "UNKNOWN"),
                            paymentMethod = item.optString("payment_method", "UNKNOWN"),
                            accountType = item.optString("account_type", "UNKNOWN"),
                            bank = cleanRemoteString(item.optString("bank")),
                            merchantOrPayee = cleanRemoteString(item.optString("merchant_or_payee")),
                            accountLast4 = cleanRemoteString(item.optString("account_last4")),
                            reference = cleanRemoteString(item.optString("reference")),
                            timestamp = item.getLong("timestamp"),
                            category = item.optString("category", "OTHER"),
                            confidence = item.optDouble("confidence", 0.0).toFloat()
                        )
                    )
                }
            }
        }
    }

    data class ForeignAmountInfo(
        val foreign: Boolean,
        val inrMinor: Long = 0L,
        val origAmountMinor: Long = 0L,
        val origCurrency: String = "",
        val exact: Boolean = false
    )

    /** Foreign-spend details for a row, as Oracle knows it (foreign=false for rupee rows). */
    fun fetchForeignAmountInfo(oracleId: String): Result<ForeignAmountInfo> {
        if (baseUrl.isBlank()) return Result.failure(IllegalStateException("Oracle URL is not configured"))
        if (token.isBlank()) return Result.failure(IllegalStateException("Oracle sync token is not configured"))
        return get("/api/v1/transactions/" + android.net.Uri.encode(oracleId) + "/fx").map { body ->
            val json = JSONObject(body)
            if (!json.optBoolean("foreign", false)) {
                ForeignAmountInfo(foreign = false)
            } else {
                ForeignAmountInfo(
                    foreign = true,
                    inrMinor = json.getLong("inrMinor"),
                    origAmountMinor = json.getLong("origAmountMinor"),
                    origCurrency = json.optString("origCurrency", ""),
                    exact = json.optBoolean("exact", false)
                )
            }
        }
    }

    /** Every active foreign spend Oracle knows, keyed by Oracle transaction id. */
    fun fetchForeignAmounts(): Result<Map<String, ForeignAmountInfo>> {
        if (baseUrl.isBlank()) return Result.failure(IllegalStateException("Oracle URL is not configured"))
        if (token.isBlank()) return Result.failure(IllegalStateException("Oracle sync token is not configured"))
        return get("/api/v1/foreign-amounts").map { body ->
            val items = JSONObject(body).optJSONObject("items") ?: JSONObject()
            items.keys().asSequence().associateWith { key ->
                val o = items.getJSONObject(key)
                ForeignAmountInfo(
                    foreign = true,
                    inrMinor = o.getLong("inrMinor"),
                    origAmountMinor = o.getLong("origAmountMinor"),
                    origCurrency = o.optString("origCurrency", ""),
                    exact = o.optBoolean("exact", false)
                )
            }
        }
    }

    fun setForeignInrAmount(oracleId: String, amountMinor: Long): Result<String> {
        if (baseUrl.isBlank()) return Result.failure(IllegalStateException("Oracle URL is not configured"))
        if (token.isBlank()) return Result.failure(IllegalStateException("Oracle sync token is not configured"))
        val json = JSONObject().apply { put("amountMinor", amountMinor) }
        return put("/api/v1/transactions/" + android.net.Uri.encode(oracleId) + "/inr-amount", json.toString())
    }

    data class SalaryShare(val amountMinor: Long, val shareMinor: Long)

    /** How much of a salary credit counts toward Splitwise (fails if Oracle has no such salary row). */
    fun fetchSalaryShare(oracleId: String): Result<SalaryShare> {
        if (baseUrl.isBlank()) return Result.failure(IllegalStateException("Oracle URL is not configured"))
        if (token.isBlank()) return Result.failure(IllegalStateException("Oracle sync token is not configured"))
        return get("/api/v1/transactions/" + android.net.Uri.encode(oracleId) + "/splitwise-share").map { body ->
            val json = JSONObject(body)
            SalaryShare(json.getLong("amountMinor"), json.getLong("shareMinor"))
        }
    }

    fun setSalaryShare(oracleId: String, shareMinor: Long): Result<String> {
        if (baseUrl.isBlank()) return Result.failure(IllegalStateException("Oracle URL is not configured"))
        if (token.isBlank()) return Result.failure(IllegalStateException("Oracle sync token is not configured"))
        val json = JSONObject().apply { put("shareMinor", shareMinor) }
        return put("/api/v1/transactions/" + android.net.Uri.encode(oracleId) + "/splitwise-share", json.toString())
    }

    /** Read-only explanation of balances, drift and Splitwise composition (raw JSON). */
    fun fetchAudit(recent: Int = 25): Result<String> {
        if (baseUrl.isBlank()) return Result.failure(IllegalStateException("Oracle URL is not configured"))
        if (token.isBlank()) return Result.failure(IllegalStateException("Oracle sync token is not configured"))
        return get("/api/v1/audit?recent=$recent")
    }

    fun fetchSummary(): Result<OracleLedgerSummary> {
        if (baseUrl.isBlank()) return Result.failure(IllegalStateException("Oracle URL is not configured"))
        if (token.isBlank()) return Result.failure(IllegalStateException("Oracle sync token is not configured"))

        return get("/api/v1/summary").map { body ->
            val json = JSONObject(body)
            OracleLedgerSummary(
                currency = json.optString("currency", "INR"),
                bankCashMinor = json.getLong("bankCashMinor"),
                splitwiseReceivableMinor = json.getLong("splitwiseReceivableMinor"),
                creditCardOutstandingMinor = json.getLong("creditCardOutstandingMinor"),
                trueAvailableMinor = json.getLong("trueAvailableMinor"),
                emiReservations = parseEmiReservations(json.optJSONArray("emiReservations"))
            )
        }
    }

    private fun parseEmiReservations(array: org.json.JSONArray?): List<EmiReservation> {
        if (array == null) return emptyList()
        return (0 until array.length()).map { index ->
            val item = array.getJSONObject(index)
            EmiReservation(
                label = item.optString("label", "Loan"),
                bank = item.optString("bank", ""),
                accountLast4 = item.optString("accountLast4", ""),
                amountMinor = item.getLong("amountMinor"),
                dueDay = item.optInt("dueDay", 0),
                shortfall = item.optBoolean("shortfall", false)
            )
        }
    }

    private fun cleanRemoteString(value: String?): String? {
        val normalized = value?.trim()
        return normalized
            ?.takeIf { it.isNotBlank() }
            ?.takeIf { !it.equals("null", ignoreCase = true) }
            ?.takeIf { !it.equals("none", ignoreCase = true) }
    }

    private fun post(path: String, jsonBody: String): Result<String> {
        return runCatching {
            val endpoint = baseUrl.trimEnd('/') + path
            val connection = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 10_000
                // Gmail sync may need to fetch several new messages from IMAP.
                // Keep enough time for that work instead of failing at 30s.
                readTimeout = 120_000
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Accept", "application/json")
                setRequestProperty("X-Sync-Token", token)
            }
            try {
                connection.outputStream.use { it.write(jsonBody.toByteArray(Charsets.UTF_8)) }
                val code = connection.responseCode
                val stream = if (code in 200..299) connection.inputStream else connection.errorStream
                val body = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
                if (code !in 200..299) throw IOException("Oracle request HTTP $code: $body")
                body
            } finally {
                connection.disconnect()
            }
        }
    }

    private fun put(path: String, jsonBody: String): Result<String> {
        return runCatching {
            val endpoint = baseUrl.trimEnd('/') + path
            val connection = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "PUT"
                connectTimeout = 10_000
                readTimeout = 20_000
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Accept", "application/json")
                setRequestProperty("X-Sync-Token", token)
            }
            try {
                connection.outputStream.use { it.write(jsonBody.toByteArray(Charsets.UTF_8)) }
                val code = connection.responseCode
                val stream = if (code in 200..299) connection.inputStream else connection.errorStream
                val body = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
                if (code !in 200..299) throw IOException("Oracle request HTTP $code: $body")
                body
            } finally {
                connection.disconnect()
            }
        }
    }

    private fun get(path: String): Result<String> {
        return runCatching {
            val endpoint = baseUrl.trimEnd('/') + path
            val connection = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10_000
                readTimeout = 20_000
                setRequestProperty("Accept", "application/json")
                setRequestProperty("X-Sync-Token", token)
            }

            try {
                val code = connection.responseCode
                val stream = if (code in 200..299) connection.inputStream else connection.errorStream
                val body = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
                if (code !in 200..299) throw IOException("Oracle request HTTP $code: $body")
                body
            } finally {
                connection.disconnect()
            }
        }
    }

    fun send(jsonBody: String): Result<String> {
        if (baseUrl.isBlank()) return Result.failure(IllegalStateException("Oracle URL is not configured"))
        if (token.isBlank()) return Result.failure(IllegalStateException("Oracle sync token is not configured"))

        return post("/api/v1/sync", jsonBody)
    }
}

data class GmailSyncResult(
    val messagesScanned: Int,
    val alreadyProcessed: Int,
    val parsedTransactions: Int,
    val axisCredits: Int,
    val duplicateTransactions: Int,
    val reviewCount: Int,
    val ignoredCount: Int,
    val createdEvidence: Int,
    val repairedTransactions: Int,
    /** One line per scanned e-mail: "sender | subject → what the scan did". */
    val messageLog: List<String> = emptyList(),
    /** Compact IMAP search summary (folder, per-sender hit counts). */
    val searchSummary: String = ""
)

data class OracleTransaction(
    val id: String,
    val amountMinor: Long,
    val currency: String,
    val transactionType: String,
    val paymentMethod: String,
    val accountType: String,
    val bank: String?,
    val merchantOrPayee: String?,
    val accountLast4: String?,
    val reference: String?,
    val timestamp: Long,
    val category: String?,
    val confidence: Float
)

data class OracleAccount(
    val id: String,
    val name: String,
    val currency: String,
    val accountType: String,
    val bank: String?,
    val last4: String?,
    val openingBalanceMinor: Long,
    val balanceMinor: Long,
    val billBalanceMinor: Long = 0L
)

data class OracleLedgerSummary(
    val currency: String,
    val bankCashMinor: Long,
    val splitwiseReceivableMinor: Long,
    val creditCardOutstandingMinor: Long,
    val trueAvailableMinor: Long,
    val emiReservations: List<EmiReservation> = emptyList()
)

data class SplitwiseChangeItem(
    val timestamp: Long,
    val description: String?,
    val type: String,
    val bank: String,
    val category: String,
    val amountMinor: Long,
    val deltaMinor: Long
)

/** `counted` is false for a group the user left out of the Splitwise total (by default the one named Personal). */
data class ExpenseBalanceGroup(val id: String?, val name: String, val netMinor: Long, val counted: Boolean = true)

/**
 * `totalMinor` is the total of the groups that count; `allMinor` adds the left-out ones too. A copy saved by an older
 * server has no flags, so every group counts and both totals are the same.
 */
data class ExpenseBalancePerson(
    val id: String,
    val name: String,
    val totalMinor: Long,
    val groups: List<ExpenseBalanceGroup>,
    val allMinor: Long = totalMinor
) {
    /** Groups that can be switched on or off: the ones that exist in Expense (not "Non-group expenses"). */
    val switchableGroups: List<ExpenseBalanceGroup> get() = groups.filter { it.id != null }

    companion object {
        fun parseAll(json: JSONObject): List<ExpenseBalancePerson> {
            val people = json.optJSONArray("people") ?: return emptyList()
            return (0 until people.length()).map { i ->
                val p = people.getJSONObject(i)
                val gs = p.optJSONArray("groups")
                val total = p.optLong("totalMinor")
                ExpenseBalancePerson(
                    p.getString("id"), p.optString("name"), total,
                    (0 until (gs?.length() ?: 0)).map { j ->
                        val g = gs!!.getJSONObject(j)
                        ExpenseBalanceGroup(
                            if (g.isNull("id")) null else g.getString("id"),
                            g.optString("name"), g.optLong("netMinor"), g.optBoolean("counted", true)
                        )
                    },
                    if (p.has("allMinor")) p.optLong("allMinor") else total
                )
            }
        }
    }
}

data class ExpenseGroup(val id: String, val name: String, val members: List<String>)
data class ExpensePerson(val id: String, val name: String, val isUser: Boolean)

data class ExpenseOptions(val groups: List<ExpenseGroup>, val people: List<ExpensePerson>) {
    companion object {
        fun parse(json: JSONObject): ExpenseOptions {
            val groups = json.optJSONArray("groups")
            val people = json.optJSONArray("people")
            return ExpenseOptions(
                groups = (0 until (groups?.length() ?: 0)).map { i ->
                    val g = groups!!.getJSONObject(i)
                    val members = g.optJSONArray("members")
                    ExpenseGroup(g.getString("id"), g.optString("name"), (0 until (members?.length() ?: 0)).map { members!!.getString(it) })
                },
                people = (0 until (people?.length() ?: 0)).map { i ->
                    val p = people!!.getJSONObject(i)
                    ExpensePerson(p.getString("id"), p.optString("name"), p.optBoolean("isUser", false))
                }
            )
        }
    }
}

data class ExpenseLink(
    val configured: Boolean,
    val eligible: Boolean,
    val linked: Boolean,
    val handled: Boolean,
    val description: String?,
    val groupId: String?,
    val payerId: String?,
    val together: Int,
    val payment: Boolean = false
) {
    companion object {
        fun parse(json: JSONObject): ExpenseLink {
            fun text(key: String) = if (json.isNull(key)) null else json.optString(key).takeIf { it.isNotBlank() }
            return ExpenseLink(
                configured = json.optBoolean("configured", false),
                eligible = json.optBoolean("eligible", false),
                linked = json.optBoolean("linked", false),
                handled = json.optBoolean("handled", false),
                description = text("description"),
                groupId = text("groupId"),
                payerId = text("payerId"),
                together = json.optInt("together", 0),
                payment = json.optBoolean("payment", false)
            )
        }
    }
}

/** One expense on either side of the ledger / Expense comparison. */
data class ExpenseCheckItem(val timestamp: Long, val label: String, val amountMinor: Long, val id: String = "")

data class ExpenseCheck(
    val configured: Boolean,
    val error: String?,
    val since: String,
    val matched: Int,
    val handled: Int,
    val missing: List<ExpenseCheckItem>
) {
    companion object {
        fun parse(json: JSONObject): ExpenseCheck {
            fun clean(v: String?) = v?.trim()?.takeIf { it.isNotBlank() && !it.equals("null", ignoreCase = true) }
            fun items(name: String, stamp: (JSONObject) -> Long, label: (JSONObject) -> String): List<ExpenseCheckItem> {
                val array = json.optJSONArray(name) ?: return emptyList()
                return (0 until array.length()).map { i ->
                    val o = array.getJSONObject(i)
                    ExpenseCheckItem(stamp(o), label(o), o.optLong("amountMinor", 0), o.optString("id"))
                }
            }
            return ExpenseCheck(
                configured = json.optBoolean("configured", false),
                error = if (json.isNull("error")) null else json.optString("error"),
                since = json.optString("since"),
                matched = json.optInt("matched", 0),
                handled = json.optInt("handled", 0),
                missing = items("missing", { it.optLong("timestamp") }, {
                    (clean(it.optString("description")) ?: it.optString("bank")) +
                        (it.optString("last4").takeIf { l -> l.isNotBlank() && l != "null" }?.let { l -> " ·$l" } ?: "")
                })
            )
        }
    }
}

/** An older row whose effect on Splitwise changed after the total was set. */
data class SplitwiseChangeEdit(
    val timestamp: Long,
    val description: String?,
    val bank: String,
    val category: String,
    val wasMinor: Long,
    val deltaMinor: Long
)

data class SplitwiseChanges(
    val setAt: Long?,
    val baselineMinor: Long?,
    val changeMinor: Long,
    val otherChangeMinor: Long,
    val items: List<SplitwiseChangeItem>,
    val edits: List<SplitwiseChangeEdit> = emptyList()
)

/** A loan EMI the bank will auto-debit soon; already taken out of "true available". */
data class EmiReservation(
    val label: String,
    val bank: String,
    val accountLast4: String,
    val amountMinor: Long,
    val dueDay: Int,
    val shortfall: Boolean
)

class SyncSettings(context: Context) {
    private val prefs = context.getSharedPreferences("finance_sync", Context.MODE_PRIVATE)

    fun baseUrl(): String = prefs.getString(KEY_BASE_URL, null) ?: BuildConfig.FINANCE_SYNC_URL
    fun token(): String = prefs.getString(KEY_TOKEN, null) ?: BuildConfig.FINANCE_SYNC_TOKEN

    fun save(baseUrl: String, token: String) {
        prefs.edit()
            .putString(KEY_BASE_URL, baseUrl.trimEnd('/'))
            .putString(KEY_TOKEN, token)
            .apply()
    }

    fun hasSplitwiseGroups(): Boolean =
        prefs.contains(KEY_SPLITWISE_GROUP_1) || prefs.contains(KEY_SPLITWISE_GROUP_2)

    fun splitwiseGroup1Minor(): Long = prefs.getLong(KEY_SPLITWISE_GROUP_1, 0L)

    fun splitwiseGroup2Minor(): Long = prefs.getLong(KEY_SPLITWISE_GROUP_2, 0L)

    fun splitwiseGroup3Minor(): Long = prefs.getLong(KEY_SPLITWISE_GROUP_3, 0L)

    fun saveSplitwiseGroups(group1Minor: Long, group2Minor: Long, group3Minor: Long) {
        prefs.edit()
            .putLong(KEY_SPLITWISE_GROUP_1, group1Minor)
            .putLong(KEY_SPLITWISE_GROUP_2, group2Minor)
            .putLong(KEY_SPLITWISE_GROUP_3, group3Minor)
            .apply()
    }

    companion object {
        private const val KEY_BASE_URL = "oracle_base_url"
        private const val KEY_TOKEN = "oracle_sync_token"
        private const val KEY_SPLITWISE_GROUP_1 = "splitwise_group_1_minor"
        private const val KEY_SPLITWISE_GROUP_2 = "splitwise_group_2_minor"
        private const val KEY_SPLITWISE_GROUP_3 = "splitwise_group_3_minor"
    }
}
