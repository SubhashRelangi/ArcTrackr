package com.subhashrelangi.arctrackr.engine.ingestion

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.subhashrelangi.arctrackr.engine.persistence.TransactionPersistenceManager
import com.subhashrelangi.arctrackr.engine.pipeline.CapturedNotificationInfo
import com.subhashrelangi.arctrackr.security.SecureLogger
import com.subhashrelangi.arctrackr.settings.MonitoringSettingsRepository
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/** Work belongs to the process, so listener teardown cannot cancel a ledger write. */
internal object NotificationRecovery {
    private const val JOB = 5104
    private const val ALIAS = "ArcTrackr.notification.inbox.v1"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val lock = Mutex()
    @Volatile private var disconnectedAt: Long? = null

    private fun secret(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return generator.generateKey()
    }

    fun disconnected(context: Context) {
        disconnectedAt = if (NotificationPermissionHelper.isNotificationAccessGranted(context))
            System.currentTimeMillis() else null
        refresh(context)
    }

    fun settingsChanged(context: Context) {
        disconnectedAt = null
        refresh(context)
    }

    fun reconnect(context: Context): Long? {
        val start = disconnectedAt
        disconnectedAt = null
        refresh(context)
        return start?.takeIf { System.currentTimeMillis() - it in 0 until NotificationInbox.TTL &&
            NotificationPermissionHelper.isNotificationAccessGranted(context) }
    }

    private fun schedule(context: Context) {
        try {
            val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
            if (scheduler.getPendingJob(JOB) != null) return
            val job = JobInfo.Builder(JOB, ComponentName(context, NotificationRecoveryJob::class.java))
                .setMinimumLatency(60_000)
                .setBackoffCriteria(60_000, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                .build()
            if (scheduler.schedule(job) != JobScheduler.RESULT_SUCCESS) {
                SecureLogger.d("NotificationRecovery", "Retry job unavailable")
            }
        } catch (_: Exception) {
            SecureLogger.d("NotificationRecovery", "Retry deferred to next refresh")
        }
    }

    fun refresh(
        context: Context,
        event: CapturedNotificationInfo? = null,
        finished: ((Boolean) -> Unit)? = null
    ): Job {
        val app = context.applicationContext
        // Queue lock requests in callback order, including updates to the same key.
        return scope.launch {
            lock.withLock {
                val pending = try {
                    withContext(Dispatchers.IO) { process(app, event, finished == null) }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    SecureLogger.d("NotificationRecovery", "Notification processing interrupted")
                    true
                }
                if (finished != null) finished(pending)
                else if (pending) withContext(Dispatchers.IO) { schedule(app) }
            }
        }
    }

    private suspend fun process(app: Context, event: CapturedNotificationInfo?, scheduleRetry: Boolean): Boolean {
        val folder = File(app.noBackupFilesDir, "notification-inbox-v1")
        if (event == null && !folder.exists()) return false
        val inbox = NotificationInbox(folder, ::secret)
        val repository = MonitoringSettingsRepository.getInstance(app)
        val settings = repository.getSettings()
        if (!settings.globalEnabled || !settings.isNotificationTrackingEnabled ||
            settings.enabledPackages.isEmpty() || !NotificationPermissionHelper.isNotificationAccessGranted(app)
        ) {
            disconnectedAt = null
            return inbox.discardAll()
        }

        val job = currentCoroutineContext().job
        fun allowed(pkg: String): Boolean {
            job.ensureActive()
            return NotificationPermissionHelper.isNotificationAccessGranted(app) &&
                repository.getSettings().isMonitoringActive(pkg)
        }
        val ignoreRules = if (app.getSharedPreferences(MonitoringSettingsRepository.PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean("ignore_rules_enabled", true)
        ) {
            com.subhashrelangi.arctrackr.utils.IgnoreRulesManager.getRules(app).filterNot { it.id.startsWith("sys_") }
        } else emptyList()
        suspend fun persist(item: CapturedNotificationInfo) =
            TransactionPersistenceManager.processCapturedNotificationAll(
                app, item, ignoreRules = ignoreRules, mayPersist = { allowed(item.packageName) }
            )

        if (event != null) {
            if (!allowed(event.packageName) || !NotificationInbox.eligible(event)) return false
            if (runCatching { inbox.enqueue(event) }.getOrDefault(false)) {
                if (scheduleRetry) schedule(app)
            } else if (allowed(event.packageName)) {
                SecureLogger.d("NotificationRecovery", "Inbox unavailable, processing live")
                persist(event)
            }
        }
        return inbox.drain(::allowed, ::persist)
    }
}

class NotificationRecoveryJob : JobService() {
    private var work: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        work = NotificationRecovery.refresh(this) { pending -> jobFinished(params, pending) }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        work?.cancel()
        return true
    }
}
