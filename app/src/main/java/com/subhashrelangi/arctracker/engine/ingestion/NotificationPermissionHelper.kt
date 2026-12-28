package com.subhashrelangi.arctracker.engine.ingestion

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import com.subhashrelangi.arctracker.service.NotificationReaderService

/**
 * Helper utility for checking Android Notification Access permission
 * and directing the user to the system Notification Access settings screen.
 */
object NotificationPermissionHelper {

    fun createAppNotificationSettingsIntent(context: Context): Intent {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
        }
    }

    /**
     * Optional override flag for unit testing permission state transitions.
     * When null, the actual Android system permission state is checked.
     */
    @Volatile
    var permissionOverrideForTesting: Boolean? = null

    /**
     * Checks whether Android Notification Access permission is currently granted for ArcTrackr.
     */
    fun isNotificationAccessGranted(context: Context): Boolean {
        permissionOverrideForTesting?.let { return it }

        return try {
            val enabledPackages = NotificationManagerCompat.getEnabledListenerPackages(context)
            if (enabledPackages.contains(context.packageName)) {
                return true
            }

            // Fallback check for certain OEMs/custom ROMs via Secure Settings
            val flat = Settings.Secure.getString(
                context.contentResolver,
                "enabled_notification_listeners"
            ) ?: return false

            val serviceComponentName = ComponentName(context, NotificationReaderService::class.java).flattenToString()
            val shortComponentName = ComponentName(context, NotificationReaderService::class.java).flattenToShortString()

            flat.contains(serviceComponentName) ||
                flat.contains(shortComponentName) ||
                flat.contains(context.packageName)
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Creates an Intent to navigate directly to the system Notification Access settings screen.
     */
    fun createNotificationAccessSettingsIntent(): Intent {
        return Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
    }

    /**
     * Safely opens the Android Notification Access settings screen.
     * Includes fallbacks to Application Details and General Settings to ensure no crash on OEM-modified systems.
     */
    fun openNotificationAccessSettings(context: Context): Boolean {
        return try {
            val intent = createNotificationAccessSettingsIntent()
            context.startActivity(intent)
            true
        } catch (e: Exception) {
            try {
                val appSettingsIntent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.fromParts("package", context.packageName, null)
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK
                }
                context.startActivity(appSettingsIntent)
                true
            } catch (e2: Exception) {
                try {
                    val settingsIntent = Intent(Settings.ACTION_SETTINGS).apply {
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK
                    }
                    context.startActivity(settingsIntent)
                    true
                } catch (e3: Exception) {
                    false
                }
            }
        }
    }

    /**
     * Checks if ArcTrackr is exempted from system and OEM battery optimizations (Doze mode).
     */
    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        return try {
            val powerManager = context.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
            powerManager?.isIgnoringBatteryOptimizations(context.packageName) ?: true
        } catch (e: Exception) {
            true
        }
    }

    /**
     * Creates an Intent to prompt the user to ignore battery optimizations for ArcTrackr.
     */
    fun createIgnoreBatteryOptimizationIntent(context: Context): Intent {
        return Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:${context.packageName}")
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
    }

    /**
     * Safely opens battery optimization exemption settings or general settings.
     */
    fun openIgnoreBatteryOptimizationSettings(context: Context): Boolean {
        return try {
            val intent = createIgnoreBatteryOptimizationIntent(context)
            context.startActivity(intent)
            true
        } catch (e: Exception) {
            try {
                val fallbackIntent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK
                }
                context.startActivity(fallbackIntent)
                true
            } catch (e2: Exception) {
                false
            }
        }
    }
}
