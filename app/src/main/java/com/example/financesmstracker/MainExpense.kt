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
import com.example.financesmstracker.integration.CardPaymentPairLogic
import com.example.financesmstracker.integration.FinanceSyncBridge
import com.example.financesmstracker.integration.FinanceSyncClient
import com.example.financesmstracker.integration.OracleIds
import com.example.financesmstracker.integration.ExpenseLink
import com.example.financesmstracker.integration.ExpenseLinkedCache
import com.example.financesmstracker.integration.ExpenseLinkedLogic
import com.example.financesmstracker.integration.ExpenseMissingCache
import com.example.financesmstracker.integration.ExpensePendingLogic
import com.example.financesmstracker.integration.ExpensePendingQueue
import com.example.financesmstracker.integration.PendingExpense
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
internal fun friendlyExpenseError(error: Throwable?): String = ExpensePendingLogic.friendly(error?.message)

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
    val addButton = findViewById<Button>(R.id.selectionAddToExpense)
    val lastChecked = HashMap<String, Long>()

    // "Update in Expense" when what is selected is already there, "Add to Expense" otherwise. The phone's own
    // memory answers at once; anything it does not know is asked of the server (at most once a minute each).
    fun refreshAddLabel() {
        val ids = adapter.selectedTransactions().map { oracleIdOf(it) }
        if (ids.isEmpty()) return
        val known = ExpenseLinkedCache.all(this)
        addButton.text = ExpenseLinkedLogic.addButtonText(ExpenseLinkedLogic.allLinked(ids, known))
        val now = System.currentTimeMillis()
        val unknown = ids.filter { it !in known && now - (lastChecked[it] ?: 0L) > 60_000L }
        if (unknown.isEmpty()) return
        unknown.forEach { lastChecked[it] = now }
        Thread {
            FinanceSyncClient(this).fetchExpenseLinked(unknown).onSuccess { linked ->
                ExpenseLinkedCache.markLinked(this, linked)
                ExpenseLinkedCache.markUnlinked(this, unknown.filter { it !in linked })
                runOnUiThread { refreshAddLabel() }
            }
        }.start()
    }

    // A bank debit and a card credit of the same amount can be told to belong together (the card bill paid from
    // that account), so neither is asked for in Expense. Handy when equal payments fall close together.
    val pairButton = findViewById<Button>(R.id.selectionPairCardPayment)
    var pairAlready = false
    fun refreshPairButton() {
        val pair = CardPaymentPairLogic.candidate(adapter.selectedTransactions())
        pairButton.visibility = if (pair != null) View.VISIBLE else View.GONE
        if (pair == null) return
        pairButton.text = CardPaymentPairLogic.buttonText(pairAlready)
        val debitId = oracleIdOf(pair.first)
        val creditId = oracleIdOf(pair.second)
        Thread {
            FinanceSyncClient(this).fetchCardPairs().onSuccess { pairs ->
                val now = (debitId to creditId) in pairs
                runOnUiThread {
                    val still = CardPaymentPairLogic.candidate(adapter.selectedTransactions())
                    if (still != null && oracleIdOf(still.first) == debitId && oracleIdOf(still.second) == creditId) {
                        pairAlready = now
                        pairButton.text = CardPaymentPairLogic.buttonText(now)
                    }
                }
            }
        }.start()
    }
    // Two credits that are one payment reported twice (the card's instant notice and its later settlement notice, or
    // two apps): keep one, drop the other, so the card's Bill is lowered once.
    val mergeButton = findViewById<Button>(R.id.selectionMergeCredits)
    mergeButton.setOnClickListener {
        val (keep, drops) = CardPaymentPairLogic.mergePlan(adapter.selectedTransactions()) ?: return@setOnClickListener
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle("Merge into one payment?")
            .setMessage(
                "These ${drops.size + 1} credits are the same ${rupees(keep.amountPaise.toLong())} payment to the same card. " +
                    "Keep the one named \"${keep.merchantName ?: "Unknown payee"}\" and remove the other ${drops.size}?"
            )
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Merge") { _, _ ->
                drops.forEach { drop ->
                    if (repository.voidTransaction(drop.id) > 0) {
                        FinanceSyncBridge.enqueueVoidedTransaction(this, drop.id)
                        ExpenseMissingCache.remove(this, setOf(oracleIdOf(drop)))
                    }
                }
                adapter.setMissing(ExpenseMissingCache.all(this))
                adapter.clearSelection()
                loadTransactions()
                refreshExpenseMissing()
                Toast.makeText(this, "Merged: counted once", Toast.LENGTH_SHORT).show()
            }
            .show()
    }
    pairButton.setOnClickListener {
        val pair = CardPaymentPairLogic.candidate(adapter.selectedTransactions()) ?: return@setOnClickListener
        val debitId = oracleIdOf(pair.first)
        val creditId = oracleIdOf(pair.second)
        val unpair = pairAlready
        pairButton.isEnabled = false
        Thread {
            val result = if (unpair) FinanceSyncClient(this).unpairCardPayment(creditId)
            else FinanceSyncClient(this).pairCardPayment(debitId, creditId)
            runOnUiThread {
                pairButton.isEnabled = true
                result.onSuccess {
                    if (!unpair) {
                        ExpenseMissingCache.remove(this, setOf(debitId, creditId))
                        adapter.setMissing(ExpenseMissingCache.all(this))
                    }
                    adapter.clearSelection()
                    refreshExpenseMissing()
                    Toast.makeText(
                        this,
                        if (unpair) "Unpaired" else "Paired: neither is asked for in Expense",
                        Toast.LENGTH_SHORT
                    ).show()
                }.onFailure {
                    Toast.makeText(this, friendlyExpenseError(it), Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    val splitButton = findViewById<Button>(R.id.selectionSplit)
    splitButton.setOnClickListener {
        val chosen = adapter.selectedTransactions()
        if (chosen.size >= 2) showSplitExpenseDialog(chosen, null) { adapter.clearSelection() }
        else if (chosen.size == 1) {
            // One transaction: look up what is already written (so existing parts are shown), then open the sheet.
            val tx = chosen[0]
            oracleExecutor.execute {
                val link = FinanceSyncClient(this).fetchExpenseLink(oracleIdOf(tx)).getOrNull()
                runOnUiThread { showSplitExpenseDialog(tx, link) { adapter.clearSelection() } }
            }
        }
    }
    adapter.onSelectionChanged = { n ->
        backCallback.isEnabled = n > 0
        bar.visibility = if (n > 0) View.VISIBLE else View.GONE
        val total = adapter.selectedTransactions().sumOf { it.amountPaise.toLong() }
        count.text = "$n selected · ${rupees(total)}"
        if (n > 0) refreshAddLabel()
        pairAlready = false
        refreshPairButton()
        splitButton.visibility = adapter.selectedTransactions().let { sel ->
            if (sel.isNotEmpty() && sel.none { it.transactionType == TransactionType.CREDIT }) View.VISIBLE else View.GONE
        }
        mergeButton.visibility =
            if (CardPaymentPairLogic.mergePlan(adapter.selectedTransactions()) != null) View.VISIBLE else View.GONE
    }
    findViewById<Button>(R.id.selectionAddToExpense).setOnClickListener {
        val chosen = adapter.selectedTransactions()
        if (chosen.isNotEmpty()) showAddToExpenseDialog(chosen)
    }
    findViewById<Button>(R.id.selectionCancel).setOnClickListener { adapter.clearSelection() }
}

private var expenseQueueListener: ExpensePendingQueue.Listener? = null
private val expenseRetryHandler = android.os.Handler(android.os.Looper.getMainLooper())

/** Tags rows that are being added in the background, tells the user how each add ended, and retries. */
internal fun MainActivity.setupExpenseQueue() {
    val listener = object : ExpensePendingQueue.Listener {
        override fun onChanged() {
            runOnUiThread { refreshExpensePending() }
        }

        override fun onFinished(item: PendingExpense, error: String?) {
            runOnUiThread {
                refreshExpensePending()
                if (error == null) {
                    ExpenseMissingCache.remove(this@setupExpenseQueue, item.oracleIds)
                    adapter.setMissing(ExpenseMissingCache.all(this@setupExpenseQueue))
                    refreshExpenseMissing()
                    refreshExpenseTotalQuietly(force = true)
                    Toast.makeText(this@setupExpenseQueue, "Added to Expense", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(
                        this@setupExpenseQueue,
                        "Not added to Expense: " + ExpensePendingLogic.friendly(error) + ". Tap the transaction to fix it.",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }
    expenseQueueListener = listener
    ExpensePendingQueue.listener = listener
    ExpensePendingQueue.scheduleRetry = { delayMs ->
        expenseRetryHandler.postDelayed({ ExpensePendingQueue.kick(applicationContext) }, delayMs)
    }
}

/** Called when the app comes to the front: show the tags and try whatever is still waiting. */
internal fun MainActivity.resumeExpenseQueue() {
    refreshExpensePending()
    ExpensePendingQueue.retryNow(this)
    refreshExpenseMissing()
}

private val missingRefreshHandler = android.os.Handler(android.os.Looper.getMainLooper())

/** Draws the dots from what is saved on the phone, then asks the server for the current list. */
internal fun MainActivity.setupExpenseDots() {
    adapter.oracleIdResolver = {
        val scheme = com.example.financesmstracker.integration.OracleIds.scheme(this)
        val idOf: (Transaction) -> String = { tx -> FinanceSyncBridge.oracleVoidId(tx.id, tx.smsHash, scheme) }
        idOf
    }
    adapter.answerContext = {
        ExpenseMissingCache.answeredAt(this) to ExpenseLinkedCache.all(this)
    }
    adapter.setMissing(ExpenseMissingCache.all(this))
}

/** Asks the server which transactions are still missing from Expense and redraws the dots. */
internal fun MainActivity.refreshExpenseMissing() {
    if (!beginAction("expense-missing")) return
    Thread {
        val result = FinanceSyncClient(this).fetchExpenseMissing()
        runOnUiThread {
            endAction("expense-missing")
            result.onSuccess { missing ->
                ExpenseMissingCache.replace(this, if (missing.configured) missing.ids else emptySet())
                if (missing.configured) ExpenseLinkedCache.markUnlinked(this, missing.ids) // the dot means "not in Expense"
                adapter.setMissing(ExpenseMissingCache.all(this))
            }
        }
    }.start()
}

/** A new transaction was just stored: give the phone a moment to send it to the server, then look again. */
internal fun MainActivity.refreshExpenseMissingSoon() {
    missingRefreshHandler.removeCallbacksAndMessages(null)
    missingRefreshHandler.postDelayed({ refreshExpenseMissing() }, 6_000L)
}

/**
 * Keeps the phone's copy of the Expense total fresh, so the Splitwise triangle is already right when Home opens
 * and tapping never waits on the network. Reads the server's own copy (instant on its side), not the Expense app.
 * [force] skips the two-minute spacing: used right after an expense was added or removed.
 */
internal fun MainActivity.refreshExpenseTotalQuietly(
    force: Boolean = false, gapMs: Long = 120_000L, reloadLedger: Boolean = force
) {
    val age = System.currentTimeMillis() - FinanceSyncClient(this).expenseCheckedAtMillis()
    if (!force && age in 0L until gapMs) return
    // A forced refresh is never dropped: an earlier read may predate the expense that was just added.
    if (!force && !beginAction("expense-total")) return
    oracleExecutor.execute {
        // Read the Expense app directly so manual entries made there are included immediately.
        // If that live read fails, the server returns its last saved balance as a fallback.
        val result = FinanceSyncClient(this@refreshExpenseTotalQuietly).refreshExpenseBalances()
        runOnUiThread {
            endAction("expense-total")
            if (result.isSuccess) renderSplitwiseDifference()
            // After an add or remove the server's Splitwise figure changes too (a row put in Personal leaves it),
            // so read it again; otherwise the difference keeps showing the old figure until the next refresh.
            if (reloadLedger) loadOracleSummary()
        }
    }
}

internal fun MainActivity.releaseExpenseQueue() {
    if (ExpensePendingQueue.listener === expenseQueueListener) ExpensePendingQueue.listener = null
    expenseRetryHandler.removeCallbacksAndMessages(null)
}

internal fun MainActivity.refreshExpensePending() {
    adapter.setPending(ExpensePendingLogic.states(ExpensePendingQueue.items(this)))
}

/** "Add to Expense" / "Skip" buttons on a single transaction. Hidden unless the server says it can be added. */
internal fun MainActivity.setupExpenseButtons(dialogView: View, tx: Transaction, onDone: () -> Unit = {}) {
    val add = dialogView.findViewById<Button>(R.id.buttonAddToExpense)
    val skip = dialogView.findViewById<Button>(R.id.buttonExpenseHandled)
    val id = oracleIdOf(tx)
    var latest: ExpenseLink? = null
    setupNotSharedButton(dialogView, tx, id, onDone)

    fun render(link: ExpenseLink) {
        latest = link
        if (link.linked) ExpenseLinkedCache.markLinked(this, listOf(id)) else ExpenseLinkedCache.markUnlinked(this, listOf(id))
        if (link.configured && !link.eligible && link.note != null) {
            // Say why there is no Add button instead of leaving it unexplained.
            skip.visibility = View.VISIBLE
            skip.isEnabled = false
            skip.text = "Expense: " + link.note
        }
        if (!link.configured || !link.eligible) return
        val job = ExpensePendingQueue.find(this, listOf(tx.id))
        // The phone still shows an amber dot although the server remembers an entry: it was deleted in the Expense app.
        val stale = link.linked && id in ExpenseMissingCache.all(this)
        add.visibility = View.VISIBLE
        add.text = when {
            stale -> if (link.payment) "Add payment to Expense" else "Add to Expense (the old entry is gone)"
            job != null && job.failed -> "Not added · fix and retry"
            job != null -> "Adding to Expense… · update"
            link.payment && !link.linked -> "Add payment to Expense"
            link.payment -> "Update payment in Expense"
            !link.linked -> "Add to Expense"
            link.together > 1 -> "Update in Expense (with ${link.together - 1} other)"
            else -> "Update in Expense"
        }
        // Always available while the row carries a dot, so a dot can be removed from any transaction.
        skip.visibility = if (link.linked && !stale) View.GONE else View.VISIBLE
        skip.isEnabled = true
        skip.text = (if (link.handled) "Dot removed · tap to undo" else "Remove amber dot (already in Expense / not for Expense)") +
            (link.note?.takeIf { !link.linked }?.let { "\n($it)" } ?: "")
        skip.setOnClickListener {
            skip.isEnabled = false
            oracleExecutor.execute {
                val client = FinanceSyncClient(this@setupExpenseButtons)
                client.markExpenseHandled(id, !link.handled)
                val fresh = client.fetchExpenseLink(id).getOrNull()
                runOnUiThread {
                    skip.isEnabled = true
                    fresh?.let { render(it) }
                    refreshExpenseMissing() // a skipped transaction loses its dot; an un-skipped one gets it back
                }
            }
        }
    }

    // The link we already know (from opening this screen) goes to the sheet, so it needs no second look-up.
    add.setOnClickListener { showAddToExpenseDialog(listOf(tx), onDone, latest) }
    // Show the buttons at once from what this phone already knows; the server's answer then corrects them.
    if (FinanceSyncClient(this).cachedExpenseOptions() != null) {
        val linkedAlready = id in ExpenseLinkedCache.all(this)
        if (linkedAlready || id in ExpenseMissingCache.all(this)) {
            render(
                ExpenseLink(
                    configured = true, eligible = true, linked = linkedAlready, handled = false,
                    description = null, groupId = null, payerId = null, together = 1,
                    payment = tx.transactionType == TransactionType.CREDIT
                )
            )
            latest = null // the real answer carries the details the sheet needs
        }
    }
    oracleExecutor.execute {
        val link = FinanceSyncClient(this@setupExpenseButtons).fetchExpenseLink(id).getOrNull()
        runOnUiThread { link?.let { render(it) } }
    }
}

/**
 * The "Add to Expense" sheet. It opens at once with the groups and people this phone saw last time, so Add
 * works straight away; the real lists (and any existing link) are fetched quietly in the background and the
 * choices already made are kept. Add does not wait for the server: the job is saved on the phone, the sheet
 * closes, and [ExpensePendingQueue] sends it (the row shows "Adding to Expense…" meanwhile).
 * [onDone] runs after the sheet is closed by an add, update or remove (the transaction screen closes itself).
 * [knownLink] is what the transaction screen already learned about this transaction.
 */
internal fun MainActivity.showAddToExpenseDialog(
    txs: List<Transaction>,
    onDone: () -> Unit = {},
    knownLink: ExpenseLink? = null
) {
    val isPayment = txs.isNotEmpty() && txs.all { it.transactionType == TransactionType.CREDIT }
    if (!isPayment && txs.any { it.transactionType == TransactionType.CREDIT }) {
        Toast.makeText(this, "Select either spends or money received, not both", Toast.LENGTH_SHORT).show()
        return
    }
    // Already written as several parts: this sheet is the split sheet.
    if (!isPayment && txs.size == 1 && knownLink?.split == true) {
        showSplitExpenseDialog(txs[0], knownLink, onDone)
        return
    }
    if (!beginAction("add-to-expense")) return
    val ids = txs.map { oracleIdOf(it) }
    val localIds = txs.map { it.id }
    val prefs = getSharedPreferences(EXPENSE_PREFS, android.content.Context.MODE_PRIVATE)
    val client = FinanceSyncClient(this)
    val cachedOptions = client.cachedExpenseOptions()
    val job = ExpensePendingQueue.find(this, localIds) // something typed earlier that is waiting or failed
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
        if (job != null) setText(job.description) // what was typed before, so a retry never starts from nothing
    }
    box.addView(items)

    // One line under the description: what is happening in the background, or why the last try failed.
    val status = TextView(this).apply {
        textSize = 12f
        alpha = 0.7f
        setPadding(0, pad / 2, 0, 0)
        visibility = View.GONE
    }
    box.addView(status)

    fun loadingAdapter() = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, listOf("Loading…"))
    var groupTouched = false
    var payerTouched = false
    val groupSpinner = Spinner(this).apply {
        adapter = loadingAdapter()
        isEnabled = false
        setOnTouchListener { _, event -> if (event.action == android.view.MotionEvent.ACTION_DOWN) groupTouched = true; false }
    }
    val payerSpinner = Spinner(this).apply {
        adapter = loadingAdapter()
        isEnabled = false
        setOnTouchListener { _, event -> if (event.action == android.view.MotionEvent.ACTION_DOWN) payerTouched = true; false }
    }
    fun label(text: String) = TextView(this).apply { this.text = text; setPadding(0, pad / 2, 0, 0) }
    // Money received is either a settlement (someone paid back) or a loan (shows as "you borrowed" in Expense).
    val kindPayment = android.widget.RadioButton(this).apply { text = "Payment (settling up)"; id = View.generateViewId() }
    val kindBorrowed = android.widget.RadioButton(this).apply { text = "Borrowed money"; id = View.generateViewId() }
    val kindGroup = android.widget.RadioGroup(this).apply {
        orientation = LinearLayout.VERTICAL
        addView(kindPayment); addView(kindBorrowed)
        check(if ((job?.borrowed ?: knownLink?.borrowed) == true) kindBorrowed.id else kindPayment.id)
    }
    if (isPayment) {
        box.addView(label("This money is"))
        box.addView(kindGroup)
    }
    fun isBorrowed() = isPayment && kindGroup.checkedRadioButtonId == kindBorrowed.id
    box.addView(label("Group")); box.addView(groupSpinner)
    box.addView(label(if (isPayment) "Paid by (who paid you)" else "Paid by")); box.addView(payerSpinner)
    if (isPayment) {
        box.addView(TextView(this).apply {
            text = "A payment lowers what you owe (or raises what you are owed). Borrowed money is recorded as an expense the other person paid and you owe in full."
            textSize = 12f
            alpha = 0.7f
            setPadding(0, pad / 2, 0, 0)
        })
    }

    var options: ExpenseOptions? = null
    var users: List<com.example.financesmstracker.integration.ExpensePerson> = emptyList()
    var currentLink: ExpenseLink? = knownLink
    lateinit var sheet: FormSheet

    // One transaction, several Expense entries (some for others, some for yourself).
    if (!isPayment && txs.size == 1) {
        box.addView(TextView(this).apply {
            text = "Split into parts…"
            textSize = 15f
            setPadding(0, pad, 0, pad / 2)
            setOnClickListener {
                val link = currentLink
                sheet.dismiss()
                showSplitExpenseDialog(txs[0], link, onDone)
            }
        })
    }

    fun currentGroupId() = options?.groups?.getOrNull(groupSpinner.selectedItemPosition - 1)?.id
    fun currentPayerId() = users.getOrNull(payerSpinner.selectedItemPosition)?.id

    sheet = formSheet(
        title = if (isPayment) "Add payment to Expense" else "Add to Expense",
        body = androidx.core.widget.NestedScrollView(this).apply { addView(box) },
        positiveText = "Add",
        neutralText = "Remove",
        onNeutral = {
            oracleExecutor.execute {
                val result = FinanceSyncClient(this@showAddToExpenseDialog).removeFromExpense(ids[0])
                runOnUiThread {
                    result.onSuccess {
                        ExpenseLinkedCache.markUnlinked(this@showAddToExpenseDialog, ids)
                        refreshExpenseMissing() // it is missing from Expense again
                        refreshExpenseTotalQuietly(force = true)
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
        val payer = users.getOrNull(payerSpinner.selectedItemPosition) ?: return@formSheet
        prefs.edit().putString(KEY_LAST_GROUP, group?.id).apply()
        if (!isPayment) prefs.edit().putString(KEY_LAST_PAYER, payer.id).apply() // a payment's payer is not the usual payer
        // Saved on the phone and sent in the background: nothing here waits for the server.
        ExpensePendingQueue.add(
            this@showAddToExpenseDialog,
            PendingExpense(
                id = java.util.UUID.randomUUID().toString(),
                localIds = localIds,
                oracleIds = ids,
                description = items.text.toString(),
                groupId = group?.id,
                payerId = payer.id,
                createdAt = System.currentTimeMillis(),
                borrowed = isBorrowed()
            )
        )
        s.dismiss()
        adapter.clearSelection()
        onDone() // the transaction screen behind this sheet closes too
    }
    sheet.positiveEnabled = false // until there are groups and people to choose from
    sheet.neutral?.visibility = View.GONE // only for a transaction that is already in Expense
    sheet.dialog.setOnDismissListener { endAction("add-to-expense") }

    // Already in Expense: the sheet is an update (Add becomes Update and Remove appears).
    fun setUpdateMode(update: Boolean) {
        sheet.titleView?.text = when {
            isPayment -> if (update) "Update payment in Expense" else "Add payment to Expense"
            else -> if (update) "Update in Expense" else "Add to Expense"
        }
        sheet.positive.text = if (update) "Update" else "Add"
        sheet.neutral?.visibility = if (update) View.VISIBLE else View.GONE
    }

    fun showNote(text: String?, retry: (() -> Unit)? = null) {
        status.visibility = if (text == null) View.GONE else View.VISIBLE
        status.text = text.orEmpty()
        status.alpha = if (retry != null) 1f else 0.7f
        status.setOnClickListener(retry?.let { r -> View.OnClickListener { r() } })
    }

    fun failedNote(): String? =
        if (job != null && job.failed) "Not added last time: " + ExpensePendingLogic.friendly(job.error) else null

    // For a payment, "who paid you" can be anyone in the chosen group (a friend, not only the two logins).
    fun payerChoices(opts: ExpenseOptions, groupId: String?): List<com.example.financesmstracker.integration.ExpensePerson> {
        val base = opts.people.filter { it.isUser }.ifEmpty { opts.people }
        if (!isPayment) return base
        val members = opts.groups.firstOrNull { it.id == groupId }?.members ?: return base
        return opts.people.filter { it.id in members }.ifEmpty { base }
    }

    fun applyOptions(opts: ExpenseOptions) {
        val wantedGroup = if (options != null && groupTouched) currentGroupId()
        else job?.groupId ?: currentLink?.groupId ?: prefs.getString(KEY_LAST_GROUP, null)
        val people = payerChoices(opts, wantedGroup)
        if (people.isEmpty()) {
            showNote("The Expense app has no people yet. Open it once.")
            return
        }
        // A refresh must not undo what the user already picked (including "No group").
        val keepGroup = options != null && groupTouched
        val keepPayer = options != null && payerTouched
        val pickedGroup = currentGroupId()
        val pickedPayer = currentPayerId()
        options = opts
        users = people
        groupSpinner.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item, listOf("No group") + opts.groups.map { it.name }
        )
        payerSpinner.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item, people.map { it.name.ifBlank { "Someone" } }
        )
        val groupIndex = opts.groups.indexOfFirst { it.id == wantedGroup }
        groupSpinner.setSelection(if (groupIndex >= 0) groupIndex + 1 else 0)
        val wantedPayer = if (keepPayer) pickedPayer
        else job?.payerId ?: currentLink?.payerId ?: prefs.getString(KEY_LAST_PAYER, null)
        val payerIndex = if (isPayment && wantedPayer == prefs.getString(KEY_LAST_PAYER, null) &&
            job?.payerId == null && currentLink?.payerId == null
        ) {
            // Someone else paid: do not start on the person who usually pays.
            people.indexOfFirst { it.id != wantedPayer }.takeIf { it >= 0 } ?: 0
        } else people.indexOfFirst { it.id == wantedPayer }.coerceAtLeast(0)
        payerSpinner.setSelection(payerIndex)
        if (isPayment) {
            groupSpinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p: android.widget.AdapterView<*>?, v: View?, pos: Int, id: Long) {
                    val o = options ?: return
                    val choices = payerChoices(o, o.groups.getOrNull(pos - 1)?.id)
                    if (choices.map { it.id } == users.map { it.id }) return
                    val keep = currentPayerId()
                    users = choices
                    payerSpinner.adapter = ArrayAdapter(
                        this@showAddToExpenseDialog, android.R.layout.simple_spinner_dropdown_item,
                        choices.map { it.name.ifBlank { "Someone" } }
                    )
                    val last = prefs.getString(KEY_LAST_PAYER, null)
                    val index = choices.indexOfFirst { it.id == keep }.takeIf { it >= 0 && payerTouched }
                        ?: choices.indexOfFirst { it.id != last }.takeIf { it >= 0 } ?: 0
                    payerSpinner.setSelection(index)
                }
                override fun onNothingSelected(p: android.widget.AdapterView<*>?) {}
            }
        }
        groupSpinner.isEnabled = true
        payerSpinner.isEnabled = true
        showNote(failedNote())
        sheet.positiveEnabled = true
    }

    fun applyLink(link: ExpenseLink) {
        currentLink = link
        setUpdateMode(link.linked) // the server's word beats what the phone remembered
        if (!link.linked) return
        // Never overwrite what was already typed (or typed before) while this was loading.
        if (items.text.isNullOrBlank() && !link.description.isNullOrBlank()) {
            items.setText(link.description)
            items.setSelection(items.text.length)
        }
        val opts = options ?: return // the lists use the link when they arrive
        if (job == null && !groupTouched) {
            val index = opts.groups.indexOfFirst { it.id == link.groupId }
            if (index >= 0) groupSpinner.setSelection(index + 1)
        }
        if (isPayment && job == null) kindGroup.check(if (link.borrowed) kindBorrowed.id else kindPayment.id)
        if (job == null && !payerTouched) {
            val index = users.indexOfFirst { it.id == link.payerId }
            if (index >= 0) payerSpinner.setSelection(index)
        }
    }

    fun load() {
        if (options == null) showNote("Connecting to Expense…") else showNote(failedNote())
        Thread {
            // Both questions go out together, so the wait is the slower one, not the sum.
            val linkBox = java.util.concurrent.atomic.AtomicReference<ExpenseLink?>(null)
            val linkThread = if (ids.size == 1 && currentLink == null) {
                Thread { linkBox.set(client.fetchExpenseLink(ids[0]).getOrNull()) }.also { it.start() }
            } else null
            val result = client.fetchExpenseOptions()
            linkThread?.join()
            runOnUiThread {
                if (!sheet.dialog.isShowing) return@runOnUiThread // closed while loading
                result.onSuccess {
                    linkBox.get()?.let { link -> currentLink = link }
                    applyOptions(it)
                    linkBox.get()?.let { link -> applyLink(link) }
                }.onFailure {
                    // With the saved lists the sheet is already usable: stay quiet. Without them, say why.
                    if (options == null) {
                        showNote("Could not reach Expense: " + friendlyExpenseError(it) + ". Tap to retry.") { load() }
                    }
                }
            }
        }.start()
    }

    // What the phone remembers is enough to say "Update" straight away; the server's answer confirms it.
    if (knownLink?.linked == true || ExpenseLinkedLogic.allLinked(ids, ExpenseLinkedCache.all(this))) setUpdateMode(true)
    knownLink?.let { applyLink(it) }
    cachedOptions?.let { applyOptions(it) } // ready to use right now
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


/**
 * Money received that is not for Splitwise (a cash deposit, income): sets the category to Other, which keeps it out
 * of Splitwise, and removes its amber dot. The credit stays in bank cash, so the true balance goes up by it.
 */
private fun MainActivity.setupNotSharedButton(dialogView: View, tx: Transaction, oracleId: String, onDone: () -> Unit) {
    val button = dialogView.findViewById<Button>(R.id.buttonNotShared)
    if (tx.transactionType != TransactionType.CREDIT) return
    button.visibility = View.VISIBLE
    button.setOnClickListener {
        button.isEnabled = false
        repository.updateTransactionCategory(tx.id, "OTHER")
        val updated = repository.getTransactionById(tx.id)
        val finish = {
            oracleExecutor.execute {
                val client = FinanceSyncClient(this)
                client.markExpenseHandled(oracleId, true)
                runOnUiThread {
                    loadOracleSummary()
                    refreshExpenseMissing()
                    loadTransactions()
                    onDone()
                    showSnack("Not shared: it now adds to your balance")
                }
            }
            Unit
        }
        if (updated != null) {
            FinanceSyncBridge.enqueueCategoryUpdate(this, updated) { _ -> finish() }
        } else {
            finish()
        }
    }
}
