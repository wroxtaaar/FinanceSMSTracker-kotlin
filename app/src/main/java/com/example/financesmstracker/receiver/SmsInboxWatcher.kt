package com.example.financesmstracker.receiver

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.util.concurrent.Executors

/**
 * Second and third ways to notice a bank SMS, for when Android is slow to hand it to [SmsReceiver]:
 *  - a watcher on the SMS store itself, which fires within seconds of any message being saved;
 *  - a periodic background job that re-reads the inbox every 15 minutes.
 * Both feed [SmsInboxCatchUp], which saves each message at most once (by hash).
 */
object SmsInboxWatcher {
    private const val TAG = "SmsInboxWatcher"
    private const val DEBOUNCE_MS = 2_000L
    private const val JOB_ID = 7311
    private val executor = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    @Volatile private var observer: ContentObserver? = null
    @Volatile private var pending: Runnable? = null

    /** Starts watching; safe to call repeatedly. */
    @Synchronized
    fun start(context: Context) {
        if (observer != null || !SmsInboxCatchUp.hasPermission(context)) return
        val app = context.applicationContext
        val obs = object : ContentObserver(main) {
            override fun onChange(selfChange: Boolean) {
                pending?.let { main.removeCallbacks(it) }
                val task = Runnable { scan(app) }
                pending = task
                main.postDelayed(task, DEBOUNCE_MS)
            }
        }
        runCatching {
            app.contentResolver.registerContentObserver(Uri.parse("content://sms"), true, obs)
            observer = obs
            Log.i(TAG, "Watching the SMS store")
        }.onFailure { Log.w(TAG, "Could not watch the SMS store", it) }
    }

    @Synchronized
    fun stop(context: Context) {
        observer?.let { runCatching { context.applicationContext.contentResolver.unregisterContentObserver(it) } }
        observer = null
    }

    internal fun scan(app: Context) {
        executor.execute {
            runCatching { SmsInboxCatchUp.run(app) }.onFailure { Log.w(TAG, "SMS scan failed", it) }
        }
    }

    /** Schedules the 15-minute backup scan once; later calls keep the existing job. */
    fun scheduleBackup(context: Context) {
        val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
        if (scheduler.allPendingJobs.any { it.id == JOB_ID }) return
        val job = JobInfo.Builder(JOB_ID, ComponentName(context, SmsCatchUpJobService::class.java))
            .setPeriodic(15 * 60 * 1000L)
            .setPersisted(true)
            .build()
        runCatching { scheduler.schedule(job) }.onFailure { Log.w(TAG, "Could not schedule backup scan", it) }
    }
}

class SmsCatchUpJobService : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        val app = applicationContext
        Thread {
            runCatching { if (SmsInboxCatchUp.hasPermission(app)) SmsInboxCatchUp.run(app) }
            jobFinished(params, false)
        }.start()
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean = true
}
