package local.simhub.phone.sip

import local.simhub.phone.StoredSipAccount

/**
 * Engine-agnostic contract between Android service/bridge layers and the
 * underlying native SIP UA implementation ([BaresipCore]).
 */
interface NativeSipCore {
    fun isSpeakerOn(): Boolean
    fun currentAudioRoute(): String
    fun pendingUserAudioRoute(): String?
    fun clearPendingUserAudioRoute()
    fun hasPendingUserSpeakerOverride(): Boolean
    fun clearPendingUserSpeakerOverride()

    fun initialize(values: Map<*, *>)
    fun syncAccounts(accounts: List<StoredSipAccount>, registerNow: Boolean)
    fun registerAll()
    fun ensureRegistered(fromTimer: Boolean = false)
    fun keepAliveOrRefresh(forceRegister: Boolean = false)
    fun onPushWakeup(targetExtension: String = "")
    fun onNetworkChanged()
    fun onNetworkLost()
    fun unregisterAll()
    fun accountsPayload(): List<Map<String, Any?>>

    fun dial(number: String, accountKey: String? = null)
    fun answer(callId: String)
    fun hangup(callId: String? = null)
    fun setMute(value: Boolean)
    fun setHold(value: Boolean)
    fun setRecording(enabled: Boolean): Boolean = false
    fun setAudioRoute(route: String)
    fun syncHardwareAudioRoute(route: String)
    fun emitAudioRoutes(routes: List<Map<String, Any?>>)
    fun resetCallAudioState()
    fun sendDtmf(digit: String)
    fun dispose()
}
