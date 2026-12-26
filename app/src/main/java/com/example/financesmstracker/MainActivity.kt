package com.example.financesmstracker

import android.Manifest
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Bundle
import android.provider.Settings
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.LayoutInflater
import android.view.View
import android.text.InputType
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.Spinner
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import com.example.financesmstracker.categorizer.CategoryMemoryKey
import com.example.financesmstracker.data.FinanceDatabaseHelper
import com.example.financesmstracker.data.Transaction
import com.example.financesmstracker.data.TransactionRepository
import com.example.financesmstracker.parser.ParserResult
import com.example.financesmstracker.parser.TransactionType
import com.example.financesmstracker.receiver.SmsReceiver
import com.example.financesmstracker.gmail.NotificationAccessHelper
import com.example.financesmstracker.ui.TransactionAdapter

import com.example.financesmstracker.integration.FinanceSyncClient
import com.example.financesmstracker.integration.FinanceSyncBridge
import com.example.financesmstracker.integration.OracleIds
import com.example.financesmstracker.integration.SyncSettings
import com.example.financesmstracker.integration.EmiNote
import com.example.financesmstracker.integration.EmiReservation
import com.example.financesmstracker.integration.OracleLedgerSummary
import com.example.financesmstracker.integration.OracleAccount
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    internal lateinit var dbHelper: FinanceDatabaseHelper
    internal lateinit var repository: TransactionRepository
    internal lateinit var adapter: TransactionAdapter
    internal lateinit var recyclerView: RecyclerView
    internal lateinit var textViewEmpty: TextView
    internal lateinit var textViewNotificationStatus: TextView
    internal lateinit var buttonOpenNotificationSettings: Button
    internal lateinit var textViewOracleStatus: TextView
    internal lateinit var textViewTrueAvailable: TextView
    internal lateinit var textViewBankCash: TextView
    internal lateinit var textViewCardOutstanding: TextView
    internal lateinit var textViewSplitwiseReceivable: TextView
    internal lateinit var textViewSplitwiseDifference: TextView
    internal lateinit var textViewEmiNote: TextView
    internal lateinit var billsPanel: View
    internal lateinit var textViewBillsDue: TextView
    internal lateinit var textViewBillsWhen: TextView
    internal lateinit var textViewBillsActive: TextView
    internal lateinit var textViewBillsEmi: TextView
    internal lateinit var buttonOracleSettings: Button
    internal lateinit var buttonGmailSync: Button
    internal lateinit var gmailSyncStatus: View
    internal lateinit var buttonReviewReconcile: Button
    internal lateinit var buttonEditSplitwise: Button
    internal lateinit var buttonEditBankAccounts: Button
    internal lateinit var buttonEditCreditCards: Button
    internal lateinit var buttonClearLocalHistory: Button
    internal lateinit var buttonRestoreHistory: Button
    internal lateinit var swipeRefresh: SwipeRefreshLayout
    internal lateinit var cardsScroll: HorizontalScrollView
    internal lateinit var cardsRow: LinearLayout

    /** Credit cards from Oracle, for the limit / due-date tiles on the home screen. */
    internal var cardAccounts: List<OracleAccount> = emptyList()

    internal val oracleExecutor get() = AppExecutors.oracle
    private val smsExecutor get() = AppExecutors.sms

    internal val localHistoryPrefs by lazy {
        getSharedPreferences("local_history_state", Context.MODE_PRIVATE)
    }

    internal val categories = com.example.financesmstracker.data.TransactionCategories.debit

    internal val creditCategories = com.example.financesmstracker.data.TransactionCategories.credit

    internal val transactionDataChangedReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == SmsReceiver.ACTION_TRANSACTION_DATA_CHANGED) {
                loadTransactions()
                loadOracleSummary()
                refreshExpenseMissingSoon()
            }
        }
    }

    private val readSmsLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) catchUpMissedSms(report = true)
        }

    /** Reads the SMS inbox for messages the live receiver missed; saving is idempotent, so this is cheap to repeat. */
    private fun catchUpMissedSms(report: Boolean = false) {
        if (!com.example.financesmstracker.receiver.SmsInboxCatchUp.hasPermission(this)) {
            if (report) {
                Toast.makeText(this, "Allow reading SMS so missed messages can be found", Toast.LENGTH_LONG).show()
                readSmsLauncher.launch(Manifest.permission.READ_SMS)
            }
            return
        }
        val app = applicationContext
        // Its own thread: the shared network thread can be busy for a long time, and a bank SMS should not wait.
        smsExecutor.execute {
            val result = com.example.financesmstracker.receiver.SmsInboxCatchUp.run(app, full = true)
            runOnUiThread {
                if (result.examined > 0) loadTransactions()
                if (report) Toast.makeText(
                    this,
                    if (result.error != null) "SMS check failed: ${result.error}"
                    else "Read ${result.inboxRows} messages from the last 4 days; ${result.examined} from banks, " +
                        "${result.added} new. Newest: ${result.newest ?: "none"}. See Logs for what happened to each.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    /** Settings: look through the SMS inbox right now and say what was found. */
    internal fun checkSmsNow() = catchUpMissedSms(report = true)

    internal val requestPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { isGranted ->
            if (isGranted) {
                Toast.makeText(
                    this,
                    "SMS Permission Granted",
                    Toast.LENGTH_SHORT
                ).show()
                if (!com.example.financesmstracker.receiver.SmsInboxCatchUp.hasPermission(this)) {
                    readSmsAsked = true
                    readSmsLauncher.launch(Manifest.permission.READ_SMS)
                }
            } else {
                Toast.makeText(
                    this,
                    "SMS Permission Denied. Cannot receive transaction SMS.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        AppTheme.apply(this)
        super.onCreate(savedInstanceState)

        AppTheme.edgeToEdge(this)
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 4410)
        setContentView(R.layout.activity_main)
        AppTheme.styleHome(this)
        AppTheme.setupQuickActions(this)
        AppTheme.setupHeroTiles(this)

        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.main)) { v, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            // Keep the side margin from the layout (20dp) on top of the system bars.
            val side = (20 * resources.displayMetrics.density).toInt()

            v.setPadding(
                systemBars.left + side,
                systemBars.top,
                systemBars.right + side,
                systemBars.bottom
            )

            insets
        }

        dbHelper = FinanceDatabaseHelper(this)
        repository = TransactionRepository(dbHelper, this)

        recyclerView = findViewById(R.id.recyclerViewTransactions)
        swipeRefresh = findViewById(R.id.swipeRefresh)
        cardsScroll = findViewById(R.id.cardsScroll)
        cardsRow = findViewById(R.id.cardsRow)
        swipeRefresh.setOnRefreshListener { refreshAll() }
        textViewEmpty = findViewById(R.id.textViewEmpty)
        textViewNotificationStatus = findViewById(R.id.textViewNotificationStatus)
        buttonOpenNotificationSettings = findViewById(R.id.buttonOpenNotificationSettings)
        textViewOracleStatus = findViewById(R.id.textViewOracleStatus)
        textViewTrueAvailable = findViewById(R.id.textViewTrueAvailable)
        textViewBankCash = findViewById(R.id.textViewBankCash)
        textViewCardOutstanding = findViewById(R.id.textViewCardOutstanding)
        textViewSplitwiseReceivable = findViewById(R.id.textViewSplitwiseReceivable)
        textViewSplitwiseDifference = findViewById(R.id.textViewSplitwiseDifference)
        renderSplitwiseDifference() // show the last known comparison immediately, before any refresh
        textViewEmiNote = findViewById(R.id.textViewEmiNote)
        billsPanel = findViewById(R.id.billsPanel)
        textViewBillsDue = findViewById(R.id.textViewBillsDue)
        textViewBillsWhen = findViewById(R.id.textViewBillsWhen)
        textViewBillsActive = findViewById(R.id.textViewBillsActive)
        textViewBillsEmi = findViewById(R.id.textViewBillsEmi)
        buttonOracleSettings = findViewById(R.id.buttonOracleSettings)
        buttonGmailSync = findViewById(R.id.buttonGmailSync)
        gmailSyncStatus = findViewById(R.id.gmailSyncStatus)
        buttonReviewReconcile = findViewById(R.id.buttonReviewReconcile)
        findViewById<Button>(R.id.buttonSmsLog).setOnClickListener { showSmsHandlingLog() }
        buttonEditSplitwise = findViewById(R.id.buttonEditSplitwise)
        buttonEditBankAccounts = findViewById(R.id.buttonEditBankAccounts)
        buttonEditCreditCards = findViewById(R.id.buttonEditCreditCards)
        buttonClearLocalHistory = findViewById(R.id.buttonClearLocalHistory)
        buttonRestoreHistory = findViewById(R.id.buttonRestoreHistory)
        buttonRestoreHistory.setOnClickListener { restoreHistoryFromServer() }
        setupMoreMenu()

        buttonEditSplitwise.setOnClickListener {
            showSplitwiseGroupsSheet()
        }

        buttonEditBankAccounts.setOnClickListener {
            loadOracleAccountsForManualEdit("BANK_ACCOUNT")
        }

        buttonEditCreditCards.setOnClickListener {
            loadOracleAccountsForManualEdit("CREDIT_CARD")
        }

        buttonOracleSettings.setOnClickListener {
            showOracleSettingsDialog()
        }

        buttonGmailSync.isEnabled = true
        buttonGmailSync.text = "Sync Gmail"
        buttonGmailSync.setOnClickListener {
            com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
                .setTitle("Sync Gmail?")
                .setMessage("Quick sync looks at the last 2 days of bank e-mail and takes a few seconds. Deep scan goes back 30 days and can take a while.")
                .setNegativeButton("Cancel", null)
                .setNeutralButton("Deep scan (30 days)") { _, _ -> triggerManualGmailSync(deep = true) }
                .setPositiveButton("Quick sync") { _, _ -> triggerManualGmailSync() }
                .show()
        }

        buttonReviewReconcile.setOnClickListener {
            startActivity(Intent(this, ReviewActivity::class.java))
        }

        buttonClearLocalHistory.setOnClickListener {
            showClearLocalHistoryDialog()
        }

        recyclerView.layoutManager = LinearLayoutManager(this)

        adapter = TransactionAdapter(emptyList()) { transaction ->
            showTransactionDetailDialog(transaction)
        }

        recyclerView.adapter = adapter
        setupExpenseSelection()
        setupExpenseQueue()
        setupExpenseDots()
        setupMultiDelete()

        buttonOpenNotificationSettings.setOnClickListener {
            val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
            startActivity(intent)
        }

        checkAndRequestSmsPermission()
    }

    override fun onStart() {
        super.onStart()

        ContextCompat.registerReceiver(
            this,
            transactionDataChangedReceiver,
            IntentFilter(SmsReceiver.ACTION_TRANSACTION_DATA_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    override fun onStop() {
        super.onStop()
        unregisterReceiver(transactionDataChangedReceiver)
    }

    override fun onResume() {
        super.onResume()
        resumeExpenseQueue()
        repairHistoryOnce()
        fillMissingPayeesFromServer()
        catchUpMissedSms()
        com.example.financesmstracker.receiver.SmsInboxWatcher.start(this)
        com.example.financesmstracker.receiver.SmsInboxWatcher.scheduleBackup(this)
        // Pull what the server already knows (Gmail alerts) so a spend the phone never got as SMS still shows up,
        // without tapping Sync Gmail. At most once a minute.
        val nowMs = System.currentTimeMillis()
        if (nowMs - lastServerPullAt > 60_000L) {
            lastServerPullAt = nowMs
            syncOracleGmailTransactions()
        }

        // onResume is also the recovery point for duplicate rows that were
        // already stored before the current reference-aware matcher shipped.
        // repairCanonicalDuplicates() is idempotent: after the first pass it
        // has nothing left to change, while any repaired IDs are propagated
        // to Oracle as voids.
        loadTransactions()
        updateNotificationAccessStatus()
        loadOracleSummary()
        // Something may have just been added in the Expense app: look right away, then keep looking while open.
        refreshExpenseTotalQuietly(gapMs = 5_000L)
        refreshExpenseMissing()
        totalPoll.removeCallbacks(totalPollTask)
        totalPoll.postDelayed(totalPollTask, 15_000L)
        AppUpdateChecker.onAvailableChanged = { refreshUpdateButton() }
        refreshUpdateButton()
        AppUpdateChecker.check(this)
        updatePoll.removeCallbacks(updatePollTask)
        updatePoll.postDelayed(updatePollTask, 2 * 60_000L)
    }

    // While the app is open, look for a new build every couple of minutes so the Update button appears by itself.
    private val updatePoll = android.os.Handler(android.os.Looper.getMainLooper())
    private val updatePollTask = object : Runnable {
        override fun run() {
            AppUpdateChecker.check(this@MainActivity)
            refreshExpenseMissing() // also catches entries deleted inside the Expense app
            updatePoll.postDelayed(this, 2 * 60_000L)
        }
    }

    private val totalPoll = android.os.Handler(android.os.Looper.getMainLooper())
    private val totalPollTask = object : Runnable {
        override fun run() {
            refreshExpenseTotalQuietly(gapMs = 10_000L)
            totalPoll.postDelayed(this, 15_000L)
        }
    }

    override fun onPause() {
        super.onPause()
        updatePoll.removeCallbacks(updatePollTask)
        totalPoll.removeCallbacks(totalPollTask)
    }

    private fun refreshUpdateButton() {
        val button = findViewById<TextView>(R.id.buttonUpdateTop) ?: return
        val release = AppUpdateChecker.available
        // A yellow, outlined pill with an arrow icon so it cannot be missed.
        val red = Color.parseColor("#FFC93C")
        val d = resources.displayMetrics.density
        button.setTextColor(red)
        button.background = android.graphics.drawable.GradientDrawable().apply {
            cornerRadius = 18 * d
            setColor(Color.argb(46, 255, 201, 60))
            setStroke((1.5f * d).toInt(), red)
        }
        androidx.core.content.ContextCompat.getDrawable(this, R.drawable.ic_update)?.mutate()?.let { icon ->
            icon.setTint(red)
            icon.setBounds(0, 0, (18 * d).toInt(), (18 * d).toInt())
            button.setCompoundDrawables(icon, null, null, null)
        }
        button.visibility = if (release != null) View.VISIBLE else View.GONE
        button.setOnClickListener { AppUpdateChecker.installAvailable(this) }
    }

    internal fun updateReviewCount() {
        val count =
            repository.getUnresolvedEvidenceCount() +
            repository.getUnresolvedUnrecognizedSmsCount()

        buttonReviewReconcile.text = if (count > 0) {
            "Review ($count)"
        } else {
            "Review"
        }
        // The count is the badge: it shows on the always-visible More button, in red.
        val more = findViewById<Button>(R.id.buttonMore)
        more.text = if (count > 0) "More ($count)" else "More"
        AppTheme.setMoreBadge(this, count)
        more.setTextColor(
            if (count > 0) Color.parseColor("#D64545")
            else com.google.android.material.color.MaterialColors.getColor(more, com.google.android.material.R.attr.colorOnSecondaryContainer)
        )
    }

    /** Pull-to-refresh: reload the list and the ledger only. Gmail sync stays under More > Sync Gmail. */
    internal fun refreshAll() {
        loadTransactions()
        loadOracleSummary { swipeRefresh.isRefreshing = false }
    }

    internal fun loadOracleSummary(onDone: () -> Unit = {}) {
        // Availability first: show the last known figures at once, then refresh in the background.
        val cachedClient = FinanceSyncClient(this)
        val cachedSummary = cachedClient.cachedSummary()
        if (cachedSummary != null) {
            renderOracleSummary(cachedSummary)
            textViewOracleStatus.text = "Oracle ledger: Updating..."
        } else {
            textViewOracleStatus.text = "Oracle ledger: Loading..."
        }
        if (cardAccounts.isEmpty()) {
            cachedClient.cachedAccounts()?.let { cached ->
                cardAccounts = cached.filter { it.accountType == "CREDIT_CARD" }
                renderCardCarousel()
            }
        }

        oracleExecutor.execute {
            val client = FinanceSyncClient(this@MainActivity)
            val result = client.fetchSummary()
            val accounts = if (result.isSuccess) client.fetchAccounts().getOrNull() else null

            runOnUiThread {
                result.onSuccess { summary ->
                    renderOracleSummary(summary)
                    refreshForeignAmounts()
                }.onFailure { error ->
                    textViewOracleStatus.text = if (cachedSummary != null) "Oracle ledger: Offline - showing last saved figures"
                    else "Oracle ledger: " + (error.message ?: "Unavailable")
                }
                if (accounts != null) {
                    cardAccounts = accounts.filter { it.accountType == "CREDIT_CARD" }
                    renderCardCarousel()
                }
                onDone()
            }
        }
    }

    internal fun renderOracleSummary(summary: OracleLedgerSummary) {
        textViewOracleStatus.text = "Oracle ledger: Connected"
        textViewTrueAvailable.text = formatMinor(summary.trueAvailableMinor)
        textViewBankCash.text = formatMinor(summary.bankCashMinor)
        textViewSplitwiseReceivable.text = formatMinor(summary.splitwiseReceivableMinor)
        getSharedPreferences("splitwise_comparison", Context.MODE_PRIVATE).edit()
            .putLong("finance_amount_minor", summary.splitwiseReceivableMinor).apply()
        renderSplitwiseDifference()
        textViewCardOutstanding.text = formatMinor(summary.creditCardOutstandingMinor)
        renderEmiNote(summary.emiReservations)
    }

    /** Compare locally cached receivable totals; equal or unavailable values show nothing. */
    internal fun renderSplitwiseDifference() {
        val prefs = getSharedPreferences("splitwise_comparison", Context.MODE_PRIVATE)
        val financeAmount = prefs.getLong("finance_amount_minor", Long.MIN_VALUE)
        val expenseAmount = FinanceSyncClient(this).cachedExpenseAppTotalMinor()
        if (financeAmount == Long.MIN_VALUE || expenseAmount == null) {
            textViewSplitwiseDifference.visibility = View.GONE
            return
        }
        val difference = financeAmount - expenseAmount
        if (difference == 0L) {
            textViewSplitwiseDifference.text = ""
            textViewSplitwiseDifference.visibility = View.GONE
            return
        }
        val higher = difference > 0L
        val amount = kotlin.math.abs(difference)
        textViewSplitwiseDifference.text = if (higher) "▲" else "▼"
        textViewSplitwiseDifference.setTextColor(Color.parseColor(if (higher) "#2E9E5B" else "#D64545"))
        val checkedAt = FinanceSyncClient(this).expenseCheckedAtMillis()
        // Unknown (0) is not "old": only a value known to be over half an hour old is dimmed.
        val stale = checkedAt > 0L && System.currentTimeMillis() - checkedAt > 30 * 60_000L
        textViewSplitwiseDifference.alpha = if (stale) 0.5f else 1f
        textViewSplitwiseDifference.contentDescription =
            (if (higher) "Finance app is higher by " else "Finance app is lower by ") + formatMinor(amount) +
                (if (stale) ". Expense app last checked over 30 minutes ago" else "")
        textViewSplitwiseDifference.visibility = View.VISIBLE
    }

    /** A quiet line for loan EMIs still to be debited; the low-balance warning is the only emphasis. */
    private fun renderEmiNote(reservations: List<EmiReservation>) {
        if (reservations.isEmpty()) {
            textViewEmiNote.visibility = View.GONE
            return
        }
        textViewEmiNote.text = EmiNote.format(reservations) { formatMinor(it) }
        textViewEmiNote.visibility = View.VISIBLE
    }

    private fun statusPill(dotColor: Int, label: String): CharSequence =
        SpannableString("● $label").apply {
            setSpan(ForegroundColorSpan(dotColor), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }

    internal fun updateNotificationAccessStatus() {
        val granted = NotificationAccessHelper.isNotificationAccessGranted(this)
        val connected = NotificationAccessHelper.isListenerConnected(this)
        if (granted && connected) {
            val lastTitle = NotificationAccessHelper.lastGmailNotificationTitle(this)
            val detail = if (NotificationAccessHelper.lastGmailNotificationAt(this) > 0L) {
                "Last Gmail alert: " + lastTitle.ifBlank { "received" }
            } else {
                "No Gmail alert received yet"
            }
            textViewNotificationStatus.visibility = View.GONE // all fine: show nothing; the pill appears only when something is wrong
            textViewNotificationStatus.text = statusPill(Color.parseColor("#2E9E5B"), "Alerts on")
            textViewNotificationStatus.setOnClickListener {
                Toast.makeText(this, "Bank/card notification trigger is on. $detail", Toast.LENGTH_LONG).show()
            }
            buttonOpenNotificationSettings.visibility = View.GONE
        } else if (granted) {
            textViewNotificationStatus.visibility = View.VISIBLE
            textViewNotificationStatus.text = statusPill(Color.parseColor("#E08A1E"), "Reconnecting…")
            textViewNotificationStatus.setOnClickListener(null)
            textViewNotificationStatus.isClickable = false
            buttonOpenNotificationSettings.visibility = View.GONE
        } else {
            textViewNotificationStatus.visibility = View.VISIBLE
            textViewNotificationStatus.text = statusPill(Color.parseColor("#D64545"), "Alerts off")
            textViewNotificationStatus.setOnClickListener {
                startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            }
            buttonOpenNotificationSettings.visibility = View.VISIBLE
        }
    }

    internal var foreignAmountsByOracleId: Map<String, FinanceSyncClient.ForeignAmountInfo> = emptyMap()

    internal fun loadTransactions() {
        // Repair same-side duplicates that were already stored before the
        // stronger repository matcher was deployed. The repair only changes
        // rows proven to be duplicates (same amount/direction/account/time,
        // with reference-aware identity), and every voided row is sent to
        // Oracle so the remote ledger is repaired too.
        val repairedIds = repository.repairCanonicalDuplicates()
        repairedIds.forEach { transactionId ->
            FinanceSyncBridge.enqueueVoidedTransaction(this, transactionId)
        }

        val transactions = repository.getAllTransactions()

        adapter.updateData(transactions)
        applyForeignAmounts(transactions)
        updateReviewCount()

        if (transactions.isEmpty()) {
            recyclerView.visibility = View.GONE
            textViewEmpty.visibility = View.VISIBLE
        } else {
            recyclerView.visibility = View.VISIBLE
            textViewEmpty.visibility = View.GONE
        }
    }

    override fun onDestroy() {
        releaseExpenseQueue()
        // The executors are shared by the whole app (AppExecutors) and must outlive this screen.
        super.onDestroy()
        dbHelper.close()
    }

    companion object {
        internal const val KEY_LOCAL_HISTORY_CLEARED_AT = "cleared_at"
        internal const val KEY_LOCAL_HISTORY_CLEARED_ORACLE_IDS = "cleared_oracle_ids"
        internal const val KEY_LOCAL_HISTORY_CLEARED_SMS_HASHES = "cleared_sms_hashes"
    }

    private var readSmsAsked = false
    private var lastServerPullAt = 0L

    internal fun checkAndRequestSmsPermission() {
        when {
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.RECEIVE_SMS
            ) == PackageManager.PERMISSION_GRANTED -> {
                // Receiving is allowed; reading the inbox lets the app catch up on anything it missed.
                if (com.example.financesmstracker.receiver.SmsInboxCatchUp.hasPermission(this)) catchUpMissedSms()
                else if (!readSmsAsked) { readSmsAsked = true; readSmsLauncher.launch(Manifest.permission.READ_SMS) }
            }

            else -> {
                requestPermissionLauncher.launch(
                    Manifest.permission.RECEIVE_SMS
                )
            }
        }
    }
}
