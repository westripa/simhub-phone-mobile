package local.simhub.phone.push

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Internal, non-exported broadcast entry point for vendor/FCM push SDK bridges.
 *
 * When a concrete push SDK (FCM FirebaseMessagingService, UniPush, JPush, vivo,
 * HMS, MiPush, OPPO, or Honor) receives a high-priority incoming call data
 * message, it can either call [PushWakeupCoordinator.handleIncomingWakeup]
 * directly or dispatch [ACTION_PUSH_WAKEUP] inside the same app package.
 */
class PushWakeupReceiver : BroadcastReceiver() {
    companion object {
        const val ACTION_PUSH_WAKEUP = "local.simhub.phone.ACTION_PUSH_WAKEUP"
    }

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION_PUSH_WAKEUP) return
        val payload = HashMap<String, String>()
        for (key in listOf("type", "call_id", "line", "extension", "expires_at", "own_number", "risk_level", "risk_tag")) {
            val value = intent.getStringExtra(key)?.trim()
            if (!value.isNullOrEmpty()) {
                payload[key] = value
            }
        }
        PushWakeupCoordinator.handleIncomingWakeup(context, payload)
    }
}
