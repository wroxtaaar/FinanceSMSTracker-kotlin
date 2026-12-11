package com.example.financesmstracker

import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Background work shared by the whole app. The screen used to create its own pair of executors every time it was
 * recreated (rotation, theme change, process restore) and never shut them down, so threads piled up. One
 * single-thread executor per kind of work, for the life of the process, keeps the same ordering guarantees.
 */
object AppExecutors {
    /** Server calls (ledger, Expense, Gmail pull). */
    val oracle: ExecutorService by lazy { Executors.newSingleThreadExecutor { r -> Thread(r, "oracle-io") } }

    /** Reading the SMS inbox, kept apart so a slow server never delays catching up on messages. */
    val sms: ExecutorService by lazy { Executors.newSingleThreadExecutor { r -> Thread(r, "sms-catchup") } }
}
