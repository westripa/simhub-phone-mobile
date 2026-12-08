package local.simhub.phone

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings

internal object BackgroundReadinessHelper {
    fun readStatus(context: Context): Map<String, Any> {
        val nm = context.getSystemService(NotificationManager::class.java)
        val pm = context.getSystemService(PowerManager::class.java)

        val runtimePostPerm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        val notificationsEnabled = (nm?.areNotificationsEnabled() != false) && runtimePostPerm

        val fullScreenAllowed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            nm?.canUseFullScreenIntent() != false
        } else {
            true
        }

        val batteryIgnored = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            pm?.isIgnoringBatteryOptimizations(context.packageName) == true
        } else {
            true
        }

        val channelReady = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm != null) {
            val ch = nm.getNotificationChannel(PhoneCallService.CHANNEL_INCOMING)
            ch == null || ch.importance >= NotificationManager.IMPORTANCE_HIGH
        } else {
            true
        }

        val microphoneGranted = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        val audioManager = context.getSystemService(AudioManager::class.java)
        val microphoneMuted = audioManager?.isMicrophoneMute == true

        return mapOf(
            "supported" to true,
            "notifications_enabled" to notificationsEnabled,
            "full_screen_intent_allowed" to fullScreenAllowed,
            "ignoring_battery_optimizations" to batteryIgnored,
            "incoming_channel_ready" to channelReady,
            "microphone_granted" to microphoneGranted,
            "microphone_muted" to microphoneMuted,
            "manufacturer" to Build.MANUFACTURER.orEmpty().lowercase(),
        )
    }

    fun openSetting(context: Context, target: String) {
        val pkgUri = Uri.parse("package:${context.packageName}")
        val intents = mutableListOf<Intent>()
        when (target) {
            "notifications" -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    intents.add(
                        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName),
                    )
                }
            }
            "full_screen_intent" -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    intents.add(Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, pkgUri))
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    intents.add(
                        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName),
                    )
                }
            }
            "battery" -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    intents.add(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, pkgUri))
                    intents.add(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                }
            }
            "incoming_channel" -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    intents.add(
                        Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                            .putExtra(Settings.EXTRA_CHANNEL_ID, PhoneCallService.CHANNEL_INCOMING),
                    )
                    intents.add(
                        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName),
                    )
                }
            }
            "app_details" -> {
                intents.add(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri))
            }
            "microphone" -> {
                intents.add(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri))
            }
            "unmute_microphone" -> {
                val audioManager = context.getSystemService(AudioManager::class.java)
                if (audioManager != null) {
                    runCatching { audioManager.isMicrophoneMute = false }
                    if (!audioManager.isMicrophoneMute) return
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    intents.add(Intent(Settings.ACTION_PRIVACY_SETTINGS))
                }
                intents.add(Intent(Settings.ACTION_SOUND_SETTINGS))
            }
            "sound" -> {
                intents.add(Intent(Settings.ACTION_SOUND_SETTINGS))
            }
        }
        intents.add(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri))

        for (candidate in intents) {
            candidate.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val started = runCatching {
                context.startActivity(candidate)
                true
            }.getOrDefault(false)
            if (started) return
        }
    }
}
