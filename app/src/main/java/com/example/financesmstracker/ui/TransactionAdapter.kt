package com.example.financesmstracker.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.RelativeSizeSpan
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.recyclerview.widget.RecyclerView
import com.example.financesmstracker.R
import com.example.financesmstracker.data.Transaction
import com.example.financesmstracker.integration.ExpenseMissingLogic
import com.example.financesmstracker.integration.FinanceSyncClient
import com.example.financesmstracker.parser.AccountType
import com.example.financesmstracker.AppTheme
import com.example.financesmstracker.parser.TransactionType
import com.example.financesmstracker.util.IndianMoney
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class TransactionAdapter(
    private var transactions: List<Transaction>,
    private val onClick: (Transaction) -> Unit
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    /** What the list shows: a [HomeFormat.DayHeader] before each day's transactions. */
    private var rows: List<Any> = build(transactions)

    private fun build(list: List<Transaction>): List<Any> {
        val now = System.currentTimeMillis()
        val out = ArrayList<Any>(list.size + 8)
        var i = 0
        while (i < list.size) {
            val label = HomeFormat.dayLabel(list[i].timestamp, now)
            var j = i
            while (j < list.size && HomeFormat.dayLabel(list[j].timestamp, now) == label) j++
            val day = list.subList(i, j)
            out.add(HomeFormat.DayHeader(label, HomeFormat.daySpendMinor(day)))
            out.addAll(day)
            i = j
        }
        return out
    }

    class HeaderViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val label: TextView = view.findViewById(R.id.textViewDayHeader)
        val total: TextView = view.findViewById(R.id.textViewDayTotal)
    }

    /** Local row id -> true when its background "Add to Expense" failed, false while it is still being sent. */
    private var pendingStates: Map<Long, Boolean> = emptyMap()

    fun setPending(states: Map<Long, Boolean>) {
        if (states == pendingStates) return
        pendingStates = states
        recomputeDots()
        notifyDataSetChanged()
    }

    /**
     * The small amber dot beside the payee of a transaction that should be in Expense and is not. Rows that are
     * already in Expense get nothing, so the list stays clean and the dots are exactly what is left to add.
     * [oracleIdResolver] gives a function from a row to the id the server knows it by (read once per refresh).
     */
    var oracleIdResolver: (() -> ((Transaction) -> String))? = null
    /** (when the server last answered, ids known to be in Expense already); lets a brand-new row show its dot at once. */
    var answerContext: (() -> Pair<Long, Set<String>>)? = null
    private var missingServerIds: Set<String> = emptySet()
    private var dotRows: Set<Long> = emptySet()

    /** When on, only the transactions with an amber dot are listed (tap the dot count in the first header to toggle). */
    private var onlyDotted = false

    private fun visibleTransactions(): List<Transaction> {
        if (onlyDotted && dotRows.isEmpty()) onlyDotted = false
        return if (onlyDotted) transactions.filter { it.id in dotRows } else transactions
    }

    private fun toggleOnlyDotted() {
        onlyDotted = !onlyDotted
        rows = build(visibleTransactions())
        notifyDataSetChanged()
    }

    fun setMissing(serverIds: Set<String>) {
        missingServerIds = serverIds
        recomputeDots()
        if (onlyDotted) rows = build(visibleTransactions())
        notifyDataSetChanged()
    }

    private fun recomputeDots() {
        val idOf = oracleIdResolver?.invoke() ?: return
        val fromServer = ExpenseMissingLogic.dotRows(
            transactions.map { it.id to idOf(it) }, missingServerIds, pendingStates.keys
        )
        val (answeredAt, linked) = answerContext?.invoke() ?: (Long.MAX_VALUE to emptySet())
        val fresh = ExpenseMissingLogic.newSinceAnswer(
            transactions.filter {
                it.amountPaise > 0 && it.transactionType != com.example.financesmstracker.parser.TransactionType.UNKNOWN &&
                    it.accountType != com.example.financesmstracker.parser.AccountType.UNKNOWN &&
                    !ExpenseMissingLogic.keptOutOfExpense(it.category, it.transactionType.name)
            }.map { Triple(it.id, idOf(it), it.timestamp) },
            answeredAt, System.currentTimeMillis(), linked, pendingStates.keys
        )
        dotRows = fromServer + fresh
    }

    /** Long-press selects rows (to send several to Expense as one expense); taps then toggle. */
    private val selected = linkedSetOf<Long>()
    var onSelectionChanged: (Int) -> Unit = {}

    fun selectedTransactions(): List<Transaction> = transactions.filter { it.id in selected }

    fun clearSelection() {
        if (selected.isEmpty()) return
        selected.clear()
        notifyDataSetChanged()
        onSelectionChanged(0)
    }

    private fun toggle(tx: Transaction) {
        if (!selected.remove(tx.id)) selected.add(tx.id)
        notifyDataSetChanged()
        onSelectionChanged(selected.size)
    }

    /** Rupee amounts Oracle holds for foreign spends, keyed by local row id. */
    private var foreignAmounts: Map<Long, FinanceSyncClient.ForeignAmountInfo> = emptyMap()

    fun setForeignAmounts(amounts: Map<Long, FinanceSyncClient.ForeignAmountInfo>) {
        foreignAmounts = amounts
        notifyDataSetChanged()
    }

    class TransactionViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val icon: TextView = view.findViewById(R.id.textViewCategoryIcon)
        val merchant: TextView = view.findViewById(R.id.textViewMerchant)
        val amount: TextView = view.findViewById(R.id.textViewAmount)
        val subtitle: TextView = view.findViewById(R.id.textViewPaymentMethod)
        val dateTime: TextView = view.findViewById(R.id.textViewDateTime)
        val reviewChip: TextView = view.findViewById(R.id.textViewReviewChip)
        val chipTextColor: Int = reviewChip.currentTextColor
        val divider: View = view.findViewById(R.id.divider)
        val dot: View = view.findViewById(R.id.viewCategoryDot)
        val expenseMissingDot: View = view.findViewById(R.id.viewExpenseMissingDot)
    }

    override fun getItemViewType(position: Int): Int = if (rows[position] is HomeFormat.DayHeader) 0 else 1

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == 0) {
            HeaderViewHolder(inflater.inflate(R.layout.item_day_header, parent, false))
        } else {
            TransactionViewHolder(inflater.inflate(R.layout.item_transaction, parent, false))
        }
    }

    /** Rows are flat on the page; only a long-press selection gets a soft tint. */
    private fun selectedBackground(context: Context): GradientDrawable {
        val radius = context.resources.displayMetrics.density * 12f
        return GradientDrawable().apply {
            setColor(0x337E57C2)
            cornerRadius = radius
        }
    }

    override fun onBindViewHolder(viewHolder: RecyclerView.ViewHolder, position: Int) {
        val row = rows[position]
        if (row is HomeFormat.DayHeader) {
            val header = viewHolder as HeaderViewHolder
            val context = header.itemView.context
            val muted = com.google.android.material.color.MaterialColors.getColor(
                context, com.google.android.material.R.attr.colorOnSurfaceVariant, Color.GRAY
            )
            val ink = com.google.android.material.color.MaterialColors.getColor(
                context, com.google.android.material.R.attr.colorOnSurface, Color.BLACK
            )
            when (AppTheme.current(context)) {
                AppTheme.CALM_TEAL -> {
                    header.label.text = row.label.uppercase()
                    header.label.textSize = 12f
                    header.label.letterSpacing = 0.04f
                    header.label.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    header.label.setTextColor(muted)
                }
                AppTheme.DARK_LEDGER -> {
                    header.label.text = row.label.uppercase()
                    header.label.textSize = 11f
                    header.label.letterSpacing = 0.08f
                    header.label.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    header.label.setTextColor(muted)
                }
                AppTheme.WARM_PAPER -> {
                    header.label.text = row.label
                    header.label.textSize = 18f
                    header.label.letterSpacing = 0f
                    header.label.typeface = Typeface.create("serif", Typeface.BOLD)
                    header.label.setTextColor(ink)
                }
            }
            // First header: how many transactions still carry the amber dot (not in the Expense app), wherever they are in the list.
            header.label.setOnClickListener(null)
            header.label.isClickable = false
            if (position == 0 && dotRows.isNotEmpty()) {
                val base = header.label.text.toString()
                val tail = "   ● ${dotRows.size}" + if (onlyDotted) "  ✕ show all" else "  ›"
                header.label.setOnClickListener { toggleOnlyDotted() }
                header.label.text = android.text.SpannableString(base + tail).apply {
                    setSpan(
                        android.text.style.ForegroundColorSpan(Color.parseColor("#E0A31E")),
                        base.length, base.length + tail.length, android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                }
            }
            header.total.text = if (row.spentMinor > 0) IndianMoney.signed(row.spentMinor, credit = false) else ""
            return
        }
        val holder = viewHolder as TransactionViewHolder
        val tx = row as Transaction

        val payee = HomeFormat.payeeOrNull(tx)
        holder.merchant.text = payee ?: "Unknown payee"
        holder.merchant.alpha = if (payee == null) 0.6f else 1f
        // The chip only shows the state of a background "Add to Expense": sending, or not added (needs the user).
        val pendingFailed = pendingStates[tx.id]
        if (pendingFailed == null) {
            holder.reviewChip.visibility = View.GONE
        } else {
            holder.reviewChip.visibility = View.VISIBLE
            holder.reviewChip.text = if (pendingFailed) "Not added · tap to fix" else "Adding to Expense…"
            holder.reviewChip.setTextColor(if (pendingFailed) Color.parseColor("#D64545") else holder.chipTextColor)
        }
        holder.icon.showCategoryBadge(tx.category)

        val credit = tx.transactionType == TransactionType.CREDIT
        val sign = if (credit) "+" else "-"
        val foreign = foreignAmounts[tx.id]
        if (foreign != null) {
            // Show what was actually charged in rupees, with the original
            // amount underneath. "≈" marks an estimate not yet made exact.
            val approx = if (foreign.exact) "" else "≈"
            val main = "${sign}${approx}₹" + IndianMoney.group(foreign.inrMinor)
            val original = String.format(
                Locale.US, "\n%s %.2f", foreign.origCurrency, foreign.origAmountMinor / 100.0
            )
            holder.amount.text = SpannableStringBuilder(main + original).apply {
                setSpan(RelativeSizeSpan(0.7f), main.length, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        } else if (tx.currency.equals("INR", ignoreCase = true)) {
            holder.amount.text = IndianMoney.signed(tx.amountPaise, credit)
        } else {
            holder.amount.text = String.format(
                Locale.US, "%s%s %,.2f", sign, tx.currency.uppercase(), tx.amountPaise / 100.0
            )
        }
        holder.amount.setTextColor(
            com.google.android.material.color.MaterialColors.getColor(
                holder.amount.context,
                if (credit) R.attr.creditColor else R.attr.debitColor,
                Color.parseColor(if (credit) "#2E9E5B" else "#D64545")
            )
        )

        val theme = AppTheme.current(holder.itemView.context)
        when (theme) {
            AppTheme.CALM_TEAL -> {
                holder.icon.visibility = View.VISIBLE
                holder.dot.visibility = View.GONE
                holder.amount.typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                holder.amount.textSize = 15f
            }
            AppTheme.DARK_LEDGER -> {
                holder.icon.visibility = View.GONE
                holder.dot.visibility = View.GONE // the coloured category dots were confusing next to the amber "not in Expense" dot
                holder.amount.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                holder.amount.textSize = 16f
            }
            AppTheme.WARM_PAPER -> {
                holder.icon.visibility = View.GONE
                holder.dot.visibility = View.GONE
                holder.amount.typeface = Typeface.create("serif", Typeface.BOLD)
                holder.amount.textSize = 17f
            }
        }

        // "Groceries · Axis ••9206 · Card": the source (SMS / e-mail) lives in the details.
        val category = HomeFormat.sentenceCase(tx.category ?: "OTHER")
        val account = listOfNotNull(
            HomeFormat.bankLabel(tx.bank),
            tx.accountLastFour?.takeIf { it.isNotBlank() }?.let { "••$it" }
        ).joinToString(" ")
        val how = if (tx.accountType == AccountType.CREDIT_CARD) "Card" else HomeFormat.sentenceCase(tx.paymentMethod.name)
        holder.subtitle.text = listOf(category, account.takeIf { it.isNotBlank() }, how)
            .filterNotNull().joinToString(" · ")

        val timeText = SimpleDateFormat("hh:mm a", Locale.getDefault()).format(Date(tx.timestamp))
        holder.dateTime.text = timeText
        if (tx.id in dotRows) {
            holder.expenseMissingDot.visibility = View.VISIBLE
            holder.expenseMissingDot.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#E0A31E"))
            }
            holder.expenseMissingDot.contentDescription = "Not in Expense yet"
        } else {
            holder.expenseMissingDot.visibility = View.GONE
            holder.expenseMissingDot.contentDescription = null
        }

        val last = position == rows.size - 1 || rows[position + 1] !is Transaction
        // Calm Teal rows are borderless; Dark Ledger and Warm Paper separate rows with a hairline.
        holder.divider.visibility =
            if (last || theme == AppTheme.CALM_TEAL) View.GONE else View.VISIBLE
        // Rows sit flat on the page, so their content lines up with the hero and shortcuts above.
        (holder.itemView as ViewGroup).getChildAt(0).let { content ->
            content.setPadding(0, content.paddingTop, 0, content.paddingBottom)
        }
        holder.itemView.background =
            if (tx.id in selected) selectedBackground(holder.itemView.context) else null

        holder.itemView.setOnClickListener { if (selected.isEmpty()) onClick(tx) else toggle(tx) }
        holder.itemView.setOnLongClickListener { toggle(tx); true }
    }

    override fun getItemCount(): Int = rows.size

    fun updateData(newTransactions: List<Transaction>) {
        transactions = newTransactions
        recomputeDots()
        rows = build(visibleTransactions())
        val ids = newTransactions.map { it.id }.toSet()
        if (selected.retainAll(ids)) onSelectionChanged(selected.size)
        notifyDataSetChanged()
    }
}
