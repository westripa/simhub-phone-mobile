package local.simhub.phone

import android.content.ComponentName
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.telecom.CallAudioState
import android.telecom.Connection
import android.telecom.ConnectionRequest
import android.telecom.ConnectionService
import android.telecom.DisconnectCause
import android.telecom.PhoneAccount
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.util.Log
import local.simhub.phone.audio.IncomingRingController
import local.simhub.phone.sip.OutgoingDial

/**
 * Self-managed ConnectionService. Telecom uses it to treat the SIP call as a
 * real call for audio routing, audio focus, Bluetooth and call state. The app
 * keeps its own notification/UI because self-managed accounts do not use the
 * system dialer UI.
 */
class SimHubConnectionService : ConnectionService() {
    companion object {
        private const val TAG = "SimHubTelecom"
        private const val ACCOUNT_ID = "simhub-phone"
        private const val EXTRA_CALL_ID = "simhub.call_id"
        private const val EXTRA_NUMBER = "simhub.number"
        private const val EXTRA_ATTEMPT = "simhub.dial_attempt"

        fun accountHandle(context: Context): PhoneAccountHandle =
            PhoneAccountHandle(
                ComponentName(context, SimHubConnectionService::class.java),
                ACCOUNT_ID,
            )

        fun ensureRegistered(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val telecom = context.getSystemService(TelecomManager::class.java) ?: return
            val account = PhoneAccount.builder(accountHandle(context), "SimHub Phone")
                .setCapabilities(PhoneAccount.CAPABILITY_SELF_MANAGED)
                .setSupportedUriSchemes(listOf("tel"))
                .build()
            try {
                telecom.registerPhoneAccount(account)
            } catch (error: Exception) {
                Log.e(TAG, "registerPhoneAccount failed", error)
            }
        }

        fun reportIncoming(context: Context, callId: String, peer: String) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val telecom = context.getSystemService(TelecomManager::class.java) ?: return
            val address = Uri.fromParts("tel", peer.ifBlank { "unknown" }, null)
            val extras = Bundle().apply {
                putString(EXTRA_CALL_ID, callId)
                putParcelable(TelecomManager.EXTRA_INCOMING_CALL_ADDRESS, address)
            }
            try {
                telecom.addNewIncomingCall(accountHandle(context), extras)
                Log.i(TAG, "reported incoming call to telecom")
            } catch (error: Exception) {
                Log.e(TAG, "addNewIncomingCall failed", error)
            }
        }

        internal fun place(context: Context, request: OutgoingDial) {
            if (!request.begin(context)) return
            val telecom = context.getSystemService(TelecomManager::class.java)
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || telecom == null) {
                OutgoingDial.take(request.id)?.dial()
                return
            }
            try {
                val extras = Bundle().apply {
                    putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, accountHandle(context))
                    putBundle(TelecomManager.EXTRA_OUTGOING_CALL_EXTRAS, Bundle().apply {
                        putString(EXTRA_ATTEMPT, request.id)
                    })
                }
                telecom.placeCall(Uri.fromParts("tel", request.number, null), extras)
            } catch (error: Exception) {
                OutgoingDial.reject(request.id)
            }
        }

        private fun attemptId(request: ConnectionRequest): String? =
            request.extras?.getString(EXTRA_ATTEMPT)
                ?: request.extras?.getBundle(TelecomManager.EXTRA_OUTGOING_CALL_EXTRAS)?.getString(EXTRA_ATTEMPT)

    }

    override fun onCreateIncomingConnection(
        connectionManagerPhoneAccount: PhoneAccountHandle?,
        request: ConnectionRequest,
    ): Connection {
        val callId = request.extras?.getString(EXTRA_CALL_ID).orEmpty()
        val connection = SimHubConnection(callId, request.address, incoming = true)
        PhoneRuntime.telecomConnection = connection
        return connection
    }

    override fun onCreateIncomingConnectionFailed(
        connectionManagerPhoneAccount: PhoneAccountHandle?,
        request: ConnectionRequest,
    ) {
        PhoneRuntime.telecomConnection = null
        Log.e(TAG, "incoming connection failed")
    }

    override fun onCreateOutgoingConnection(
        connectionManagerPhoneAccount: PhoneAccountHandle?,
        request: ConnectionRequest,
    ): Connection? {
        // Never let a delayed or duplicate callback originate a second call.
        val id = attemptId(request)
        if (id == null) {
            OutgoingDial.reject(null)
            return null
        }
        val dial = OutgoingDial.take(id) ?: return null
        if (request.address?.schemeSpecificPart.isNullOrBlank()) {
            dial.fail("INVALID_DESTINATION")
            return null
        }
        if (PhoneRuntime.hasLiveCall()) {
            dial.fail("CALL_BUSY")
            return null
        }
        val connection = SimHubConnection("", request.address, incoming = false)
        if (!dial.dial()) {
            connection.markEnded(DisconnectCause.ERROR)
            return connection
        }
        PhoneRuntime.telecomConnection = connection
        PhoneRuntime.telecomCallId = null
        return connection
    }

    override fun onCreateOutgoingConnectionFailed(
        connectionManagerPhoneAccount: PhoneAccountHandle?,
        request: ConnectionRequest,
    ) {
        OutgoingDial.reject(attemptId(request))
    }
}

class SimHubConnection(
    private val callId: String,
    address: Uri?,
    private val incoming: Boolean,
) : Connection() {
    init {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            setConnectionProperties(PROPERTY_SELF_MANAGED)
        }
        setConnectionCapabilities(CAPABILITY_MUTE)
        setAudioModeIsVoip(true)
        if (address != null) {
            setAddress(address, TelecomManager.PRESENTATION_ALLOWED)
            setCallerDisplayName(address.schemeSpecificPart, TelecomManager.PRESENTATION_ALLOWED)
        }
        if (incoming) setRinging() else setDialing()
    }

    override fun onAnswer() {
        PhoneRuntime.context?.let { IncomingRingController.stopRinging(it) }
        if (callId.isNotBlank()) {
            PhoneRuntime.core?.answer(callId)
            setActive()
        }
    }

    override fun onReject() {
        PhoneRuntime.context?.let { IncomingRingController.stopRinging(it) }
        hangup()
        setDisconnected(DisconnectCause(DisconnectCause.REJECTED))
        destroy()
    }

    override fun onDisconnect() {
        PhoneRuntime.context?.let { IncomingRingController.stopRinging(it) }
        hangup()
        setDisconnected(DisconnectCause(DisconnectCause.LOCAL))
        destroy()
    }

    override fun onAbort() {
        PhoneRuntime.context?.let { IncomingRingController.stopRinging(it) }
        hangup()
        setDisconnected(DisconnectCause(DisconnectCause.CANCELED))
        destroy()
    }

    private fun hangup() {
        PhoneRuntime.core?.hangup(callId.takeIf { it.isNotBlank() })
    }

    fun markActive() {
        PhoneRuntime.context?.let { IncomingRingController.stopRinging(it) }
        if (state != STATE_ACTIVE) setActive()
    }

    fun isSystemSpeakerActive(): Boolean =
        callAudioState?.route == CallAudioState.ROUTE_SPEAKER

    fun currentSystemRoute(): String? = when (callAudioState?.route) {
        CallAudioState.ROUTE_SPEAKER -> "speaker"
        CallAudioState.ROUTE_BLUETOOTH -> "bluetooth"
        CallAudioState.ROUTE_WIRED_HEADSET -> "wired"
        CallAudioState.ROUTE_EARPIECE -> "earpiece"
        else -> null
    }

    override fun onCallAudioStateChanged(state: CallAudioState?) {
        super.onCallAudioStateChanged(state)
        val audioState = state ?: return
        val routeName = when (audioState.route) {
            CallAudioState.ROUTE_SPEAKER -> "speaker"
            CallAudioState.ROUTE_BLUETOOTH -> "bluetooth"
            CallAudioState.ROUTE_WIRED_HEADSET -> "wired"
            else -> "earpiece"
        }
        Log.i("SimHubTelecom", "onCallAudioStateChanged route=$routeName")
        val core = PhoneRuntime.core ?: return
        val pending = core.pendingUserAudioRoute()
        if (pending != null && pending != routeName && routeName == "earpiece") {
            setCallAudioRoute(pending)
            return
        }
        if (pending == routeName) {
            core.clearPendingUserAudioRoute()
        }
        core.syncHardwareAudioRoute(routeName)
        PhoneRuntime.context?.let { ctx ->
            core.emitAudioRoutes(local.simhub.phone.audio.AudioRouteHelper.listAvailableRoutes(ctx))
        }
    }

    fun setSpeaker(on: Boolean) {
        setCallAudioRoute(if (on) "speaker" else "earpiece")
    }

    fun setCallAudioRoute(route: String) {
        val target = when (route.trim().lowercase()) {
            "speaker" -> CallAudioState.ROUTE_SPEAKER
            "bluetooth" -> CallAudioState.ROUTE_BLUETOOTH
            "wired" -> CallAudioState.ROUTE_WIRED_HEADSET
            else -> CallAudioState.ROUTE_EARPIECE
        }
        setAudioRoute(target)
    }

    fun markEnded(cause: Int = DisconnectCause.REMOTE) {
        PhoneRuntime.context?.let { IncomingRingController.stopRinging(it) }
        if (state == STATE_DISCONNECTED) return
        setDisconnected(DisconnectCause(cause))
        destroy()
    }
}
