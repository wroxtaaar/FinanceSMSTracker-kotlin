package com.example.financesmstracker

import android.app.AlertDialog
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import com.example.financesmstracker.data.Transaction
import com.example.financesmstracker.integration.FinanceSyncBridge
import com.example.financesmstracker.integration.FinanceSyncClient
import com.example.financesmstracker.integration.OracleIds
import com.example.financesmstracker.integration.ExpenseLink
import com.example.financesmstracker.integration.ExpenseOptions
import com.example.financesmstracker.parser.TransactionType
import java.util.Locale

private const val EXPENSE_PREFS = "expense_prefs"
private const val KEY_LAST_GROUP = "last_group"
private const val KEY_LAST_PAYER = "last_payer"

internal fun MainActivity.oracleIdOf(tx: Transaction): String =
    FinanceSyncBridge.oracleVoidId(tx.id, repository.getSmsHashById(tx.id), OracleIds.scheme(this))

private fun rupees(minor: Long): String = "₹" + String.format(Locale.US, "%.2f", minor / 100.0)

/** The server answers with {"detail": "..."}; show just the sentence. */
internal fun friendlyExpenseError(error: Throwable?): String {
    val message = error?.message ?: return "Unavailable"
    return Regex("\"detail\"\\s*:\\s*\"([^\"]*)\"").find(message)?.groupValues?.get(1) ?: message
}

/** Long-press rows in the history to select them; the bar sends them to Expense as one expense. */
internal fun MainActivity.setupExpenseSelection() {
    val bar = findViewById<View>(R.id.selectionBar)
    val count = findViewById<TextView>(R.id.selectionCount)
    styleSelectionBar(bar, count)
    // Back cancels a selection instead of leaving the app.
    val backCallback = object : androidx.activity.OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            adapter.clearSelection()
        }
    }
    onBackPressedDispatcher.addCallback(this, backCallback)
    adapter.onSelectionChanged = { n ->
        backCallback.isEnabled = n > 0
        bar.visibility = if (n > 0) View.VISIBLE else View.GONE
        val total = adapter.selectedTransactions().sumOf { it.amountPaise.toLong() }
        count.text = "$n selected · ${rupees(total)}"
    }
    findViewById<Button>(R.id.selectionAddToExpense).setOnClickListener {
        val chosen = adapter.selectedTransactions()
        if (chosen.isNotEmpty()) showAddToExpenseDialog(chosen)
    }
    findViewById<Button>(R.id.selectionCancel).setOnClickListener { adapter.clearSelection() }
}

/** "Add to Expense" / "Skip" buttons on a single transaction. Hidden unless the server says it can be added. */
internal fun MainActivity.setupExpenseButtons(dialogView: View, tx: Transaction, onDone: () -> Unit = {}) {
    if (tx.transactionType == TransactionType.CREDIT) return
    val add = dialogView.findViewById<Button>(R.id.buttonAddToExpense)
    val skip = dialogView.findViewById<Button>(R.id.buttonExpenseHandled)
    val id = oracleIdOf(tx)

    fun render(link: ExpenseLink) {
        if (!link.configured || !link.eligible) return
        add.visibility = View.VISIBLE
        add.text = when {
            !link.linked -> "Add to Expense"
            link.together > 1 -> "In Expense with ${link.together - 1} other transaction(s) · edit"
            else -> "In Expense · edit"
        }
        skip.visibility = if (link.linked) View.GONE else View.VISIBLE
        skip.text = if (link.handled) "Skipped · tap to undo" else "Skip: already in Expense / not for Expense"
        skip.setOnClickListener {
            skip.isEnabled = false
            oracleExecutor.execute {
                val client = FinanceSyncClient(this@setupExpenseButtons)
                client.markExpenseHandled(id, !link.handled)
                val fresh = client.fetchExpenseLink(id).getOrNull()
                runOnUiThread {
                    skip.isEnabled = true
                    fresh?.let { render(it) }
                }
            }
        }
    }

    add.setOnClickListener { showAddToExpenseDialog(listOf(tx), onDone) }
    oracleExecutor.execute {
        val link = FinanceSyncClient(this@setupExpenseButtons).fetchExpenseLink(id).getOrNull()
        runOnUiThread { link?.let { render(it) } }
    }
}

/**
 * Opens the "Add to Expense" sheet at once, so the description can be typed straight away. The groups, the
 * people and any existing link are fetched in the background; Add is enabled when they arrive.
 * [onDone] runs after a successful add, update or remove (the transaction screen uses it to close itself).
 */
internal fun MainActivity.showAddToExpenseDialog(txs: List<Transaction>, onDone: () -> Unit = {}) {
    if (txs.any { it.transactionType == TransactionType.CREDIT }) {
        Toast.makeText(this, "Only expenses can be added to Expense", Toast.LENGTH_SHORT).show()
        return
    }
    if (!beginAction("add-to-expense")) return
    val ids = txs.map { oracleIdOf(it) }
    val prefs = getSharedPreferences(EXPENSE_PREFS, android.content.Context.MODE_PRIVATE)
    val pad = (16 * resources.displayMetrics.density).toInt()
    val box = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(4), dp(20), dp(8))
    }

    val lines = txs.joinToString("\n") {
        (it.merchantName ?: it.bank ?: "Transaction") + "  " + rupees(it.amountPaise.toLong())
    }
    val total = txs.sumOf { it.amountPaise.toLong() }
    box.addView(TextView(this).apply {
        text = if (txs.size > 1) "$lines\nTotal ${rupees(total)}" else lines
        setTypeface(typeface, android.graphics.Typeface.BOLD)
        setPadding(0, 0, 0, pad / 2)
    })

    val items = EditText(this).apply {
        hint = "Description"
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        minLines = 4
        gravity = Gravity.TOP or Gravity.START
    }
    box.addView(items)

    // Shown while the groups and people load in the background; turns into an error with a retry if that fails.
    val status = TextView(this).apply {
        text = "Connecting to Expense…"
        textSize = 12f
        alpha = 0.7f
        setPadding(0, pad / 2, 0, 0)
    }
    box.addView(status)

    fun loadingAdapter() = ArrayAdapter(
        this, android.R.layout.simple_spinner_dropdown_item, listOf("Loading…")
    )
    val groupSpinner = Spinner(this).apply { adapter = loadingAdapter(); isEnabled = false }
    val payerSpinner = Spinner(this).apply { adapter = loadingAdapter(); isEnabled = false }
    fun label(text: String) = TextView(this).apply { this.text = text; setPadding(0, pad / 2, 0, 0) }
    box.addView(label("Group")); box.addView(groupSpinner)
    box.addView(label("Paid by")); box.addView(payerSpinner)

    var options: ExpenseOptions? = null
    var users: List<com.example.financesmstracker.integration.ExpensePerson> = emptyList()
    lateinit var sheet: FormSheet

    sheet = formSheet(
        title = "Add to Expense",
        body = androidx.core.widget.NestedScrollView(this).apply { addView(box) },
        positiveText = "Add",
        neutralText = "Remove",
        onNeutral = {
            oracleExecutor.execute {
                val result = FinanceSyncClient(this@showAddToExpenseDialog).removeFromExpense(ids[0])
                runOnUiThread {
                    result.onSuccess {
                        Toast.makeText(this@showAddToExpenseDialog, "Removed from Expense", Toast.LENGTH_SHORT).show()
                        sheet.dismiss()
                        onDone()
                    }.onFailure {
                        Toast.makeText(
                            this@showAddToExpenseDialog, "Could not remove: " + friendlyExpenseError(it), Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        }
    ) { s ->
        val opts = options ?: return@formSheet
        val group = opts.groups.getOrNull(groupSpinner.selectedItemPosition - 1)
        val payer = users[payerSpinner.selectedItemPosition]
        val text = items.text.toString()
        s.positiveEnabled = false
        oracleExecutor.execute {
            val result = FinanceSyncClient(this@showAddToExpenseDialog).addToExpense(ids, text, group?.id, payer.id)
            runOnUiThread {
                s.positiveEnabled = true
                result.onSuccess {
                    prefs.edit().putString(KEY_LAST_GROUP, group?.id).putString(KEY_LAST_PAYER, payer.id).apply()
                    Toast.makeText(this@showAddToExpenseDialog, "Added to Expense", Toast.LENGTH_SHORT).show()
                    s.dismiss()
                    adapter.clearSelection()
                    onDone() // the transaction screen behind this sheet closes too
                }.onFailure {
                    Toast.makeText(
                        this@showAddToExpenseDialog, "Could not add: " + friendlyExpenseError(it), Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }
    sheet.positiveEnabled = false // until the groups and people are here
    sheet.neutral?.visibility = View.GONE // only for a transaction that is already in Expense
    sheet.dialog.setOnDismissListener { endAction("add-to-expense") }

    fun applyLoaded(opts: ExpenseOptions, link: ExpenseLink?) {
        val people = opts.people.filter { it.isUser }.ifEmpty { opts.people }
        if (people.isEmpty()) {
            status.text = "The Expense app has no people yet. Open it once."
            return
        }
        options = opts
        users = people
        groupSpinner.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item, listOf("No group") + opts.groups.map { it.name }
        )
        payerSpinner.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item, people.map { it.name.ifBlank { "Someone" } }
        )
        val wantedGroup = link?.groupId ?: prefs.getString(KEY_LAST_GROUP, null)
        val groupIndex = opts.groups.indexOfFirst { it.id == wantedGroup }
        groupSpinner.setSelection(if (groupIndex >= 0) groupIndex + 1 else 0)
        val wantedPayer = link?.payerId ?: prefs.getString(KEY_LAST_PAYER, null)
        payerSpinner.setSelection(people.indexOfFirst { it.id == wantedPayer }.coerceAtLeast(0))
        groupSpinner.isEnabled = true
        payerSpinner.isEnabled = true

        if (link?.linked == true) { // already in Expense: this becomes an edit
            sheet.titleView?.text = "Update in Expense"
            sheet.positive.text = "Update"
            sheet.neutral?.visibility = View.VISIBLE
            // Never overwrite what has already been typed while this was loading.
            if (items.text.isNullOrBlank() && !link.description.isNullOrBlank()) {
                items.setText(link.description)
                items.setSelection(items.text.length)
            }
        }
        status.visibility = View.GONE
        sheet.positiveEnabled = true
    }

    fun load() {
        status.text = "Connecting to Expense…"
        status.alpha = 0.7f
        status.setOnClickListener(null)
        val client = FinanceSyncClient(this)
        Thread {
            // Both questions go out together, so the wait is the slower one, not the sum.
            val linkBox = java.util.concurrent.atomic.AtomicReference<ExpenseLink?>(null)
            val linkThread = if (ids.size == 1) {
                Thread { linkBox.set(client.fetchExpenseLink(ids[0]).getOrNull()) }.also { it.start() }
            } else null
            val result = client.fetchExpenseOptions()
            linkThread?.join()
            runOnUiThread {
                if (!sheet.dialog.isShowing) return@runOnUiThread // closed while loading
                result.onSuccess { applyLoaded(it, linkBox.get()) }.onFailure {
                    status.text = "Could not reach Expense: " + friendlyExpenseError(it) + ". Tap to retry."
                    status.alpha = 1f
                    status.setOnClickListener { load() }
                }
            }
        }.start()
    }
    load()
}

/** A floating rounded bar in the current theme's surface colours instead of the old fixed purple strip. */
private fun MainActivity.styleSelectionBar(bar: View, count: TextView) {
    val surface = com.google.android.material.color.MaterialColors.getColor(bar, R.attr.cardSurface, android.graphics.Color.DKGRAY)
    val line = com.google.android.material.color.MaterialColors.getColor(bar, R.attr.dividerColor, android.graphics.Color.GRAY)
    val onSurface = com.google.android.material.color.MaterialColors.getColor(
        bar, com.google.android.material.R.attr.colorOnSurface, android.graphics.Color.WHITE
    )
    bar.background = android.graphics.drawable.GradientDrawable().apply {
        cornerRadius = dp(22).toFloat()
        setColor(surface)
        setStroke(dp(1), line)
    }
    bar.elevation = dp(8).toFloat()
    bar.setPadding(dp(18), dp(8), dp(8), dp(8))
    (bar.layoutParams as? android.view.ViewGroup.MarginLayoutParams)?.bottomMargin = dp(12)
    count.setTextColor(onSurface)
    count.textSize = 14f
}
