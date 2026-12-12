package local.simhub.phone.boot

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import local.simhub.phone.PhoneAccountStore
import local.simhub.phone.PhoneCallService

/**
 * Restores the SIP background service after a device reboot or app upgrade when
 * the user already has at least one enabled SIP account stored locally.
 */
class BootCompletedReceiver : BroadcastReceiver() {
    companion object {
        private const val TAG = "BootCompletedReceiver"
    }

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) {
            return
        }
        val appContext = context.applicationContext ?: context
        val hasEnabled = runCatching {
            PhoneAccountStore.loadAll(appContext).any { it.enabled && it.hasCredential }
        }.getOrElse { err ->
            Log.w(TAG, "skipping boot SIP restore: ${err.message}")
            false
        }
        if (!hasEnabled) return
        Log.i(TAG, "restoring SIP background service on $action")
        PhoneCallService.startCore(appContext)
    }
}
