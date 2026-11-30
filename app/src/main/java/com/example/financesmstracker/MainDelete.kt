package com.example.financesmstracker

import android.content.res.ColorStateList
import android.graphics.Color
import android.widget.ImageButton
import com.example.financesmstracker.data.Transaction
import com.example.financesmstracker.integration.FinanceSyncBridge
import com.example.financesmstracker.ui.DeleteText
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/** The trash button in the selection bar: delete every selected transaction after one confirmation. */
internal fun MainActivity.setupMultiDelete() {
    val button = findViewById<ImageButton>(R.id.selectionDelete)
    button.imageTintList = ColorStateList.valueOf(Color.parseColor("#D64545"))
    button.setOnClickListener {
        val chosen = adapter.selectedTransactions()
        if (chosen.isEmpty()) return@setOnClickListener
        val total = chosen.sumOf { it.amountPaise }
        MaterialAlertDialogBuilder(this)
            .setTitle(DeleteText.title(chosen.size))
            .setMessage(DeleteText.message(chosen.size, formatMinor(total)))
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Delete") { _, _ -> deleteTransactions(chosen) }
            .show()
    }
}

/** The same removal as the single "Delete transaction" button, once per row, with one refresh at the end. */
private fun MainActivity.deleteTransactions(chosen: List<Transaction>) {
    var deleted = 0
    chosen.forEach { tx ->
        if (repository.voidTransaction(tx.id) > 0) {
            FinanceSyncBridge.enqueueVoidedTransaction(this, tx.id)
            deleted++
        }
    }
    adapter.clearSelection()
    loadTransactions()
    showSnack(DeleteText.result(deleted, chosen.size - deleted))
}
