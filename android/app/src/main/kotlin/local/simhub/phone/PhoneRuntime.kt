package local.simhub.phone

import android.content.Context
import android.os.Handler
import android.os.Looper
import local.simhub.phone.sip.NativeSipCore
import java.lang.ref.WeakReference

/**
 * Process-wide state shared by the Flutter bridge, the SIP core and the call
 * service. The service owns [core], so destroying the Flutter activity does
 * not stop SIP registration or an active call.
 */
internal object PhoneRuntime {
    var context: Context? = null
    var bridge: PhoneCoreBridge? = null
    var core: NativeSipCore? = null
    var pendingConfig: Map<*, *>? = null
    var lastRegistration: Map<String, Any?>? = null
    var lastAccounts: Map<String, Any?>? = null
    var lastCall: Map<String, Any?>? = null
    var lastAudioRoute: Map<String, Any?>? = null
    var lastAudioRoutes: Map<String, Any?>? = null
    var telecomConnection: SimHubConnection? = null
    var telecomCallId: String? = null
    var activeActivity: WeakReference<MainActivity>? = null
    @Volatile
    var pendingOpenUpdateSheet: Boolean = false

    fun hasLiveCall(): Boolean = (lastCall?.get("call") as? Map<*, *>) != null

    fun onCoreEvent(event: Map<String, Any?>) {
        when (event["type"]) {
            "registration" -> lastRegistration = event
            "accounts" -> lastAccounts = event
            "audioRoute" -> lastAudioRoute = event
            "audioRoutes" -> lastAudioRoutes = event
            "call" -> {
                val call = event["call"] as? Map<*, *>
                if (call == null) {
                    val ended = lastCall?.get("call") as? Map<*, *>
                    if (ended != null) PhoneCallService.recordEndedCall(ended, event)
                }
                lastCall = event
                activeActivity?.get()?.syncLockScreenMode()
            }
        }
        PhoneCallService.onCoreEvent(event)
        bridge?.emitFromService(event)
    }

    fun onQrScannedItem(value: String) {
        bridge?.emitFromService(mapOf("type" to "qr_scan_item", "value" to value))
    }

    fun emitAuxEvent(event: Map<String, Any?>) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            bridge?.emitFromService(event)
        } else {
            Handler(Looper.getMainLooper()).post {
                bridge?.emitFromService(event)
            }
        }
    }
}
