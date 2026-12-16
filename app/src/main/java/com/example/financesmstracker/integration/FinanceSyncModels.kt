package com.example.financesmstracker.integration

import org.json.JSONObject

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
    val payment: Boolean = false,
    val borrowed: Boolean = false,
    val split: Boolean = false,
    val parts: List<ExpensePart> = emptyList(),
    val allocatedMinor: Long = 0,
    val amountMinor: Long = 0,
    /** Why this transaction is not offered to Expense (or is not shown as missing), in plain words. */
    val note: String? = null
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
                payment = json.optBoolean("payment", false),
                borrowed = json.optBoolean("borrowed", false),
                split = json.optBoolean("split", false),
                parts = (0 until (json.optJSONArray("parts")?.length() ?: 0)).map { i ->
                    val p = json.getJSONArray("parts").getJSONObject(i)
                    ExpensePart(
                        description = p.optString("description", ""),
                        groupId = if (p.isNull("groupId")) null else p.optString("groupId").takeIf { it.isNotBlank() },
                        payerId = p.optString("payerId", ""),
                        amountMinor = p.optLong("amountMinor", 0)
                    )
                },
                allocatedMinor = json.optLong("allocatedMinor", 0),
                amountMinor = json.optLong("amountMinor", 0),
                note = text("note")
            )
        }
    }
}

/** One piece of a transaction that was written to Expense as its own entry. */
data class ExpensePart(val description: String, val groupId: String?, val payerId: String, val amountMinor: Long)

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
