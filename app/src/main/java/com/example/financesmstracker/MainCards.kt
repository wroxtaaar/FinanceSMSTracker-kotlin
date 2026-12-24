package com.example.financesmstracker

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import com.example.financesmstracker.integration.OracleAccount
import com.example.financesmstracker.ui.CardBills
import com.example.financesmstracker.ui.HomeFormat
import com.google.android.material.color.MaterialColors

/** Settings: show a card's remaining limit (default) or what is outstanding. The percentage is always used. */
internal fun MainActivity.showRemainingLimit(): Boolean =
    getSharedPreferences("card_display", Context.MODE_PRIVATE).getBoolean("show_remaining", true)

/**
 * A card tile can override the Settings choice for itself: long press it and pick remaining limit, outstanding, or
 * "follow Settings". The override is stored per card group (a shared limit is one group).
 */
private fun MainActivity.cardDisplayPrefs() = getSharedPreferences("card_display_overrides", Context.MODE_PRIVATE)

private fun MainActivity.showRemainingFor(groupKey: String): Boolean =
    HomeFormat.showRemaining(cardDisplayPrefs().getString(groupKey, null), showRemainingLimit())

private fun MainActivity.chooseCardDisplay(groupKey: String, title: String) {
    val choices = arrayOf("Remaining limit", "Outstanding balance", "Follow Settings (all cards)")
    val values = arrayOf(HomeFormat.DISPLAY_REMAINING, HomeFormat.DISPLAY_OUTSTANDING, null)
    val current = values.indexOf(cardDisplayPrefs().getString(groupKey, null)).coerceAtLeast(0)
    com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
        .setTitle("Show on $title")
        .setSingleChoiceItems(choices, current) { dialog, which ->
            cardDisplayPrefs().edit().apply {
                values[which]?.let { putString(groupKey, it) } ?: remove(groupKey)
            }.apply()
            dialog.dismiss()
            renderCardCarousel()
        }
        .setNegativeButton("Cancel", null)
        .show()
}

/** Bill / Active spend / EMI-held limit of one limit group (cards that share a limit are one group). */
internal fun MainActivity.billsOf(group: List<OracleAccount>, meta: CardMeta): CardBills {
    val available = meta.availableMinor(group.first().id, group.sumOf { it.balanceMinor })
    val limit = meta.limitMinor(group.first().id)
    return CardBills.of(
        group.map { it.billBalanceMinor }, group.map { it.balanceMinor },
        if (limit > 0 && available != null) (limit - available).coerceAtLeast(0L) else null
    )
}

/** The home line under the stats: what is still due across ALL cards, so nobody adds the cards up by hand. */
internal fun MainActivity.renderCardBillTotals() {
    val meta = cardMeta()
    val groups = cardAccounts.groupBy { meta.groupOf(it.id) ?: it.id }.values
    val total = groups.map { billsOf(it, meta) }.fold(CardBills(0, 0, 0), CardBills::plus)
    val now = System.currentTimeMillis()
    val nextDue = cardAccounts
        .filter { it.billBalanceMinor > 0 && meta.dueDay(it.id) in 1..31 }
        .minOfOrNull { HomeFormat.daysUntilDue(meta.dueDay(it.id), now) }
    fun show(view: TextView, text: String?) {
        view.text = text.orEmpty()
        view.visibility = if (text.isNullOrEmpty()) View.GONE else View.VISIBLE
    }
    show(textViewBillsDue, if (total.billMinor > 0) formatMinor(total.billMinor) else null)
    show(textViewBillsWhen, if (total.billMinor > 0) nextDue?.let { HomeFormat.dueLabel(it) } else null)
    show(textViewBillsActive, if (total.activeMinor > 0) "Active spend ${formatMinor(total.activeMinor)}" else null)
    show(textViewBillsEmi, if (total.emiHeldMinor > 0) "EMIs ${formatMinor(total.emiHeldMinor)}" else null)
    billsPanel.visibility =
        if (total.billMinor > 0 || total.activeMinor > 0 || total.emiHeldMinor > 0) View.VISIBLE else View.GONE
}

internal fun MainActivity.cardMeta() = CardMeta(getSharedPreferences("card_meta", Context.MODE_PRIVATE))

/**
 * A swipeable strip of limit / due-date tiles above the transaction list, so you do not have to open the
 * Cards sheet to see them. Cards that share one limit appear as ONE tile. Cards with neither a limit nor a due
 * day set stay out of it.
 */
internal fun MainActivity.renderCardCarousel() {
    renderCardBillTotals()
    val meta = cardMeta()
    val groups = cardAccounts
        .groupBy { meta.groupOf(it.id) ?: it.id }
        .values
        .filter { group -> meta.limitMinor(group.first().id) > 0 || group.any { meta.dueDay(it.id) > 0 } }
        // Biggest bill first, then the most outstanding.
        .sortedWith(
            compareByDescending<List<OracleAccount>> { group -> group.sumOf { it.billBalanceMinor.coerceAtLeast(0L) } }
                .thenByDescending { group -> group.sumOf { it.balanceMinor } }
        )

    cardsRow.removeAllViews()
    if (groups.isEmpty()) {
        cardsScroll.visibility = View.GONE
        return
    }
    cardsScroll.visibility = View.VISIBLE
    val now = System.currentTimeMillis()
    groups.forEach { group ->
        cardsRow.addView(
            homeCardTile(group, meta, now),
            LinearLayout.LayoutParams(dp(264), LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(8) }
        )
    }
}

private fun MainActivity.homeCardTile(group: List<OracleAccount>, meta: CardMeta, now: Long): View {
    val first = group.first()
    val shared = group.size > 1
    val groupKey = meta.groupOf(first.id) ?: first.id
    val showRemaining = showRemainingFor(groupKey)
    val limit = meta.limitMinor(first.id)
    val outstanding = group.sumOf { it.balanceMinor.coerceAtLeast(0L) }
    val available = meta.availableMinor(first.id, group.sumOf { it.balanceMinor })

    val usedPercent: Int
    val usage: String
    if (limit > 0 && available != null) {
        val used = (limit - available).coerceAtLeast(0L)
        usedPercent = HomeFormat.utilisationPercent(used, limit)
        // "Outstanding" is what is owed (Bill + Active spend); EMIs hold part of the limit but are not outstanding.
        usage = HomeFormat.limitLine(
            formatMinor(billsOf(group, meta).outstandingMinor), formatMinor(limit), usedPercent,
            formatMinor(available.coerceAtLeast(0L)), showRemaining
        )
    } else if (limit > 0) {
        usedPercent = HomeFormat.utilisationPercent(outstanding, limit)
        usage = HomeFormat.limitLine(
            formatMinor(outstanding), formatMinor(limit), usedPercent, formatMinor((limit - outstanding).coerceAtLeast(0L)),
            showRemaining
        )
    } else {
        usedPercent = 0
        usage = "${formatMinor(outstanding)} outstanding"
    }

    val title = if (shared) {
        val banks = group.mapNotNull { HomeFormat.bankLabel(it.bank ?: it.name.trim().substringBefore(' ')) }.distinct()
        (if (banks.isEmpty()) "Shared" else banks.joinToString(" + ")) + " · " + group.joinToString(" + ") { it.last4?.let { l -> "••$l" } ?: displayAccountName(it.name) }
    } else {
        displayAccountName(first.name) + (first.last4?.let { "  ••$it" } ?: "")
    }

    // The nearest due date: the earliest among cards that still owe a bill, else just the first due day set.
    val withDue = group.filter { meta.dueDay(it.id) in 1..31 }
    val pending = withDue
        .filter { it.billBalanceMinor > 0 }
        .map { it to HomeFormat.daysUntilDue(meta.dueDay(it.id), now) }
        .minByOrNull { it.second }
    // Nothing to pay, so no due date.
    val dueText: String? = pending?.let { HomeFormat.dueLabel(it.second) }
    val urgent = pending != null && HomeFormat.dueIsUrgent(pending.second)
    val bills = billsOf(group, meta)
    val billLine = bills.line { formatMinor(it) }

    val level = HomeFormat.limitLevel(usedPercent)
    val barColor = limitLevelColor(level)
        ?: MaterialColors.getColor(this, com.google.android.material.R.attr.colorPrimary, Color.CYAN)

    val built = tile {
        isClickable = true
        setOnClickListener { loadOracleAccountsForManualEdit("CREDIT_CARD") }
        setOnLongClickListener { chooseCardDisplay(groupKey, title); true }

        addView(LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(TextView(context).apply {
                text = title
                textSize = 13f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setTypeface(typeface, Typeface.BOLD)
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            if (dueText != null) {
                addView(TextView(context).apply {
                    text = dueText
                    textSize = 12f
                    setTypeface(typeface, Typeface.BOLD)
                    tag = "due"
                    setTextColor(if (urgent) Color.parseColor("#D64545") else Color.parseColor("#E08A1E"))
                }, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = dp(8) })
            }
        })
        if (limit > 0) {
            addView(ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 100
                // Solid = the Bill (due on the due date); lighter = everything used of the limit (Active spend and EMIs).
                progress = HomeFormat.utilisationPercent(bills.billMinor, limit)
                secondaryProgress = usedPercent
                progressTintList = ColorStateList.valueOf(barColor)
                secondaryProgressTintList = ColorStateList.valueOf(Color.argb(0x99, Color.red(barColor), Color.green(barColor), Color.blue(barColor)))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, dp(6)
                ).apply { topMargin = dp(8) }
            })
        }
        billLine?.let { addView(caption(it).apply { setPadding(0, dp(4), 0, 0); setTypeface(typeface, Typeface.BOLD) }) }
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(2), 0, 0)
            addView(caption(usage).apply {
                // The remaining amount itself takes the warning colour, so it reads at a glance.
                val color = limitLevelColor(level)
                val end = usage.indexOf(" left of ")
                if (limit > 0 && color != null && end > 0) {
                    text = android.text.SpannableString(usage).apply {
                        setSpan(android.text.style.ForegroundColorSpan(color), 0, end, android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                        setSpan(android.text.style.StyleSpan(Typeface.BOLD), 0, end, android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                }
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            if (limit > 0 && level > 0) addView(limitChip(this@homeCardTile, usedPercent, level))
        })
    }
    AppTheme.styleCardTile(built)
    return built
}

/** Colour for how little of the limit is left; null while there is plenty. */
internal fun limitLevelColor(level: Int): Int? = when (level) {
    1 -> Color.parseColor("#F2A33A")
    2 -> Color.parseColor("#FF7043")
    3 -> Color.parseColor("#FF4D4D")
    else -> null
}

/** A small pill such as "8% left" tinted with the limit's warning colour. */
internal fun limitChip(activity: MainActivity, usedPercent: Int, level: Int): TextView {
    val color = limitLevelColor(level) ?: Color.GRAY
    return TextView(activity).apply {
        text = "${(100 - usedPercent).coerceAtLeast(0)}% left"
        textSize = 11f
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(color)
        setPadding(activity.dp(8), activity.dp(2), activity.dp(8), activity.dp(2))
        background = android.graphics.drawable.GradientDrawable().apply {
            cornerRadius = activity.dp(10).toFloat()
            setColor(Color.argb(0x33, Color.red(color), Color.green(color), Color.blue(color)))
        }
    }
}
