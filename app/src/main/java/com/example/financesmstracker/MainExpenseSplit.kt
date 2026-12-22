package com.example.financesmstracker

import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import com.example.financesmstracker.data.Transaction
import com.example.financesmstracker.integration.ExpenseLink
import com.example.financesmstracker.integration.ExpenseLinkedCache
import com.example.financesmstracker.integration.ExpenseOptions
import com.example.financesmstracker.integration.ExpensePart
import com.example.financesmstracker.integration.ExpenseSplitLogic
import com.example.financesmstracker.integration.FinanceSyncClient
import com.example.financesmstracker.parser.TransactionType

/**
 * "Split into parts": one transaction written to Expense as several entries, each with its own description,
 * amount, group and payer (for example some things for others and some for yourself). The parts may add up to
 * less than the transaction (the amber dot stays until they cover all of it) but never to more.
 * Parts in the Personal group stay out of Splitwise; parts in other groups count.
 */
internal fun MainActivity.showSplitExpenseDialog(tx: Transaction, link: ExpenseLink?, onDone: () -> Unit = {}) =
    showSplitExpenseDialog(listOf(tx), link, onDone)

/** Several spends selected together: their total is split over groups, and the parts must cover all of it. */
internal fun MainActivity.showSplitExpenseDialog(txs: List<Transaction>, link: ExpenseLink?, onDone: () -> Unit = {}) {
    val multi = txs.size > 1
    val tx = txs.first()
    if (txs.any { it.transactionType == TransactionType.CREDIT }) {
        Toast.makeText(this, "Only a spend can be split", Toast.LENGTH_SHORT).show()
        return
    }
    val client = FinanceSyncClient(this)
    val options: ExpenseOptions? = client.cachedExpenseOptions()
    if (options == null) {
        Toast.makeText(this, "Open Add to Expense once while online, then split", Toast.LENGTH_LONG).show()
        return
    }
    val oracleId = oracleIdOf(tx)
    val oracleIds = txs.map { oracleIdOf(it) }
    val totalMinor = txs.sumOf { it.amountPaise.toLong() }
    val people = options.people.filter { it.isUser }.ifEmpty { options.people }
    val prefs = getSharedPreferences("expense_prefs", android.content.Context.MODE_PRIVATE)
    val groupNames = listOf("No group") + options.groups.map { it.name }

    class Row(val view: LinearLayout, val description: EditText, val amount: EditText, val group: Spinner, val payer: Spinner)

    val rows = mutableListOf<Row>()
    val box = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(4), dp(20), dp(8))
    }
    box.addView(TextView(this).apply {
        text = (if (multi) "${txs.size} transactions" else (tx.merchantName ?: tx.bank ?: "Transaction")) +
            "  " + ExpenseSplitLogic.money(totalMinor)
        setTypeface(typeface, android.graphics.Typeface.BOLD)
    })
    val remainingView = TextView(this).apply { setPadding(0, dp(4), 0, dp(8)) }
    box.addView(remainingView)
    val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    box.addView(list)

    lateinit var sheet: FormSheet

    fun readParts(): List<ExpensePart> = rows.map { r ->
        ExpensePart(
            description = r.description.text.toString().trim(),
            groupId = options.groups.getOrNull(r.group.selectedItemPosition - 1)?.id,
            payerId = people.getOrNull(r.payer.selectedItemPosition)?.id.orEmpty(),
            amountMinor = ExpenseSplitLogic.parseMinor(r.amount.text.toString()) ?: 0L
        )
    }

    fun refresh() {
        val parts = readParts()
        val left = ExpenseSplitLogic.remaining(totalMinor, parts)
        remainingView.text = when {
            left < 0 -> "Over by " + ExpenseSplitLogic.money(-left)
            left == 0L -> "All of it is split"
            multi -> ExpenseSplitLogic.money(left) + " left to split (the parts must cover the whole total)"
            else -> ExpenseSplitLogic.money(left) + " left (it stays marked as not added until it is covered)"
        }
        remainingView.alpha = if (left < 0) 1f else 0.75f
        sheet.positiveEnabled = ExpenseSplitLogic.problem(totalMinor, parts, exact = multi) == null
    }

    fun addRow(part: ExpensePart?) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, dp(8))
        }
        val description = EditText(this).apply {
            hint = "Description"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            setText(part?.description.orEmpty())
        }
        val amount = EditText(this).apply {
            hint = "Amount (₹)"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            part?.let { setText(String.format(java.util.Locale.US, "%.2f", it.amountMinor / 100.0)) }
        }
        val group = Spinner(this).apply {
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, groupNames)
            val wanted = part?.groupId ?: prefs.getString("last_group", null)
            val index = options.groups.indexOfFirst { it.id == wanted }
            setSelection(if (index >= 0) index + 1 else 0)
        }
        val payer = Spinner(this).apply {
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, people.map { it.name.ifBlank { "Someone" } })
            val wanted = part?.payerId ?: prefs.getString("last_payer", null)
            setSelection(people.indexOfFirst { it.id == wanted }.coerceAtLeast(0))
        }
        val r = Row(row, description, amount, group, payer)
        val watcher = object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) { refresh() }
        }
        description.addTextChangedListener(watcher)
        amount.addTextChangedListener(watcher)
        val remove = TextView(this).apply {
            text = "Remove this part"
            textSize = 12f
            alpha = 0.7f
            gravity = Gravity.END
            setPadding(0, dp(4), 0, 0)
            setOnClickListener { rows.remove(r); list.removeView(row); refresh() }
        }
        row.addView(description); row.addView(amount); row.addView(group); row.addView(payer); row.addView(remove)
        rows.add(r)
        list.addView(row)
    }

    val addPart = TextView(this).apply {
        text = "+ Add another part"
        textSize = 15f
        setPadding(0, dp(12), 0, dp(12))
        setOnClickListener {
            addRow(null)
            // Offer what is left as the new part's amount.
            val left = ExpenseSplitLogic.remaining(totalMinor, readParts().dropLast(1))
            if (left > 0) rows.last().amount.setText(String.format(java.util.Locale.US, "%.2f", left / 100.0))
            refresh()
        }
    }
    box.addView(addPart)

    sheet = formSheet(
        title = "Split into parts",
        body = androidx.core.widget.NestedScrollView(this).apply { addView(box) },
        positiveText = "Save",
        neutralText = if (!multi && (link?.linked == true || link?.split == true)) "Remove" else null,
        onNeutral = {
            oracleExecutor.execute {
                val result = FinanceSyncClient(this@showSplitExpenseDialog).removeFromExpense(oracleId)
                runOnUiThread {
                    result.onSuccess {
                        ExpenseLinkedCache.markUnlinked(this@showSplitExpenseDialog, listOf(oracleId))
                        refreshExpenseMissing()
                        refreshExpenseTotalQuietly(force = true)
                        loadOracleSummary()
                        Toast.makeText(this@showSplitExpenseDialog, "Removed from Expense", Toast.LENGTH_SHORT).show()
                        sheet.dismiss()
                        onDone()
                    }.onFailure {
                        Toast.makeText(this@showSplitExpenseDialog, "Could not remove: " + friendlyExpenseError(it), Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    ) { s ->
        val parts = readParts()
        val problem = ExpenseSplitLogic.problem(totalMinor, parts, exact = multi)
        if (problem != null) {
            Toast.makeText(this, problem, Toast.LENGTH_SHORT).show()
            return@formSheet
        }
        s.positiveEnabled = false
        oracleExecutor.execute {
            val result = if (multi) FinanceSyncClient(this@showSplitExpenseDialog).splitExpenseMany(oracleIds, parts)
            else FinanceSyncClient(this@showSplitExpenseDialog).splitExpense(oracleId, parts)
            runOnUiThread {
                result.onSuccess {
                    if (ExpenseSplitLogic.remaining(totalMinor, parts) == 0L) {
                        ExpenseLinkedCache.markLinked(this@showSplitExpenseDialog, oracleIds)
                    }
                    refreshExpenseMissing()
                    refreshExpenseTotalQuietly(force = true)
                    loadOracleSummary()
                    Toast.makeText(this@showSplitExpenseDialog, "Saved in ${parts.size} parts", Toast.LENGTH_SHORT).show()
                    s.dismiss()
                    onDone()
                }.onFailure {
                    s.positiveEnabled = true
                    Toast.makeText(this@showSplitExpenseDialog, "Could not split: " + friendlyExpenseError(it), Toast.LENGTH_LONG).show()
                }
            }
        }
    }
    sheet.positive.text = "Save"

    val existing = if (multi) emptyList() else link?.parts.orEmpty()
    if (existing.isNotEmpty()) existing.forEach { addRow(it) } else {
        // Start with two rows: the first one carries the whole amount so the user only has to cut it down.
        addRow(null); addRow(null)
        rows[0].amount.setText(String.format(java.util.Locale.US, "%.2f", totalMinor / 100.0))
    }
    refresh()
}
