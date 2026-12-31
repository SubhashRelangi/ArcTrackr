package com.subhashrelangi.arctrackr.engine.ingestion

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import com.subhashrelangi.arctrackr.security.SecureLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * JobScheduler recovery service for interrupted historical SMS import sessions (Phase 1.6).
 * Only resumes previously approved items inside the original session date range.
 */
class HistoricalImportRecoveryJob : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile
    private var activeWork: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        activeWork = scope.launch {
            var needsReschedule = false
            try {
                val engine = HistoricalImportCoordinator.getEngine(this@HistoricalImportRecoveryJob)
                // Reconcile any stale RECOVERING session with zero unprocessed items first.
                engine.reconcileStaleActiveSession()
                val result = engine.resumeSession(sessionId = null, launchAsync = false)
                needsReschedule = result?.isActive == true
            } catch (cancelled: CancellationException) {
                needsReschedule = true
                throw cancelled
            } catch (_: Exception) {
                SecureLogger.w(HistoricalImportEngine.TAG, "recovery_job_interrupted")
                needsReschedule = true
            } finally {
                jobFinished(params, needsReschedule)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        activeWork?.cancel()
        return true
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val JOB_ID = 5105

        fun schedule(context: Context): Boolean {
            return try {
                val scheduler = context.getSystemService(JobScheduler::class.java) ?: return false
                if (scheduler.getPendingJob(JOB_ID) != null) return true
                val job = JobInfo.Builder(JOB_ID, ComponentName(context, HistoricalImportRecoveryJob::class.java))
                    .setMinimumLatency(5_000L)
                    .setBackoffCriteria(30_000L, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                    .build()
                scheduler.schedule(job) == JobScheduler.RESULT_SUCCESS
            } catch (_: RuntimeException) {
                SecureLogger.w(HistoricalImportEngine.TAG, "recovery_job_schedule_failed")
                false
            }
        }

        fun cancel(context: Context) {
            try {
                context.getSystemService(JobScheduler::class.java)?.cancel(JOB_ID)
            } catch (_: RuntimeException) {
                SecureLogger.w(HistoricalImportEngine.TAG, "recovery_job_cancel_failed")
            }
        }
    }
}
