package com.subhashrelangi.arctrackr.engine.ingestion

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.SharedPreferences
import android.provider.Telephony
import com.subhashrelangi.arctrackr.engine.persistence.ExpensePersistenceResult
import com.subhashrelangi.arctrackr.engine.persistence.TransactionPersistenceManager
import com.subhashrelangi.arctrackr.security.SecureLogger
import com.subhashrelangi.arctrackr.settings.MonitoringSettingsRepository
import com.subhashrelangi.arctrackr.utils.IgnoreRulesManager
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Change notifications are hints only. All jobs read the same bounded inbox stream. */
internal object SmsSyncJobs {
    const val CHANGES = 5101
    private const val PERIODIC = 5102
    private const val CATCH_UP = 5103

    fun enabled(context: Context): Boolean {
        val settings = MonitoringSettingsRepository.getInstance(context)
        return settings.smsSyncStart(SmsPermissionHelper.isSmsPermissionGranted(context)) != null
    }

    fun refresh(context: Context) {
        try {
            val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
            val settings = MonitoringSettingsRepository.getInstance(context)
            if (!enabled(context)) {
                for (id in listOf(CHANGES, PERIODIC, CATCH_UP)) scheduler.cancel(id)
                context.getSharedPreferences("sms_sync", Context.MODE_PRIVATE).edit().clear().apply()
                // A later manual SMS permission grant must not reactivate a revoked opt-in.
                if (settings.smsTrackingSince() > 0 && !SmsPermissionHelper.isSmsPermissionGranted(context)) {
                    settings.setSmsTrackingEnabled(false)
                }
                return
            }
            val component = ComponentName(context, SmsSyncJobService::class.java)
            if (scheduler.getPendingJob(PERIODIC) == null) {
                if (scheduler.schedule(JobInfo.Builder(PERIODIC, component).setPeriodic(15 * 60_000L).build())
                    != JobScheduler.RESULT_SUCCESS) SecureLogger.w("SmsSync", "Periodic recovery job was rejected")
            }
            if (scheduler.getPendingJob(CATCH_UP) == null) {
                if (scheduler.schedule(JobInfo.Builder(CATCH_UP, component).setMinimumLatency(0).build())
                    != JobScheduler.RESULT_SUCCESS) SecureLogger.w("SmsSync", "Catch-up job was rejected")
            }
            if (scheduler.getPendingJob(CHANGES) == null) watch(context)
        } catch (_: RuntimeException) {
            SecureLogger.w("SmsSync", "Unable to refresh SMS jobs")
        }
    }

    fun watch(context: Context): Boolean = try {
        val scheduler = context.getSystemService(JobScheduler::class.java)
        val uri = JobInfo.TriggerContentUri(Telephony.Sms.CONTENT_URI, JobInfo.TriggerContentUri.FLAG_NOTIFY_FOR_DESCENDANTS)
        val job = JobInfo.Builder(CHANGES, ComponentName(context, SmsSyncJobService::class.java))
            .addTriggerContentUri(uri)
            .setTriggerContentUpdateDelay(1_000)
            .setTriggerContentMaxDelay(5_000)
            .build()
        scheduler?.schedule(job) == JobScheduler.RESULT_SUCCESS
    } catch (_: RuntimeException) {
        SecureLogger.w("SmsSync", "Unable to monitor inbox changes")
        false
    }
}

class SmsSyncJobService : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val running = mutableMapOf<Int, Job>()
    private val syncLock = Mutex()

    override fun onStartJob(params: JobParameters): Boolean {
        val id = params.jobId
        running[id] = scope.launch {
            val result = try {
                withContext(Dispatchers.IO) { syncLock.withLock { synchronizeInbox() } }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                SecureLogger.w("SmsSync", "SMS synchronization interrupted")
                SyncOutcome.RETRY
            }
            running.remove(id)
            if (!SmsSyncJobs.enabled(this@SmsSyncJobService)) {
                jobFinished(params, false)
                SmsSyncJobs.refresh(this@SmsSyncJobService)
            } else if (id == SmsSyncJobs.CHANGES && SmsSyncJobs.watch(this@SmsSyncJobService)) {
                // Replacing a running content-trigger job also finishes it and preserves
                // change notifications received while this page was being processed.
                if (result == SyncOutcome.RETRY) SmsSyncJobs.refresh(this@SmsSyncJobService)
            } else {
                jobFinished(params, result == SyncOutcome.RETRY)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        running.remove(params.jobId)?.cancel()
        return true
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private suspend fun synchronizeInbox(): SyncOutcome {
        val repo = MonitoringSettingsRepository.getInstance(this)
        fun active() = repo.smsSyncStart(SmsPermissionHelper.isSmsPermissionGranted(this))
        val since = active() ?: return SyncOutcome.STOPPED
        val progress = SmsProgress(getSharedPreferences("sms_sync", MODE_PRIVATE))
        val rules = if (getSharedPreferences(MonitoringSettingsRepository.PREFS_NAME, MODE_PRIVATE)
                .getBoolean("ignore_rules_enabled", true)) {
            // Built-in noise checks run in the parser. Only add user-created filters.
            IgnoreRulesManager.getRules(this).filterNot { it.id.startsWith("sys_") }
        } else emptyList()
        val sync = IncrementalSmsSync(SmsReader.create(this), ::active, progress::load, progress::save) { row ->
            val results = TransactionPersistenceManager.processSourceEvent(
                this, row.toSourceEvent(), ignoreRules = rules, mayPersist = { active() == since }
            )
            results.none { it is ExpensePersistenceResult.Error }
        }
        return sync.run(System.currentTimeMillis())
    }
}

private class SmsProgress(private val prefs: SharedPreferences) {
    fun load(): SmsCheckpoint? {
        val since = prefs.getLong("since", 0L)
        if (since <= 0L) return null
        val recent = prefs.getStringSet("recent", null).orEmpty().associate {
            it.substringBefore(':').toLong() to it.substringAfter(':').toLong()
        }
        return SmsCheckpoint(since, prefs.getLong("through", since), prefs.getLong("lastDate", 0L),
            prefs.getLong("lastId", -1L), recent)
    }

    fun save(state: SmsCheckpoint): Boolean = prefs.edit()
        .putLong("since", state.since)
        .putLong("through", state.through)
        .putLong("lastDate", state.lastDate)
        .putLong("lastId", state.lastId)
        .putStringSet("recent", state.recent.mapTo(mutableSetOf()) { "${it.key}:${it.value}" })
        .commit()
}
