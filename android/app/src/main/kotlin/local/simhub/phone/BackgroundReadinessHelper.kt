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
    private const val PREFS_NAME = "simhub_phone"
    private const val KEY_DISMISSED_ENHANCEMENTS = "readiness_dismissed_enhancements"

    private data class Snapshot(
        val notificationsEnabled: Boolean,
        val fullScreenAllowed: Boolean,
        val batteryIgnored: Boolean,
        val channelReady: Boolean,
        val microphoneGranted: Boolean,
        val microphoneMuted: Boolean,
    ) {
        val enhancementSignature: String
            get() = "battery=${if (batteryIgnored) 1 else 0}|fsi=${if (fullScreenAllowed) 1 else 0}|ch=${if (channelReady) 1 else 0}"

        val allEnhancementsReady: Boolean
            get() = batteryIgnored && fullScreenAllowed && channelReady

        val allReady: Boolean
            get() = notificationsEnabled && microphoneGranted && !microphoneMuted && allEnhancementsReady
    }

    private fun captureSnapshot(context: Context): Snapshot {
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

        return Snapshot(
            notificationsEnabled = notificationsEnabled,
            fullScreenAllowed = fullScreenAllowed,
            batteryIgnored = batteryIgnored,
            channelReady = channelReady,
            microphoneGranted = microphoneGranted,
            microphoneMuted = microphoneMuted,
        )
    }

    fun readStatus(context: Context): Map<String, Any> {
        val snap = captureSnapshot(context)
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val dismissedSig = prefs.getString(KEY_DISMISSED_ENHANCEMENTS, null)
        if (snap.allReady && dismissedSig != null) {
            prefs.edit().remove(KEY_DISMISSED_ENHANCEMENTS).apply()
        }
        val promptSuppressed = !snap.allEnhancementsReady && dismissedSig == snap.enhancementSignature

        return mapOf(
            "supported" to true,
            "notifications_enabled" to snap.notificationsEnabled,
            "full_screen_intent_allowed" to snap.fullScreenAllowed,
            "ignoring_battery_optimizations" to snap.batteryIgnored,
            "incoming_channel_ready" to snap.channelReady,
            "microphone_granted" to snap.microphoneGranted,
            "microphone_muted" to snap.microphoneMuted,
            "prompt_suppressed" to promptSuppressed,
            "manufacturer" to Build.MANUFACTURER.orEmpty().lowercase(),
        )
    }

    fun dismissPrompt(context: Context) {
        val snap = captureSnapshot(context)
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (snap.allEnhancementsReady) {
            prefs.edit().remove(KEY_DISMISSED_ENHANCEMENTS).apply()
        } else {
            prefs.edit().putString(KEY_DISMISSED_ENHANCEMENTS, snap.enhancementSignature).apply()
        }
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
