package com.example.financesmstracker.receiver

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Small on-device record of what the app did with each incoming SMS, so a
 * message that never became a transaction can be explained afterwards.
 * Keeps only the newest [MAX_ENTRIES]; stored in private app preferences.
 */
object SmsHandlingLog {
    const val MAX_ENTRIES = 100
    private const val PREFS = "sms_handling_log"
    private const val KEY = "entries"
    private const val SNIPPET_LENGTH = 90

    data class Entry(val at: Long, val sender: String, val snippet: String, val outcome: String)

    fun snippetOf(body: String): String =
        body.replace(Regex("\\s+"), " ").trim().take(SNIPPET_LENGTH)

    /** Pure helper so the cap and ordering can be unit tested without Android. */
    fun appendCapped(existing: List<Entry>, entry: Entry): List<Entry> {
        val all = existing + entry
        // Each source keeps its own newest MAX_ENTRIES so a burst of SMS noise
        // cannot push notification entries out (and vice versa).
        val keep = all.filter { isNotification(it) == isNotification(entry) }.takeLast(MAX_ENTRIES).toSet()
        return all.filter { isNotification(it) != isNotification(entry) || it in keep }
    }

    enum class Source { ALL, SMS, NOTIFICATION }

    fun fromSource(entries: List<Entry>, source: Source): List<Entry> = when (source) {
        Source.ALL -> entries
        Source.SMS -> entries.filter { !isNotification(it) }
        Source.NOTIFICATION -> entries.filter { isNotification(it) }
    }

    enum class Section { ACCEPTED, REVIEW, OTHER }

    /** Where an entry belongs in the Logs screen, judged from what the app did with it. */
    fun sectionOf(entry: Entry): Section {
        val o = entry.outcome
        return when {
            o.startsWith("Saved as") || o.startsWith("Card payment saved") ||
                o.startsWith("Matched") -> Section.ACCEPTED
            o.startsWith("Sent to Review") || o.startsWith("ERROR") ||
                o.startsWith("NOT SAVED") -> Section.REVIEW
            else -> Section.OTHER
        }
    }

    fun isNotification(entry: Entry): Boolean =
        entry.sender.startsWith("Gmail notification:") || entry.sender.startsWith("Messages notification:") ||
            entry.sender.startsWith("WhatsApp notification:")

    fun inSection(entries: List<Entry>, section: Section): List<Entry> =
        entries.filter { sectionOf(it) == section }

    /** Entries of one section, newest first, each tagged SMS or Notification. */
    fun formatSection(entries: List<Entry>, section: Section): String {
        val rows = inSection(entries, section)
        if (rows.isEmpty()) return "Nothing here."
        val fmt = SimpleDateFormat("dd MMM HH:mm:ss", Locale.US)
        return rows.asReversed().joinToString("\n\n") {
            val source = if (isNotification(it)) "Notification" else "SMS"
            val sender = it.sender.removePrefix("Gmail notification: ").removePrefix("Messages notification: ")
                .removePrefix("WhatsApp notification: ")
            "${fmt.format(Date(it.at))}  [$source] $sender\n${it.snippet}\n→ ${it.outcome}"
        }
    }

    fun format(entries: List<Entry>): String {
        if (entries.isEmpty()) return "No SMS handled yet."
        val fmt = SimpleDateFormat("dd MMM HH:mm:ss", Locale.US)
        return entries.asReversed().joinToString("\n\n") {
            "${fmt.format(Date(it.at))}  ${it.sender}\n${it.snippet}\n→ ${it.outcome}"
        }
    }

    private const val KEY_GMAIL_SCAN = "last_gmail_scan"
    private const val KEY_GMAIL_SCAN_AT = "last_gmail_scan_at"

    /** Pure formatter for a Gmail scan report (header + one block per e-mail). */
    fun formatGmailScan(searchSummary: String, lines: List<String>): String {
        val header = if (searchSummary.isBlank()) "" else "Search: $searchSummary\n\n"
        return if (lines.isEmpty()) {
            header + "The scan returned no e-mails to look at."
        } else {
            header + lines.joinToString("\n\n")
        }
    }

    fun saveGmailScan(context: Context, text: String) {
        runCatching {
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_GMAIL_SCAN, text)
                .putLong(KEY_GMAIL_SCAN_AT, System.currentTimeMillis())
                .apply()
        }
    }

    /** Last saved Gmail scan report, or null if none has run yet. */
    fun readGmailScan(context: Context): String? = runCatching {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val text = prefs.getString(KEY_GMAIL_SCAN, null) ?: return@runCatching null
        val at = prefs.getLong(KEY_GMAIL_SCAN_AT, 0L)
        val stamp = SimpleDateFormat("dd MMM HH:mm", Locale.US).format(Date(at))
        "Last Gmail scan ($stamp)\n\n$text"
    }.getOrNull()

    /** Set by the inbox catch-up on its own thread: it re-reads old messages, so "already stored" is not news. */
    val quietDuplicates = ThreadLocal<Boolean>()

    /** True when this message already has a line in the log (same sender, same opening text). */
    fun alreadyLogged(existing: List<Entry>, sender: String, snippet: String): Boolean =
        existing.any { it.sender == sender && it.snippet == snippet }

    @Synchronized
    fun record(context: Context, sender: String, body: String, outcome: String) {
        if (quietDuplicates.get() == true && outcome.startsWith("Skipped: duplicate")) return
        runCatching {
            val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val existing = readFrom(prefs.getString(KEY, null))
            // The inbox catch-up re-reads old messages. A message it has already told us about must not be logged
            // again, or the same ignored messages push the real entries out of the capped list.
            if (quietDuplicates.get() == true && alreadyLogged(existing, sender, snippetOf(body))) return
            val updated = appendCapped(
                existing,
                Entry(System.currentTimeMillis(), sender, snippetOf(body), outcome)
            )
            val array = JSONArray()
            updated.forEach {
                array.put(
                    JSONObject()
                        .put("at", it.at).put("sender", it.sender)
                        .put("snippet", it.snippet).put("outcome", it.outcome)
                )
            }
            prefs.edit().putString(KEY, array.toString()).apply()
        }
    }

    fun read(context: Context): List<Entry> = runCatching {
        readFrom(
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY, null)
        )
    }.getOrDefault(emptyList())

    private fun readFrom(json: String?): List<Entry> {
        if (json.isNullOrBlank()) return emptyList()
        val array = JSONArray(json)
        return (0 until array.length()).map {
            val o = array.getJSONObject(it)
            Entry(o.getLong("at"), o.getString("sender"), o.getString("snippet"), o.getString("outcome"))
        }
    }
}
