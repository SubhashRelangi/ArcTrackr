package com.subhashrelangi.arctrackr.engine.notification

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Re-registers scheduled alarms and notification channels on device reboot or app upgrade.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action == Intent.ACTION_BOOT_COMPLETED || action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            com.subhashrelangi.arctrackr.engine.ingestion.SmsSyncJobs.refresh(context)
            com.subhashrelangi.arctrackr.engine.ingestion.NotificationRecovery.refresh(context)
            com.subhashrelangi.arctrackr.engine.ingestion.HistoricalImportCoordinator.scheduleRecoveryIfNeeded(context)
            NotificationChannelManager.createAllChannels(context)
            DailyNotificationScheduler.scheduleAll(context)
            com.subhashrelangi.arctrackr.service.NotificationReaderService.ensureListenerConnected(context)
        }
    }
}
