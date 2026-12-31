package com.subhashrelangi.arctrackr.engine.ingestion

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.subhashrelangi.arctrackr.settings.MonitoringSettingsRepository
import java.util.Calendar

/**
 * Helper utility for checking Android READ_SMS permission, managing initial setup state,
 * and directing user to App Settings (Milestone 3A / Milestone 5).
 * Follows the pattern established by [NotificationPermissionHelper].
 */
object SmsPermissionHelper {

    /**
     * Optional override flag for unit testing permission state transitions.
     * When null, the actual Android system permission state is checked.
     */
    @Volatile
    var permissionOverrideForTesting: Boolean? = null

    /**
     * Checks whether Android READ_SMS permission is currently granted for ArcTrackr.
     */
    fun isSmsPermissionGranted(context: Context): Boolean {
        permissionOverrideForTesting?.let { return it }

        return try {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.READ_SMS
            ) == PackageManager.PERMISSION_GRANTED
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Safely opens the Android application details settings screen for ArcTrackr.
     */
    fun openAppSettings(context: Context): Boolean {
        return try {
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.fromParts("package", context.packageName, null)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }
            context.startActivity(intent)
            true
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Calculates the exact rolling start boundary timestamp for 3 calendar months ago
     * relative to [anchorMillis], preserving local hour/minute/second/millisecond.
     */
    fun calculateThreeMonthsAgoTimestamp(
        anchorMillis: Long = System.currentTimeMillis(),
        timeZone: java.util.TimeZone = java.util.TimeZone.getDefault()
    ): Long {
        val cal = Calendar.getInstance(timeZone).apply {
            timeInMillis = anchorMillis
            add(Calendar.MONTH, -3)
        }
        return cal.timeInMillis
    }

    /**
     * Checks whether the first-time 3-month historical SMS import has been completed.
     */
    fun isInitialImportCompleted(context: Context): Boolean {
        val repo = MonitoringSettingsRepository.getInstance(context)
        if (repo.isInitialSmsImportCompleted()) {
            return true
        }
        if (isSmsPermissionGranted(context)) {
            repo.setInitialSmsImportCompleted(true)
            return true
        }
        return false
    }

    /**
     * Sets whether the first-time 3-month historical SMS import has been completed.
     */
    fun setInitialImportCompleted(context: Context, completed: Boolean) {
        MonitoringSettingsRepository.getInstance(context).setInitialSmsImportCompleted(completed)
    }
}
