package local.simhub.phone.sip

import android.content.Context
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import local.simhub.phone.PhoneRuntime
import local.simhub.phone.StoredSipAccount
import local.simhub.phone.audio.AudioRouteHelper
import local.simhub.phone.audio.CallRecorder
import local.simhub.phone.audio.SoundSettingsStore
import java.io.File
import java.net.Inet4Address
import java.net.Inet6Address
import java.security.KeyStore
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

private data class ManagedBaresipAccount(
    val stored: StoredSipAccount,
    val signature: String,
    val uaPtr: Long,
)

private data class PendingInviteMeta(
    val uaPtr: Long,
    val remoteUri: String,
    val headers: Map<String, String>,
    val reasons: List<String>,
)

private class ActiveBaresipCall(
    val uaPtr: Long,
    var callPtr: Long,
    val accountKey: String,
    val incoming: Boolean,
    val callUid: String = UUID.randomUUID().toString(),
) {
    var sipCallId: String = ""
    var disconnected: Boolean = false
    var peer: String = ""
    var ownNumber: String = ""
    var lineLabel: String = ""
    var phase: String = if (incoming) "incoming" else "dialing"
    var held: Boolean = false
    var recording: Boolean = false
    var recordingStartedAt: String? = null
    var lastRecordingPath: String? = null
    var lastRecordingDurationMs: Long? = null
    var lineId: String? = null
    var transferSource: String? = null
    var transferReason: String? = null
    var riskLevel: String? = null
    var riskTag: String? = null
    var gatewayCallId: String? = null
    val startedAt: String = Instant.now().toString()
    var answeredAt: String? = null
    var localHangupRequested: Boolean = false
    val sipReasons: MutableList<String> = mutableListOf()
}

/**
 * Multi-account baresip + libre SIP UA engine implementing [NativeSipCore].
 *
 * Parity with PjsipCore:
 * - Precomputed MD5 HA1 Digest auth (via BSD-licensed libre HA1 patch) & password auth
 * - SIP/TLS (TLS 1.2/1.3) with Android system CA bundle + mandatory SDES-SRTP (`srtp-mand`)
 * - Opus (16 kHz / 24 kbps / FEC / DTX off) + G.711 fallback over Android AAudio (API 28+,
 *   hardware VOICE_COMMUNICATION AEC/NS/AGC) with OpenSL ES fallback on older platforms
 * - Device multiplex mode (`X-SimHub-From-Number` outbound, `X-SimHub-Own-Number` inbound)
 * - Anti-fraud / AI transfer metadata headers (`X-SimHub-Risk-*`, `X-SimHub-Transfer*`)
 * - Full SIP `Reason` header capture on INVITE/CANCEL/BYE/failure responses
 * - Single-call microphone exclusivity (486 Busy Here), hold/unhold, mute, RFC 4733 DTMF
 * - SIP OPTIONS keepalive, network-change transport reset & DNS refresh, exponential backoff
 */
class BaresipCore(private val emitEvent: (Map<String, Any?>) -> Unit) : NativeSipCore, BaresipEventSink {
    companion object {
        private const val TAG = "BaresipCore"
        private const val REGISTER_WAVE_BATCH_SIZE = 4
        private const val REGISTER_WAVE_INTERVAL_MS = 60L
        private const val KEEPALIVE_PROBE_MIN_IDLE_MS = 10_000L
        private const val KEEPALIVE_PROBE_TIMEOUT_MS = 12_000L
        private const val FORCE_REFRESH_MIN_IDLE_MS = 15_000L
        private const val UDP_FORCE_REFRESH_MIN_AGE_MS = 90_000L
        private const val REGISTERING_STALL_TIMEOUT_MS = 12_000L
        private const val UNREGISTER_DRAIN_DELAY_MS = 2_000L
        private const val IDLE_ENGINE_SHUTDOWN_DELAY_MS = 2_500L
        private const val AUTH_COOLDOWN_THRESHOLD = 3
        private const val AUTH_COOLDOWN_MS = 300_000L
        private const val MAX_TRACKED_REASON_CALLS = 32
    }

    private val main = Handler(Looper.getMainLooper())
    private val callLock = Any()

    @Volatile
    private var engineStarted = false
    private var engineVerifyServer = true
    private var engineNullAudio = false
    @Volatile
    private var shuttingDown = false

    private val storedOrder = mutableListOf<StoredSipAccount>()
    @Volatile
    private var storedSnapshot: List<StoredSipAccount> = emptyList()
    private val managedAccounts = LinkedHashMap<String, ManagedBaresipAccount>()
    private val managedBySipKey = ConcurrentHashMap<String, ManagedBaresipAccount>()
    private val sipKeyByUaPtr = ConcurrentHashMap<Long, String>()
    private val drainingUas = LinkedHashMap<Long, Pair<String, Runnable>>()
    private val regStates = LinkedHashMap<String, String>()
    private val regReasons = LinkedHashMap<String, String?>()
    private val authRejectCounts = HashMap<String, Int>()
    private val authCooldownUntilMs = HashMap<String, Long>()
    private val lastTransportActivityAtMs = HashMap<String, Long>()
    private val lastRegisteredAtMs = HashMap<String, Long>()
    private val registeringSinceMs = HashMap<String, Long>()
    private val keepAliveProbeSentAtMs = HashMap<String, Long>()
    private val pendingInvites = ConcurrentHashMap<String, PendingInviteMeta>()
    private val observedReasonsByCallId = ConcurrentHashMap<String, MutableList<String>>()

    private var regWaveGen = 0
    @Volatile
    private var pendingRegRefreshAfterCall = false

    private var activeCall: ActiveBaresipCall? = null
    private val callRecorder = CallRecorder()
    @Volatile
    private var muted = false
    private var currentAudioRoute = "earpiece"
    private var pendingUserAudioRoute: String? = null
    private val audioFxLock = Any()
    private var hwAec: AcousticEchoCanceler? = null
    private var hwNs: NoiseSuppressor? = null
    private var hwAgc: AutomaticGainControl? = null
    private var hwFxSessionId: Int = 0

    private var retryAttempt = 0
    private var retryScheduled = false
    private var transportsResetNeeded = false
    private val retryDelaysMs = longArrayOf(2_000L, 5_000L, 10_000L, 20_000L, 30_000L)
    private val retryRunnable = Runnable {
        retryScheduled = false
        ensureRegistered(fromTimer = true)
    }
    private val registerWatchdogRunnable = Runnable {
        checkStalledRegistrations(SystemClock.elapsedRealtime())
    }
    private val idleShutdownRunnable = Runnable {
        if (!shuttingDown && engineStarted && managedAccounts.isEmpty() &&
            synchronized(callLock) { activeCall == null }
        ) {
            Log.i(TAG, "no active SIP accounts remain after unregister drain; shutting down baresip engine")
            shutdownEngineOnly()
        }
    }

    override fun isSpeakerOn(): Boolean = currentAudioRoute == "speaker"

    override fun currentAudioRoute(): String = currentAudioRoute

    override fun pendingUserAudioRoute(): String? = pendingUserAudioRoute

    override fun clearPendingUserAudioRoute() {
        pendingUserAudioRoute = null
    }

    override fun hasPendingUserSpeakerOverride(): Boolean = pendingUserAudioRoute == "speaker"

    override fun clearPendingUserSpeakerOverride() {
        if (pendingUserAudioRoute == "speaker") {
            pendingUserAudioRoute = null
        }
    }

    override fun initialize(values: Map<*, *>) {
        val nullAudio = values["null_audio"] == true
        val allowSelfSigned = values["allow_self_signed_tls"] == true
        ensureEngine(nullAudio = nullAudio, allowSelfSignedTls = allowSelfSigned)
        emit(mapOf("type" to "registration", "state" to "unregistered"))
    }

    override fun syncAccounts(accounts: List<StoredSipAccount>, registerNow: Boolean) {
        main.removeCallbacks(idleShutdownRunnable)
        local.simhub.phone.mobile.DeviceAccess.configure(accounts)
        storedOrder.clear()
        storedOrder.addAll(accounts)
        storedSnapshot = accounts.toList()

        val anySelfSigned = accounts.any { it.enabled && it.allowSelfSignedTls }
        val anyNullAudio = accounts.any { it.enabled && it.nullAudio }
        val needActiveEngine = accounts.any { it.enabled && it.hasCredential }

        if (needActiveEngine) {
            if (engineStarted &&
                synchronized(callLock) { activeCall == null } &&
                (engineVerifyServer != !anySelfSigned || engineNullAudio != anyNullAudio)
            ) {
                shutdownEngineOnly()
            }
            ensureEngine(nullAudio = anyNullAudio, allowSelfSignedTls = anySelfSigned)
            refreshAndroidDns()
        }

        val desiredByKey = accounts.associateBy { it.accountKey }
        val enabledBySipKey = LinkedHashMap<String, MutableList<StoredSipAccount>>()
        for (acc in accounts) {
            if (acc.enabled && acc.hasCredential) {
                enabledBySipKey.getOrPut(acc.sipTransportKey()) { mutableListOf() }.add(acc)
            }
        }

        val keysToRemove = managedAccounts.keys.filter { sipKey ->
            val group = enabledBySipKey[sipKey]
            group == null || managedAccounts[sipKey]?.signature != group.first().configSignature()
        }
        for (sipKey in keysToRemove) {
            clearAuthRejection(sipKey)
            lastTransportActivityAtMs.remove(sipKey)
            lastRegisteredAtMs.remove(sipKey)
            registeringSinceMs.remove(sipKey)
            keepAliveProbeSentAtMs.remove(sipKey)
            val existing = managedAccounts.remove(sipKey) ?: continue
            managedBySipKey.remove(sipKey)
            sipKeyByUaPtr.remove(existing.uaPtr)
            if (enabledBySipKey.containsKey(sipKey)) {
                // Config changed in-place and is about to be recreated immediately.
                flushDrainingUas(sipKey)
                runCatching { BaresipNative.nativeUaUnregister(existing.uaPtr) }
                runCatching { BaresipNative.nativeUaDestroy(existing.uaPtr) }
            } else {
                // Account removed or disabled: keep the UA alive briefly after unregistering
                // so Digest 401 -> authenticated REGISTER (Expires: 0) completes on the wire.
                scheduleUaDrainDestroy(sipKey, existing.uaPtr)
            }
        }
        authRejectCounts.keys.retainAll(enabledBySipKey.keys)
        authCooldownUntilMs.keys.retainAll(enabledBySipKey.keys)
        lastTransportActivityAtMs.keys.retainAll(enabledBySipKey.keys)
        lastRegisteredAtMs.keys.retainAll(enabledBySipKey.keys)
        registeringSinceMs.keys.retainAll(enabledBySipKey.keys)
        keepAliveProbeSentAtMs.keys.retainAll(enabledBySipKey.keys)

        regStates.keys.retainAll(desiredByKey.keys)
        regReasons.keys.retainAll(desiredByKey.keys)

        for (acc in accounts) {
            if (!acc.enabled || !acc.hasCredential || !engineStarted) {
                regStates[acc.accountKey] = "unregistered"
                regReasons[acc.accountKey] = if (!acc.hasCredential && acc.enabled) "缺少凭据" else null
            }
        }

        val toRegisterKeys = mutableListOf<String>()
        if (engineStarted) {
            for ((sipKey, group) in enabledBySipKey) {
                val representative = group.first()
                val existing = managedAccounts[sipKey]
                if (existing != null) {
                    val updated = existing.copy(stored = representative)
                    managedAccounts[sipKey] = updated
                    managedBySipKey[sipKey] = updated
                    val sharedState = group.mapNotNull { regStates[it.accountKey] }
                        .firstOrNull { it == "registered" || it == "registering" }
                        ?: group.mapNotNull { regStates[it.accountKey] }.firstOrNull()
                        ?: "unregistered"
                    val sharedReason = if (sharedState == "failed") {
                        group.mapNotNull { regReasons[it.accountKey] }.firstOrNull()
                    } else {
                        null
                    }
                    for (member in group) {
                        regStates[member.accountKey] = sharedState
                        regReasons[member.accountKey] = sharedReason
                    }
                    if (registerNow && sharedState != "registered" && sharedState != "registering" && !isAuthInCooldown(sipKey)) {
                        toRegisterKeys.add(sipKey)
                    }
                    continue
                }
                flushDrainingUas(sipKey)
                if (createManagedAccount(sipKey, representative, group) && registerNow) {
                    toRegisterKeys.add(sipKey)
                }
            }
        }

        emitAccountsSnapshot()
        emitAggregateRegistration()
        if (toRegisterKeys.isNotEmpty()) {
            scheduleRegisterWave(toRegisterKeys)
        }
        if (!needActiveEngine && engineStarted && managedAccounts.isEmpty()) {
            main.postDelayed(idleShutdownRunnable, IDLE_ENGINE_SHUTDOWN_DELAY_MS)
        }
    }

    override fun registerAll() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { registerAll() }
            return
        }
        if (!engineStarted) {
            if (storedOrder.any { it.enabled && it.hasCredential }) {
                syncAccounts(storedOrder.toList(), registerNow = true)
            }
            return
        }
        refreshAndroidDns()
        clearAllAuthRejections()
        val keys = managedAccounts.keys.toList()
        if (keys.isEmpty()) {
            if (storedOrder.any { it.enabled && it.hasCredential }) {
                syncAccounts(storedOrder.toList(), registerNow = true)
            }
            return
        }
        scheduleRegisterWave(keys)
    }

    override fun ensureRegistered(fromTimer: Boolean) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { ensureRegistered(fromTimer) }
            return
        }
        if (!engineStarted || shuttingDown) return
        val pendingKeys = managedAccounts.keys.filter { sipKey ->
            if (isAuthInCooldown(sipKey)) return@filter false
            val group = storedOrder.filter { it.enabled && it.hasCredential && it.sipTransportKey() == sipKey }
            group.isNotEmpty() && group.any { regStates[it.accountKey] != "registered" }
        }
        if (pendingKeys.isEmpty()) {
            retryAttempt = 0
            retryScheduled = false
            return
        }
        if (fromTimer || transportsResetNeeded) {
            val addrCount = refreshAndroidNetworkConfig()
            if (transportsResetNeeded && addrCount > 0 && synchronized(callLock) { activeCall == null }) {
                val err = runCatching {
                    BaresipNative.nativeResetTransports(reRegister = false, reinvite = false)
                }.getOrDefault(-1)
                transportsResetNeeded = (err != 0)
                Log.i(TAG, "rebuilt baresip transports before retry addrCount=$addrCount err=$err")
            }
        }
        scheduleRegisterWave(pendingKeys)
    }

    override fun keepAliveOrRefresh(forceRegister: Boolean) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { keepAliveOrRefresh(forceRegister) }
            return
        }
        if (!engineStarted || shuttingDown) return
        if (synchronized(callLock) { activeCall != null }) return

        val now = SystemClock.elapsedRealtime()
        checkStalledRegistrations(now)
        ensureRegistered(fromTimer = false)

        val streamKeys = registeredStreamSipKeys()
        val udpDueKeys = registeredUdpSipKeysDueForRefresh(now, forceRegister)

        if (forceRegister) {
            val staleStreamKeys = streamKeys.filter { sipKey ->
                val last = lastTransportActivityAtMs[sipKey] ?: 0L
                now - last >= FORCE_REFRESH_MIN_IDLE_MS
            }
            val refreshKeys = (staleStreamKeys + udpDueKeys).distinct()
            if (refreshKeys.isNotEmpty()) {
                Log.i(
                    TAG,
                    "proactively refreshing ${refreshKeys.size} SIP account(s) after wake/alarm (stream=${staleStreamKeys.size}, udp=${udpDueKeys.size})",
                )
                refreshAndroidNetworkConfig()
                scheduleRegisterWave(refreshKeys)
            }
            return
        }

        if (udpDueKeys.isNotEmpty()) {
            Log.i(TAG, "proactively renewing ${udpDueKeys.size} UDP SIP account(s) before expiry")
            refreshAndroidNetworkConfig()
            scheduleRegisterWave(udpDueKeys)
        }
        if (streamKeys.isEmpty()) return

        val timedOutKeys = mutableListOf<String>()
        for (sipKey in streamKeys) {
            val probeAt = keepAliveProbeSentAtMs[sipKey]
            if (probeAt != null) {
                if (now - probeAt >= KEEPALIVE_PROBE_TIMEOUT_MS) {
                    Log.w(TAG, "keepalive OPTIONS timed out account=${maskId(sipKey)}")
                    keepAliveProbeSentAtMs.remove(sipKey)
                    timedOutKeys.add(sipKey)
                }
                continue
            }
            val lastActivity = lastTransportActivityAtMs[sipKey] ?: 0L
            if (now - lastActivity < KEEPALIVE_PROBE_MIN_IDLE_MS) continue

            val managed = managedAccounts[sipKey] ?: continue
            val targetUri = "sip:${managed.stored.domain};transport=${managed.stored.transport}"
            val err = runCatching {
                BaresipNative.nativeUaSendOptions(managed.uaPtr, targetUri)
            }.getOrDefault(-1)
            if (err == 0) {
                keepAliveProbeSentAtMs[sipKey] = now
            } else {
                Log.w(TAG, "keepalive OPTIONS failed account=${maskId(sipKey)} err=$err")
                timedOutKeys.add(sipKey)
            }
        }
        if (timedOutKeys.isNotEmpty()) {
            recoverStreamAccounts(timedOutKeys, reason = "keepalive_timeout")
        }
    }

    override fun onPushWakeup(targetExtension: String) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { onPushWakeup(targetExtension) }
            return
        }
        if (shuttingDown) return
        if (!engineStarted) {
            if (storedOrder.any { it.enabled && it.hasCredential }) {
                syncAccounts(storedOrder.toList(), registerNow = true)
            }
            return
        }
        Log.i(TAG, "push wakeup received target=${maskId(targetExtension)}")
        refreshAndroidNetworkConfig()
        if (synchronized(callLock) { activeCall == null }) {
            // Reset stale sockets without letting baresip burst-register all UAs at once;
            // scheduleRegisterWave handles throttled registration immediately after.
            val err = runCatching { BaresipNative.nativeResetTransports(reRegister = false, reinvite = false) }
                .getOrDefault(-1)
            transportsResetNeeded = (err != 0)
            scheduleRegisterWave(managedAccounts.keys.toList())
        }
    }

    override fun onNetworkChanged() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { onNetworkChanged() }
            return
        }
        if (!engineStarted || shuttingDown) return
        main.removeCallbacks(retryRunnable)
        main.removeCallbacks(registerWatchdogRunnable)
        retryScheduled = false
        retryAttempt = 0
        keepAliveProbeSentAtMs.clear()
        registeringSinceMs.clear()
        clearAllAuthRejections()

        val addrCount = refreshAndroidNetworkConfig()
        if (addrCount == 0) {
            Log.i(TAG, "network changed but no usable local IP yet; waiting for link properties")
            transportsResetNeeded = true
            return
        }
        val hasActive = synchronized(callLock) { activeCall != null }
        Log.i(TAG, "network changed; refreshed $addrCount local IP(s) and resetting baresip transports (activeCall=$hasActive)")
        val err = runCatching {
            BaresipNative.nativeResetTransports(reRegister = false, reinvite = hasActive)
        }.getOrDefault(-1)
        transportsResetNeeded = (err != 0)
        if (err != 0) {
            Log.w(TAG, "nativeResetTransports returned err=$err")
        }
        if (hasActive) {
            pendingRegRefreshAfterCall = true
        } else {
            for (acc in storedOrder) {
                if (acc.enabled && acc.hasCredential) {
                    regStates[acc.accountKey] = "registering"
                    regReasons[acc.accountKey] = null
                }
            }
            emitAccountsSnapshot()
            emitAggregateRegistration()
            scheduleRegisterWave(managedAccounts.keys.toList())
        }
    }

    override fun onNetworkLost() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { onNetworkLost() }
            return
        }
        if (!engineStarted || shuttingDown) return
        Log.i(TAG, "default network lost; flushing stale baresip transports")
        regWaveGen++
        main.removeCallbacks(retryRunnable)
        main.removeCallbacks(registerWatchdogRunnable)
        retryScheduled = false
        retryAttempt = 0
        keepAliveProbeSentAtMs.clear()
        registeringSinceMs.clear()
        lastRegisteredAtMs.clear()
        transportsResetNeeded = true
        val hasActive = synchronized(callLock) { activeCall != null }
        if (!hasActive) {
            runCatching { BaresipNative.nativeSetLocalAddresses(emptyArray(), emptyArray()) }
            runCatching { BaresipNative.nativeResetTransports(reRegister = false, reinvite = false) }
        }
        for (acc in storedOrder) {
            if (acc.enabled && acc.hasCredential) {
                regStates[acc.accountKey] = "failed"
                regReasons[acc.accountKey] = "网络已断开"
            }
        }
        emitAccountsSnapshot()
        emitAggregateRegistration(reason = "网络已断开")
    }

    override fun unregisterAll() {
        regWaveGen++
        main.removeCallbacks(retryRunnable)
        main.removeCallbacks(registerWatchdogRunnable)
        retryScheduled = false
        registeringSinceMs.clear()
        lastRegisteredAtMs.clear()
        for ((_, managed) in managedAccounts) {
            runCatching { BaresipNative.nativeUaUnregister(managed.uaPtr) }
        }
        for (acc in storedOrder) {
            regStates[acc.accountKey] = "unregistered"
            regReasons[acc.accountKey] = null
        }
        emitAccountsSnapshot()
        emitAggregateRegistration()
    }

    override fun accountsPayload(): List<Map<String, Any?>> = storedOrder.map { acc ->
        acc.toFlutterMap(
            registrationState = regStates[acc.accountKey] ?: "unregistered",
            reason = regReasons[acc.accountKey],
        )
    }

    override fun dial(number: String, accountKey: String?) {
        if (!engineStarted) throw DialFailure("CORE_UNAVAILABLE")
        val (cfg, targetAccount) = selectDialAccount(accountKey) ?: throw DialFailure("NO_ACCOUNT")
        local.simhub.phone.mobile.DeviceAccess.blocked(cfg.accountKey)?.let { throw DialFailure(it) }
        val cleanTarget = number.trim()
        if (cleanTarget.isEmpty() || cleanTarget.any { it.isISOControl() }) {
            throw DialFailure("INVALID_DESTINATION")
        }
        val destination = if (cleanTarget.startsWith("sip:", ignoreCase = true) ||
            cleanTarget.startsWith("sips:", ignoreCase = true)
        ) cleanTarget else "sip:$cleanTarget@${cfg.domain}"

        val caller = if (cfg.multiplex) cfg.phoneNumber.trim() else ""
        if (cfg.multiplex && (caller.isEmpty() || caller.any { it.isISOControl() })) {
            throw DialFailure("OUTBOUND_NUMBER_REQUIRED")
        }
        val call = ActiveBaresipCall(
            uaPtr = targetAccount.uaPtr,
            callPtr = 0L,
            accountKey = cfg.accountKey,
            incoming = false,
        ).apply {
            peer = cleanTarget
            ownNumber = cfg.displayNumber
            lineLabel = cfg.label.ifBlank { cfg.displayNumber }
        }
        synchronized(callLock) {
            if (activeCall != null) throw DialFailure("CALL_BUSY")
            activeCall = call
        }

        val result = LongArray(1)
        try {
            syncInitialCallAudioState()
            val status = BaresipNative.nativeDialWithCaller(call.uaPtr, destination, caller, result)
            if (status != 0 || result[0] == 0L) {
                throw DialFailure("BARESIP_ERROR", status.takeIf { it in 1..65535 })
            }
        } catch (error: Exception) {
            synchronized(callLock) {
                // A synchronous CALL_CLOSED already delivered the actual SIP rejection.
                if (call.disconnected) return
                call.disconnected = true
                if (activeCall === call) activeCall = null
            }
            releaseHardwareAudioEffects()
            resetCallAudioState()
            // OutgoingDial owns the method reply and single failed history record.
            throw error
        }
        synchronized(callLock) {
            if (call.disconnected || activeCall !== call) return
            call.callPtr = result[0]
            if (call.phase == "dialing") emit(callEvent(call))
        }
    }

    override fun answer(callId: String) {
        val call = synchronized(callLock) { activeCall } ?: return
        if (callId.isNotBlank() && call.callUid != callId) return
        if (call.callPtr == 0L) return
        BaresipNative.nativeAnswer(call.uaPtr, call.callPtr)
    }

    override fun hangup(callId: String?) {
        val call = synchronized(callLock) {
            val current = activeCall
            current?.localHangupRequested = true
            current
        }
        if (call == null) {
            resetCallAudioState()
            emit(
                mapOf(
                    "type" to "call",
                    "call" to null,
                    "reason" to "Force hangup",
                    "local_hangup" to true,
                ),
            )
            return
        }
        val scode = if (call.incoming && call.phase == "incoming") 603 else 0
        val reason = if (scode == 603) "Decline" else ""
        if (call.callPtr != 0L) {
            runCatching {
                BaresipNative.nativeHangup(call.uaPtr, call.callPtr, scode, reason)
            }.onFailure { err ->
                Log.w(TAG, "hangup failed: ${err.message}")
                forceClearCall(call, reason = "Locally ended")
                return
            }
            main.postDelayed({
                forceClearCall(call, reason = "Hangup timeout")
            }, 1500L)
        } else {
            forceClearCall(call, reason = "Locally ended")
        }
    }

    override fun setMute(value: Boolean) {
        muted = value
        val callPtr = synchronized(callLock) { activeCall?.takeIf { !it.disconnected }?.callPtr ?: 0L }
        if (callPtr != 0L) {
            runCatching { BaresipNative.nativeSetMute(callPtr, value) }
        }
        val snapshot = synchronized(callLock) {
            activeCall?.takeIf { !it.disconnected }?.let { callEvent(it) }
        }
        if (snapshot != null) emit(snapshot)
    }

    override fun setHold(value: Boolean) {
        val call = synchronized(callLock) { activeCall?.takeIf { !it.disconnected } } ?: return
        if (call.held == value || call.callPtr == 0L) return
        val err = runCatching { BaresipNative.nativeSetHold(call.callPtr, value) }.getOrDefault(-1)
        if (err != 0) {
            Log.w(TAG, "setHold($value) failed err=$err")
            return
        }
        val snapshot = synchronized(callLock) {
            if (call.disconnected) null else {
                call.held = value
                callEvent(call)
            }
        }
        if (snapshot != null) emit(snapshot)
    }

    override fun setRecording(enabled: Boolean): Boolean {
        val ctx = PhoneRuntime.context ?: return false
        val call = synchronized(callLock) {
            activeCall?.takeIf { !it.disconnected && it.phase == "active" }
        } ?: return false
        if (enabled) {
            if (call.recording) return true
            val ok = callRecorder.start(ctx, call.peer)
            if (!ok) return false
            val snapshot = synchronized(callLock) {
                val cur = activeCall?.takeIf { it.callUid == call.callUid && !it.disconnected }
                    ?: return@synchronized null
                cur.recording = true
                cur.recordingStartedAt = Instant.now().toString()
                callEvent(cur)
            }
            if (snapshot != null) emit(snapshot)
            return true
        } else {
            val res = callRecorder.stop()
            val snapshot = synchronized(callLock) {
                val cur = activeCall?.takeIf { it.callUid == call.callUid && !it.disconnected }
                if (cur != null) {
                    cur.recording = false
                    cur.recordingStartedAt = null
                    if (res != null) {
                        cur.lastRecordingPath = res.path
                        cur.lastRecordingDurationMs = res.durationMs
                    }
                    callEvent(cur)
                } else {
                    null
                }
            }
            if (snapshot != null) emit(snapshot)
            return true
        }
    }

    override fun setAudioRoute(route: String) {
        val normalized = AudioRouteHelper.normalizeRoute(route)
        pendingUserAudioRoute = normalized
        currentAudioRoute = normalized
        emit(mapOf("type" to "audioRoute", "route" to normalized))
        val snapshot = synchronized(callLock) {
            activeCall?.takeIf { !it.disconnected }?.let { callEvent(it) }
        }
        if (snapshot != null) emit(snapshot)
    }

    override fun syncHardwareAudioRoute(route: String) {
        val normalized = AudioRouteHelper.normalizeRoute(route)
        if (pendingUserAudioRoute == normalized) {
            pendingUserAudioRoute = null
        }
        if (currentAudioRoute != normalized) {
            currentAudioRoute = normalized
            emit(mapOf("type" to "audioRoute", "route" to normalized))
            val snapshot = synchronized(callLock) {
                activeCall?.takeIf { !it.disconnected }?.let { callEvent(it) }
            }
            if (snapshot != null) emit(snapshot)
        }
    }

    override fun emitAudioRoutes(routes: List<Map<String, Any?>>) {
        emit(mapOf("type" to "audioRoutes", "routes" to routes))
    }

    override fun resetCallAudioState() {
        muted = false
        currentAudioRoute = "earpiece"
        pendingUserAudioRoute = null
        emit(mapOf("type" to "audioRoute", "route" to "earpiece"))
    }

    override fun sendDtmf(digit: String) {
        val ch = digit.trim().firstOrNull() ?: return
        val callPtr = synchronized(callLock) { activeCall?.takeIf { !it.disconnected }?.callPtr ?: 0L }
        if (callPtr != 0L) {
            runCatching { BaresipNative.nativeSendDtmf(callPtr, ch) }
        }
    }

    override fun dispose() {
        shuttingDown = true
        main.removeCallbacks(retryRunnable)
        main.removeCallbacks(registerWatchdogRunnable)
        main.removeCallbacks(idleShutdownRunnable)
        retryScheduled = false
        val call = synchronized(callLock) {
            val cur = activeCall
            activeCall = null
            cur
        }
        if (call != null && call.callPtr != 0L) {
            runCatching { BaresipNative.nativeHangup(call.uaPtr, call.callPtr, 0, "") }
        }
        releaseHardwareAudioEffects()
        shutdownEngineOnly()
        storedOrder.clear()
        storedSnapshot = emptyList()
        regStates.clear()
        regReasons.clear()
        shuttingDown = false
    }

    // ---- BaresipEventSink callbacks (invoked on native re_main thread) ----

    override fun onUaEvent(eventType: String, uaPtr: Long, text: String) {
        val sipKey = sipKeyByUaPtr[uaPtr] ?: return
        main.post {
            if (!managedAccounts.containsKey(sipKey)) return@post
            when (eventType) {
                "REGISTERING" -> {
                    val now = SystemClock.elapsedRealtime()
                    var changed = false
                    var anyNotRegistered = false
                    for (acc in storedOrder) {
                        if (acc.enabled && acc.hasCredential && acc.sipTransportKey() == sipKey) {
                            // Keep already-registered accounts in "registered" during silent
                            // periodic or wake-up refreshes so the UI never flickers or stalls.
                            if (regStates[acc.accountKey] != "registered") {
                                anyNotRegistered = true
                                if (regStates[acc.accountKey] != "registering" || regReasons[acc.accountKey] != null) {
                                    regStates[acc.accountKey] = "registering"
                                    regReasons[acc.accountKey] = null
                                    changed = true
                                }
                            }
                        }
                    }
                    if (anyNotRegistered) {
                        registeringSinceMs.putIfAbsent(sipKey, now)
                        scheduleRegisterWatchdog()
                    }
                    if (changed) {
                        emitAccountsSnapshot()
                        emitAggregateRegistration()
                    }
                }
                "REGISTER_OK" -> {
                    val now = SystemClock.elapsedRealtime()
                    keepAliveProbeSentAtMs.remove(sipKey)
                    registeringSinceMs.remove(sipKey)
                    clearAuthRejection(sipKey)
                    lastTransportActivityAtMs[sipKey] = now
                    lastRegisteredAtMs[sipKey] = now
                    for (acc in storedOrder) {
                        if (acc.enabled && acc.hasCredential && acc.sipTransportKey() == sipKey) {
                            regStates[acc.accountKey] = "registered"
                            regReasons[acc.accountKey] = null
                        }
                    }
                    emitAccountsSnapshot()
                    emitAggregateRegistration(code = 200, reason = "OK")
                    if (registeringSinceMs.isEmpty()) {
                        main.removeCallbacks(registerWatchdogRunnable)
                    }
                    if (!hasRetryableUnregisteredAccounts()) {
                        main.removeCallbacks(retryRunnable)
                        retryScheduled = false
                        retryAttempt = 0
                    }
                }
                "REGISTER_FAIL", "FALLBACK_FAIL" -> {
                    keepAliveProbeSentAtMs.remove(sipKey)
                    registeringSinceMs.remove(sipKey)
                    if (registeringSinceMs.isEmpty()) {
                        main.removeCallbacks(registerWatchdogRunnable)
                    }
                    val code = parseLeadingSipCode(text)
                    val reason = text.trim().ifBlank { "注册失败" }
                    if (isPermanentAuthFailure(code)) {
                        val count = (authRejectCounts[sipKey] ?: 0) + 1
                        authRejectCounts[sipKey] = count
                        if (count >= AUTH_COOLDOWN_THRESHOLD) {
                            authCooldownUntilMs[sipKey] = SystemClock.elapsedRealtime() + AUTH_COOLDOWN_MS
                            Log.w(
                                TAG,
                                "repeated SIP auth rejection account=${maskId(sipKey)} code=$code count=$count; cooling down ${AUTH_COOLDOWN_MS / 1000}s",
                            )
                        } else {
                            Log.w(
                                TAG,
                                "transient SIP auth rejection account=${maskId(sipKey)} code=$code count=$count/$AUTH_COOLDOWN_THRESHOLD; will retry",
                            )
                        }
                    }
                    for (acc in storedOrder) {
                        if (acc.enabled && acc.hasCredential && acc.sipTransportKey() == sipKey) {
                            regStates[acc.accountKey] = "failed"
                            regReasons[acc.accountKey] = reason
                        }
                    }
                    emitAccountsSnapshot()
                    emitAggregateRegistration(code = code.takeIf { it > 0 }, reason = reason)
                    scheduleRetryIfNeeded()
                }
                "UNREGISTERING" -> {
                    registeringSinceMs.remove(sipKey)
                    lastRegisteredAtMs.remove(sipKey)
                    if (registeringSinceMs.isEmpty()) {
                        main.removeCallbacks(registerWatchdogRunnable)
                    }
                    for (acc in storedOrder) {
                        if (acc.sipTransportKey() == sipKey) {
                            regStates[acc.accountKey] = "unregistered"
                            regReasons[acc.accountKey] = null
                        }
                    }
                    emitAccountsSnapshot()
                    emitAggregateRegistration()
                }
            }
        }
    }

    override fun onIncomingInvite(
        uaPtr: Long,
        sipCallId: String,
        remoteUri: String,
        headers: String,
    ): Int {
        val sipKey = sipKeyByUaPtr[uaPtr]
        if (sipKey == null || !managedBySipKey.containsKey(sipKey)) {
            Log.i(TAG, "rejected incoming call with 480 for removed or inactive SIP account")
            return 480
        }
        val parsedHeaders = parseHeaders(headers)
        val headerOwn = parsedHeaders["x-simhub-own-number"]?.takeIf { it.isNotBlank() }
        if (resolveInboundStoredAccount(sipKey, headerOwn) == null) {
            Log.i(TAG, "rejected incoming call with 480 for unbound or disabled own number")
            return 480
        }
        val isBusy = synchronized(callLock) { activeCall != null }
        if (isBusy) {
            Log.i(TAG, "rejected incoming call with 486 while call is active")
            return 486
        }
        val reasons = parseReasonHeaders(headers)
        if (sipCallId.isNotBlank()) {
            pendingInvites[sipCallId] = PendingInviteMeta(
                uaPtr = uaPtr,
                remoteUri = remoteUri,
                headers = parsedHeaders,
                reasons = reasons,
            )
        }
        return 0
    }

    override fun onCallReasonHeaders(sipCallId: String, reasonsText: String) {
        val cid = sipCallId.trim()
        if (cid.isEmpty() || reasonsText.isBlank()) return
        val parsed = parseReasonHeaders(reasonsText)
        if (parsed.isEmpty()) return

        synchronized(callLock) {
            val cur = activeCall
            if (cur != null && !cur.disconnected && cur.sipCallId == cid) {
                for (reason in parsed) {
                    if (!cur.sipReasons.contains(reason)) {
                        cur.sipReasons.add(reason)
                    }
                }
            }
        }

        if (observedReasonsByCallId.size >= MAX_TRACKED_REASON_CALLS && !observedReasonsByCallId.containsKey(cid)) {
            observedReasonsByCallId.keys.firstOrNull()?.let { observedReasonsByCallId.remove(it) }
        }
        val bucket = observedReasonsByCallId.getOrPut(cid) { mutableListOf() }
        synchronized(bucket) {
            for (reason in parsed) {
                if (!bucket.contains(reason)) {
                    bucket.add(reason)
                }
            }
        }
    }

    override fun onCallEvent(
        eventType: String,
        uaPtr: Long,
        callPtr: Long,
        sipCallId: String,
        peerUri: String,
        scode: Int,
        text: String,
    ) {
        Log.i(TAG, "call event=$eventType code=$scode")
        when (eventType) {
            "CALL_INCOMING" -> handleIncomingCallCreated(uaPtr, callPtr, sipCallId, peerUri)
            "CALL_OUTGOING" -> updateActiveCallPhase(uaPtr, callPtr, sipCallId, "dialing", peerUri)
            "CALL_RINGING", "CALL_PROGRESS" -> updateActiveCallPhase(uaPtr, callPtr, sipCallId, "ringing", peerUri)
            "CALL_ESTABLISHED" -> {
                updateActiveCallPhase(uaPtr, callPtr, sipCallId, "active", peerUri)
                if (muted && callPtr != 0L) {
                    runCatching { BaresipNative.nativeSetMute(callPtr, true) }
                }
                val ctx = PhoneRuntime.context
                if (ctx != null && SoundSettingsStore.load(ctx).autoRecordCalls) {
                    main.post { setRecording(true) }
                }
            }
            "CALL_HOLD" -> updateActiveCallHold(callPtr, true)
            "CALL_RESUME" -> updateActiveCallHold(callPtr, false)
            "AUDIO_ERROR" -> {
                Log.w(TAG, "baresip audio error: $text")
            }
            "CALL_CLOSED" -> {
                val extraReasons = extractClosedEventReasons(sipCallId, text)
                val call = synchronized(callLock) {
                    val cur = activeCall
                    if (cur != null && cur.uaPtr == uaPtr && callPtr != 0L && cur.callPtr == callPtr &&
                        (cur.sipCallId.isBlank() || sipCallId.isBlank() || cur.sipCallId == sipCallId)
                    ) {
                        for (reason in extraReasons) {
                            if (!cur.sipReasons.contains(reason)) {
                                cur.sipReasons.add(reason)
                            }
                        }
                        cur
                    } else {
                        null
                    }
                }
                if (call != null) {
                    val parsedCode = scode.takeIf { it in 200..699 }
                        ?: parseLeadingSipCode(text).takeIf { it in 200..699 }
                    forceClearCall(call, code = parsedCode, reason = text.trim().ifBlank { null })
                }
                if (sipCallId.isNotBlank()) {
                    pendingInvites.remove(sipCallId)
                    observedReasonsByCallId.remove(sipCallId)
                }
            }
        }
    }

    override fun onAudioRecorderSessionId(sessionId: Int) {
        if (sessionId <= 0) return
        main.post {
            if (!shuttingDown && synchronized(callLock) { activeCall != null }) {
                attachHardwareAudioEffects(sessionId)
            }
        }
    }

    override fun onOptionsResult(uaPtr: Long, err: Int, scode: Int) {
        val sipKey = sipKeyByUaPtr[uaPtr] ?: return
        main.post {
            keepAliveProbeSentAtMs.remove(sipKey)
            if (shuttingDown || !managedAccounts.containsKey(sipKey)) return@post
            val alive = err == 0 && scode in 200..499 && scode != 408
            if (alive) {
                lastTransportActivityAtMs[sipKey] = SystemClock.elapsedRealtime()
                return@post
            }
            Log.w(TAG, "keepalive OPTIONS error account=${maskId(sipKey)} err=$err scode=$scode")
            if (synchronized(callLock) { activeCall != null }) {
                pendingRegRefreshAfterCall = true
                return@post
            }
            if (sipKey in registeredStreamSipKeys()) {
                recoverStreamAccounts(listOf(sipKey), reason = "options_failed")
            }
        }
    }

    // ---- Internal helpers ----

    private fun extractClosedEventReasons(sipCallId: String, text: String): List<String> {
        val collected = LinkedHashSet<String>()
        if (sipCallId.isNotBlank()) {
            observedReasonsByCallId[sipCallId]?.let { bucket ->
                synchronized(bucket) { collected.addAll(bucket) }
            }
        }
        // baresip's call.c appends the first SIP Reason header value after a comma: "%s,%r"
        val comma = text.indexOf(',')
        if (comma >= 0 && comma + 1 < text.length) {
            val candidate = text.substring(comma + 1).trim()
            if (candidate.startsWith("SIP", ignoreCase = true) ||
                candidate.startsWith("Q.850", ignoreCase = true)
            ) {
                collected.add(candidate)
            }
        }
        return collected.toList()
    }

    private fun handleIncomingCallCreated(
        uaPtr: Long,
        callPtr: Long,
        sipCallId: String,
        peerUri: String,
    ) {
        val meta = if (sipCallId.isNotBlank()) pendingInvites.remove(sipCallId) else null
        val sipKey = sipKeyByUaPtr[uaPtr]
        val headers = meta?.headers ?: emptyMap()
        val headerLineId = headers["x-simhub-line-id"]?.takeIf { it.isNotBlank() }
        val headerPeer = headers["x-simhub-peer-number"]?.takeIf { it.isNotBlank() }
        val headerOwn = headers["x-simhub-own-number"]?.takeIf { it.isNotBlank() }
        val matchedStored = sipKey?.let { resolveInboundStoredAccount(it, headerOwn) }
        if (matchedStored == null) {
            Log.i(TAG, "dropping incoming call for unbound or disabled SIP account")
            runCatching { BaresipNative.nativeHangup(uaPtr, callPtr, 480, "Temporarily Unavailable") }
            return
        }
        val ownNum = headerOwn ?: matchedStored.displayNumber
        val rawRiskLevel = headers["x-simhub-risk-level"]?.trim()?.lowercase()
        val parsedRiskLevel = when (rawRiskLevel) {
            "warn", "suspect", "high_risk" -> rawRiskLevel
            else -> null
        }
        val parsedRiskTag = if (parsedRiskLevel != null) {
            headers["x-simhub-risk-tag"]?.trim()?.take(48)?.takeIf { it.isNotBlank() }
        } else {
            null
        }
        val resolvedPeer = headerPeer
            ?: parsePeer(peerUri.ifBlank { meta?.remoteUri.orEmpty() }, "未知来电")

        val call = ActiveBaresipCall(
            uaPtr = uaPtr,
            callPtr = callPtr,
            accountKey = matchedStored.accountKey,
            incoming = true,
        ).apply {
            this.sipCallId = sipCallId
            phase = "incoming"
            peer = resolvedPeer
            ownNumber = ownNum
            lineLabel = matchedStored.label.ifBlank { ownNum }
            lineId = headerLineId
            transferSource = headers["x-simhub-transfer"]?.takeIf { it.isNotBlank() }
            transferReason = headers["x-simhub-transfer-reason"]?.takeIf { it.isNotBlank() }
            riskLevel = parsedRiskLevel
            riskTag = parsedRiskTag
            gatewayCallId = headers["x-simhub-call-id"]?.takeIf { it.isNotBlank() }
            if (meta != null && meta.reasons.isNotEmpty()) {
                sipReasons.addAll(meta.reasons)
            }
            if (sipCallId.isNotBlank()) {
                observedReasonsByCallId[sipCallId]?.let { bucket ->
                    synchronized(bucket) {
                        for (reason in bucket) {
                            if (!sipReasons.contains(reason)) sipReasons.add(reason)
                        }
                    }
                }
            }
        }

        val accepted = synchronized(callLock) {
            if (activeCall != null) {
                false
            } else {
                activeCall = call
                true
            }
        }
        if (!accepted) {
            runCatching { BaresipNative.nativeHangup(uaPtr, callPtr, 486, "Busy Here") }
            return
        }
        syncInitialCallAudioState()
        emit(callEvent(call))
    }

    private fun updateActiveCallPhase(
        uaPtr: Long,
        callPtr: Long,
        sipCallId: String,
        nextPhase: String,
        peerUri: String,
    ) {
        val snapshot = synchronized(callLock) {
            val cur = activeCall ?: return@synchronized null
            if (cur.disconnected || cur.uaPtr != uaPtr || callPtr == 0L) return@synchronized null
            if (cur.callPtr != 0L && cur.callPtr != callPtr) return@synchronized null
            if (cur.sipCallId.isNotBlank() && sipCallId.isNotBlank() && cur.sipCallId != sipCallId) {
                return@synchronized null
            }
            cur.callPtr = callPtr
            if (sipCallId.isNotBlank()) {
                cur.sipCallId = sipCallId
                observedReasonsByCallId[sipCallId]?.let { bucket ->
                    synchronized(bucket) {
                        for (reason in bucket) {
                            if (!cur.sipReasons.contains(reason)) cur.sipReasons.add(reason)
                        }
                    }
                }
            }
            // ua_connect emits CALL_OUTGOING before send_invite can fail.
            // Bind the identifiers now, but announce dialing only after native success.
            if (nextPhase == "dialing") return@synchronized null
            cur.phase = nextPhase
            val parsedPeer = parsePeer(peerUri, "")
            if (cur.incoming) {
                if (cur.peer.isBlank() && parsedPeer.isNotBlank() && parsedPeer != "gateway") {
                    cur.peer = parsedPeer
                }
            }
            if (nextPhase == "active" && cur.answeredAt == null) {
                cur.answeredAt = Instant.now().toString()
            }
            callEvent(cur)
        }
        if (snapshot != null) emit(snapshot)
    }

    private fun updateActiveCallHold(callPtr: Long, held: Boolean) {
        val snapshot = synchronized(callLock) {
            val cur = activeCall ?: return@synchronized null
            if (cur.disconnected || cur.callPtr != callPtr) return@synchronized null
            cur.held = held
            callEvent(cur)
        }
        if (snapshot != null) emit(snapshot)
    }

    private fun forceClearCall(call: ActiveBaresipCall, code: Int? = null, reason: String? = null) {
        var localHangup = false
        var reasonsSnapshot: List<String> = emptyList()
        var hadRinging = false
        val cleared = synchronized(callLock) {
            if (call.disconnected) {
                if (activeCall?.callUid == call.callUid) activeCall = null
                false
            } else {
                call.disconnected = true
                if (activeCall?.callUid == call.callUid) activeCall = null
                localHangup = call.localHangupRequested
                reasonsSnapshot = call.sipReasons.toList()
                hadRinging = call.phase == "ringing"
                true
            }
        }
        if (!cleared) return
        if (call.sipCallId.isNotBlank()) {
            observedReasonsByCallId.remove(call.sipCallId)
        }
        val activeRecResult = if (callRecorder.isRecording) callRecorder.stop() else null
        val finalRecordingPath = activeRecResult?.path ?: call.lastRecordingPath
        val finalRecordingDurationMs = activeRecResult?.durationMs ?: call.lastRecordingDurationMs
        releaseHardwareAudioEffects()
        resetCallAudioState()
        val payload = mutableMapOf<String, Any?>(
            "type" to "call",
            "call" to null,
            "local_hangup" to localHangup,
            "sip_reasons" to reasonsSnapshot,
            "peer" to call.peer,
            "direction" to if (call.incoming) "incoming" else "outgoing",
            "had_ringing" to hadRinging,
        )
        if (!finalRecordingPath.isNullOrBlank()) {
            payload["recording_path"] = finalRecordingPath
            if (finalRecordingDurationMs != null && finalRecordingDurationMs > 0L) {
                payload["recording_duration_ms"] = finalRecordingDurationMs
            }
        }
        if (code != null) payload["code"] = code
        if (!reason.isNullOrBlank()) payload["reason"] = reason
        emit(payload)

        main.post {
            if (pendingRegRefreshAfterCall && !shuttingDown && synchronized(callLock) { activeCall == null }) {
                pendingRegRefreshAfterCall = false
                val streamKeys = registeredStreamSipKeys()
                if (streamKeys.isNotEmpty()) {
                    scheduleRegisterWave(streamKeys)
                }
            }
        }
    }

    private fun ensureEngine(nullAudio: Boolean, allowSelfSignedTls: Boolean) {
        if (engineStarted) return
        BaresipNative.ensureLoaded()
        val aiDenoise = PhoneRuntime.context?.let {
            SoundSettingsStore.load(it).aiNoiseSuppression
        } ?: true
        BaresipNative.nativeSetNoiseSuppression(aiDenoise)
        engineVerifyServer = !allowSelfSignedTls
        engineNullAudio = nullAudio

        val caFile = exportAndroidSystemCAs()
        val configText = buildBaresipConfig(
            caFile = caFile,
            verifyServer = engineVerifyServer,
            nullAudio = nullAudio,
        )
        val err = BaresipNative.nativeStart(configText, this)
        if (err != 0) {
            error("baresip engine startup failed: $err")
        }
        engineStarted = true
        val addrCount = refreshAndroidNetworkConfig()
        if (addrCount > 0) {
            val resetErr = runCatching {
                BaresipNative.nativeResetTransports(reRegister = false, reinvite = false)
            }.getOrDefault(-1)
            transportsResetNeeded = (resetErr != 0)
        }
        Log.i(TAG, "baresip started verifyServer=$engineVerifyServer nullAudio=$nullAudio localIps=$addrCount")
    }

    private fun shutdownEngineOnly() {
        if (!engineStarted) return
        if (callRecorder.isRecording) {
            runCatching { callRecorder.stop() }
        }
        regWaveGen++
        main.removeCallbacks(registerWatchdogRunnable)
        main.removeCallbacks(idleShutdownRunnable)
        flushDrainingUas()
        for ((_, managed) in managedAccounts) {
            runCatching { BaresipNative.nativeUaUnregister(managed.uaPtr) }
            runCatching { BaresipNative.nativeUaDestroy(managed.uaPtr) }
        }
        managedAccounts.clear()
        managedBySipKey.clear()
        sipKeyByUaPtr.clear()
        pendingInvites.clear()
        observedReasonsByCallId.clear()
        lastTransportActivityAtMs.clear()
        lastRegisteredAtMs.clear()
        registeringSinceMs.clear()
        keepAliveProbeSentAtMs.clear()
        runCatching { BaresipNative.nativeStop() }
        engineStarted = false
    }

    private fun createManagedAccount(
        sipKey: String,
        acc: StoredSipAccount,
        group: List<StoredSipAccount>,
    ): Boolean {
        val aor = buildAccountAor(acc)
        val uaPtr = BaresipNative.nativeUaAlloc(aor)
        if (uaPtr == 0L) {
            for (member in group) {
                regStates[member.accountKey] = "failed"
                regReasons[member.accountKey] = "账号初始化失败"
            }
            return false
        }
        val managed = ManagedBaresipAccount(
            stored = acc,
            signature = acc.configSignature(),
            uaPtr = uaPtr,
        )
        managedAccounts[sipKey] = managed
        managedBySipKey[sipKey] = managed
        sipKeyByUaPtr[uaPtr] = sipKey
        for (member in group) {
            regStates[member.accountKey] = "unregistered"
            regReasons[member.accountKey] = null
        }
        return true
    }

    private fun buildAccountAor(acc: StoredSipAccount): String {
        val authUser = acc.authUsername.ifBlank { acc.username }
        val authPass = if (acc.ha1.isNotBlank()) {
            "ha1:${acc.ha1.lowercase()}"
        } else {
            acc.password
        }
        val normalizedReg = normalizeRegistrar(acc.registrarUri, acc.transport)
        val outbound = proxyUri(normalizedReg)
        val mediaEnc = when (acc.srtp.lowercase()) {
            "disabled", "none" -> ""
            "optional" -> ";mediaenc=srtp"
            else -> ";mediaenc=srtp-mand"
        }
        val regInt = acc.registrationExpiresSec.coerceAtLeast(60)
        return buildString {
            append("<sip:${acc.username}@${acc.domain}>")
            append(";auth_user=${quoteAorParam(authUser)}")
            append(";auth_pass=${quoteAorParam(authPass)}")
            append(";outbound=\"$outbound\"")
            append(";regint=$regInt")
            append(";answermode=manual")
            append(";audio_codecs=opus/48000/1,PCMU/8000/1,PCMA/8000/1")
            append(mediaEnc)
        }
    }

    private fun buildBaresipConfig(
        caFile: File?,
        verifyServer: Boolean,
        nullAudio: Boolean,
    ): String {
        val useAaudio = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
        val audioDriver = if (useAaudio) "aaudio" else "opensles"
        val sb = StringBuilder()
        sb.appendLine("poll_method epoll")
        sb.appendLine("sip_listen 0.0.0.0:0")
        sb.appendLine("sip_verify_server ${if (verifyServer) "yes" else "no"}")
        if (caFile != null && caFile.isFile) {
            sb.appendLine("sip_cafile ${caFile.absolutePath}")
        }
        sb.appendLine("dns_getaddrinfo yes")
        sb.appendLine("call_accept no")
        if (!nullAudio) {
            sb.appendLine("audio_player $audioDriver,default")
            sb.appendLine("audio_source $audioDriver,default")
        }
        // baresip's Android AAudio driver is strictly mono (1ch) and Android's native
        // hardware mixer runs at 48 kHz; align AAudio + Opus at 48 kHz mono VoIP for
        // zero-resample low-latency wideband audio, with adaptive jitter buffer & FEC.
        sb.appendLine("ausrc_srate 48000")
        sb.appendLine("auplay_srate 48000")
        sb.appendLine("ausrc_channels 1")
        sb.appendLine("auplay_channels 1")
        sb.appendLine("opus_samplerate 48000")
        sb.appendLine("opus_stereo no")
        sb.appendLine("opus_sprop_stereo no")
        sb.appendLine("opus_bitrate 40000")
        sb.appendLine("opus_complexity 10")
        sb.appendLine("opus_inbandfec yes")
        sb.appendLine("opus_dtx no")
        sb.appendLine("opus_application voip")
        sb.appendLine("opus_packet_loss 10")
        sb.appendLine("audio_jitter_buffer_type adaptive")
        sb.appendLine("audio_jitter_buffer_ms 40-200")
        sb.appendLine("audio_jitter_buffer_size 50")
        sb.appendLine("module auconv")
        sb.appendLine("module auresamp")
        sb.appendLine("module g711")
        sb.appendLine("module opus")
        sb.appendLine("module srtp")
        if (!nullAudio) {
            sb.appendLine("module $audioDriver")
        }
        return sb.toString()
    }

    private fun exportAndroidSystemCAs(): File? {
        val ctx = PhoneRuntime.context ?: return null
        return runCatching {
            val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            tmf.init(null as KeyStore?)
            val pem = StringBuilder()
            var count = 0
            for (tm in tmf.trustManagers) {
                if (tm !is X509TrustManager) continue
                for (cert in tm.acceptedIssuers) {
                    val b64 = Base64.encodeToString(cert.encoded, Base64.NO_WRAP)
                    pem.append("-----BEGIN CERTIFICATE-----\n")
                    var i = 0
                    while (i < b64.length) {
                        val end = minOf(i + 64, b64.length)
                        pem.append(b64, i, end).append('\n')
                        i = end
                    }
                    pem.append("-----END CERTIFICATE-----\n")
                    count++
                }
            }
            if (count == 0) return null
            val out = File(ctx.filesDir, "baresip_ca.pem")
            out.writeText(pem.toString(), Charsets.UTF_8)
            Log.i(TAG, "exported $count Android system CA certs to baresip_ca.pem")
            out
        }.onFailure { err ->
            Log.w(TAG, "failed to export Android system CAs: ${err.message}")
        }.getOrNull()
    }

    private fun refreshAndroidDns() {
        if (!engineStarted) return
        val ctx = PhoneRuntime.context ?: return
        val servers = runCatching {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val network = cm?.activeNetwork
            val props = if (network != null) cm.getLinkProperties(network) else null
            props?.dnsServers?.mapNotNull { it.hostAddress?.substringBefore('%') } ?: emptyList()
        }.getOrDefault(emptyList())
        if (servers.isNotEmpty()) {
            BaresipNative.nativeSetDnsServers(servers.toTypedArray())
        }
    }

    /**
     * Synchronizes both active-network local interface IPs and DNS servers from Android
     * [ConnectivityManager] into baresip's `network` instance so `uag_reset_transp` binds
     * sockets on the current Wi-Fi/cellular interface instead of stale previous-network IPs.
     *
     * When a split-tunnel VPN (e.g. Clash/WireGuard `tun0`) is the active default network,
     * LAN and bypass routes still egress via the underlying physical `NOT_VPN` internet
     * network (`wlan0`/`rmnet`), so both the physical network and VPN addresses must be
     * registered for `libre`'s route-matched `sip_transp_laddr` lookup to succeed.
     */
    private fun refreshAndroidNetworkConfig(): Int {
        if (!engineStarted) return 0
        val ctx = PhoneRuntime.context ?: return 0
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return 0
        val activeNet = cm.activeNetwork ?: return 0
        val activeCaps = runCatching { cm.getNetworkCapabilities(activeNet) }.getOrNull()
        val isVpnActive = activeCaps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true

        // Collect target networks: underlying physical internet network(s) first when VPN is active,
        // plus the active network itself.
        val targetNetworks = ArrayList<Network>()
        if (isVpnActive) {
            @Suppress("DEPRECATION")
            val allNets = runCatching { cm.allNetworks }.getOrNull().orEmpty()
            val physicalNets = allNets.filter { net ->
                val caps = runCatching { cm.getNetworkCapabilities(net) }.getOrNull() ?: return@filter false
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
                    !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            }.sortedBy { net ->
                val caps = runCatching { cm.getNetworkCapabilities(net) }.getOrNull()
                when {
                    caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true -> 0
                    caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true -> 1
                    else -> 2
                }
            }
            targetNetworks.addAll(physicalNets)
        }
        if (targetNetworks.none { it == activeNet }) {
            targetNetworks.add(activeNet)
        }

        val dnsServers = LinkedHashSet<String>()
        val selectedIfnames = ArrayList<String>()
        val selectedIps = ArrayList<String>()
        val seenIps = HashSet<String>()

        // Put active network DNS first (so VPN split-DNS resolves properly), then physical fallback.
        runCatching { cm.getLinkProperties(activeNet) }.getOrNull()?.dnsServers
            ?.mapNotNull { it.hostAddress?.substringBefore('%')?.takeIf { s -> s.isNotBlank() } }
            ?.let { dnsServers.addAll(it) }

        for (net in targetNetworks) {
            val props = runCatching { cm.getLinkProperties(net) }.getOrNull() ?: continue
            props.dnsServers
                .mapNotNull { it.hostAddress?.substringBefore('%')?.takeIf { s -> s.isNotBlank() } }
                .forEach { dnsServers.add(it) }

            val ifname = props.interfaceName?.trim().orEmpty().ifBlank { "net0" }
            var ipv4: String? = null
            var ipv6: String? = null
            for (linkAddr in props.linkAddresses) {
                val addr = linkAddr.address ?: continue
                if (addr.isLoopbackAddress || addr.isLinkLocalAddress || addr.isAnyLocalAddress) continue
                val host = addr.hostAddress?.substringBefore('%')?.trim().orEmpty()
                if (host.isEmpty()) continue
                when (addr) {
                    is Inet4Address -> if (ipv4 == null) ipv4 = host
                    is Inet6Address -> if (ipv6 == null) ipv6 = host
                }
            }
            ipv4?.let { ip ->
                if (seenIps.add(ip)) {
                    selectedIfnames.add(ifname)
                    selectedIps.add(ip)
                }
            }
            ipv6?.let { ip ->
                if (seenIps.add(ip)) {
                    selectedIfnames.add(ifname)
                    selectedIps.add(ip)
                }
            }
        }

        if (dnsServers.isNotEmpty()) {
            runCatching { BaresipNative.nativeSetDnsServers(dnsServers.toTypedArray()) }
        }
        if (selectedIps.isNotEmpty()) {
            runCatching {
                BaresipNative.nativeSetLocalAddresses(
                    selectedIfnames.toTypedArray(),
                    selectedIps.toTypedArray(),
                )
            }
        }
        return selectedIps.size
    }

    private fun scheduleRegisterWave(sipKeys: List<String>) {
        val unique = sipKeys.distinct().filter { managedAccounts.containsKey(it) }
        if (unique.isEmpty()) return
        val gen = ++regWaveGen
        var offset = 0L
        for (chunk in unique.chunked(REGISTER_WAVE_BATCH_SIZE)) {
            main.postDelayed({
                if (gen != regWaveGen || shuttingDown || !engineStarted) return@postDelayed
                val now = SystemClock.elapsedRealtime()
                var hadSendError = false
                for (sipKey in chunk) {
                    val managed = managedAccounts[sipKey] ?: continue
                    val err = runCatching { BaresipNative.nativeUaRegister(managed.uaPtr) }.getOrDefault(-1)
                    if (err != 0) {
                        hadSendError = true
                        registeringSinceMs.remove(sipKey)
                        for (acc in storedOrder) {
                            if (acc.sipTransportKey() == sipKey) {
                                regStates[acc.accountKey] = "failed"
                                regReasons[acc.accountKey] = "注册发送失败 ($err)"
                            }
                        }
                    } else {
                        val anyNotRegistered = storedOrder.any {
                            it.enabled && it.hasCredential && it.sipTransportKey() == sipKey &&
                                regStates[it.accountKey] != "registered"
                        }
                        if (anyNotRegistered) {
                            registeringSinceMs[sipKey] = now
                        }
                    }
                }
                emitAccountsSnapshot()
                emitAggregateRegistration()
                if (registeringSinceMs.isNotEmpty()) {
                    scheduleRegisterWatchdog()
                }
                if (hadSendError) {
                    scheduleRetryIfNeeded()
                }
            }, offset)
            offset += REGISTER_WAVE_INTERVAL_MS
        }
    }

    private fun recoverStreamAccounts(sipKeys: List<String>, reason: String) {
        val unique = sipKeys.distinct().filter { managedAccounts.containsKey(it) }
        if (unique.isEmpty() || !engineStarted || shuttingDown) return
        Log.i(TAG, "recovering ${unique.size} stream SIP account(s) reason=$reason")
        refreshAndroidNetworkConfig()
        val err = runCatching { BaresipNative.nativeResetTransports(reRegister = false, reinvite = false) }
            .getOrDefault(-1)
        transportsResetNeeded = (err != 0)
        scheduleRegisterWave(unique)
    }

    private fun registeredStreamSipKeys(): List<String> {
        return managedAccounts.entries.mapNotNull { (sipKey, managed) ->
            val transport = managed.stored.transport.lowercase()
            if (transport != "tls" && transport != "tcp") return@mapNotNull null
            val group = storedOrder.filter { it.enabled && it.hasCredential && it.sipTransportKey() == sipKey }
            if (group.any { regStates[it.accountKey] == "registered" }) sipKey else null
        }
    }

    private fun registeredUdpSipKeysDueForRefresh(now: Long, forceRegister: Boolean): List<String> {
        return managedAccounts.entries.mapNotNull { (sipKey, managed) ->
            if (managed.stored.transport.lowercase() != "udp") return@mapNotNull null
            val group = storedOrder.filter { it.enabled && it.hasCredential && it.sipTransportKey() == sipKey }
            if (group.none { regStates[it.accountKey] == "registered" }) return@mapNotNull null
            val regIntMs = managed.stored.registrationExpiresSec.coerceAtLeast(60) * 1000L
            val halfExpiryMs = (regIntMs / 2L).coerceAtLeast(45_000L)
            val thresholdMs = if (forceRegister) minOf(UDP_FORCE_REFRESH_MIN_AGE_MS, halfExpiryMs) else halfExpiryMs
            val lastReg = lastRegisteredAtMs[sipKey] ?: lastTransportActivityAtMs[sipKey] ?: 0L
            if (now - lastReg >= thresholdMs) sipKey else null
        }
    }

    private fun scheduleRegisterWatchdog() {
        main.removeCallbacks(registerWatchdogRunnable)
        if (registeringSinceMs.isEmpty() || shuttingDown || !engineStarted) return
        val now = SystemClock.elapsedRealtime()
        var earliestRemaining = REGISTERING_STALL_TIMEOUT_MS
        for (since in registeringSinceMs.values) {
            val remaining = (since + REGISTERING_STALL_TIMEOUT_MS - now).coerceAtLeast(250L)
            if (remaining < earliestRemaining) earliestRemaining = remaining
        }
        main.postDelayed(registerWatchdogRunnable, earliestRemaining)
    }

    private fun checkStalledRegistrations(now: Long) {
        if (!engineStarted || shuttingDown || registeringSinceMs.isEmpty()) return
        val stalledKeys = registeringSinceMs.entries
            .filter { (_, since) -> now - since >= REGISTERING_STALL_TIMEOUT_MS }
            .map { it.key }
        if (stalledKeys.isEmpty()) {
            scheduleRegisterWatchdog()
            return
        }
        var anyStalled = false
        for (sipKey in stalledKeys) {
            registeringSinceMs.remove(sipKey)
            val group = storedOrder.filter { it.enabled && it.hasCredential && it.sipTransportKey() == sipKey }
            if (group.isEmpty() || group.all { regStates[it.accountKey] == "registered" }) continue
            anyStalled = true
            for (acc in group) {
                regStates[acc.accountKey] = "failed"
                regReasons[acc.accountKey] = "连接超时，正在重试"
            }
        }
        if (anyStalled) {
            Log.w(TAG, "detected ${stalledKeys.size} stalled SIP registration(s); resetting transports and retrying")
            transportsResetNeeded = true
            emitAccountsSnapshot()
            emitAggregateRegistration(reason = "连接超时，正在重试")
            scheduleRetryIfNeeded()
        }
        if (registeringSinceMs.isNotEmpty()) {
            scheduleRegisterWatchdog()
        }
    }

    private fun hasRetryableUnregisteredAccounts(): Boolean {
        return managedAccounts.keys.any { sipKey ->
            if (isAuthInCooldown(sipKey)) return@any false
            val group = storedOrder.filter { it.enabled && it.hasCredential && it.sipTransportKey() == sipKey }
            group.isNotEmpty() && group.any { regStates[it.accountKey] != "registered" }
        }
    }

    private fun scheduleRetryIfNeeded() {
        if (retryScheduled || shuttingDown || !hasRetryableUnregisteredAccounts()) return
        val baseDelay = retryDelaysMs[minOf(retryAttempt, retryDelaysMs.lastIndex)]
        val jitter = kotlin.random.Random.nextLong(0L, (baseDelay / 5L).coerceAtLeast(1L))
        val delay = baseDelay + jitter
        retryAttempt = minOf(retryAttempt + 1, retryDelaysMs.lastIndex)
        retryScheduled = true
        Log.i(TAG, "scheduling SIP registration retry in ${delay}ms (attempt=$retryAttempt)")
        main.postDelayed(retryRunnable, delay)
    }

    private fun isPermanentAuthFailure(code: Int): Boolean = code == 401 || code == 403 || code == 404

    private fun isAuthInCooldown(sipKey: String): Boolean {
        val until = authCooldownUntilMs[sipKey] ?: return false
        if (SystemClock.elapsedRealtime() >= until) {
            authCooldownUntilMs.remove(sipKey)
            authRejectCounts.remove(sipKey)
            return false
        }
        return true
    }

    private fun clearAuthRejection(sipKey: String) {
        authRejectCounts.remove(sipKey)
        authCooldownUntilMs.remove(sipKey)
    }

    private fun clearAllAuthRejections() {
        authRejectCounts.clear()
        authCooldownUntilMs.clear()
    }

    private fun selectDialAccount(accountKey: String?): Pair<StoredSipAccount, ManagedBaresipAccount>? {
        fun resolveRegistered(acc: StoredSipAccount?): Pair<StoredSipAccount, ManagedBaresipAccount>? {
            if (acc == null || !acc.enabled || !acc.hasCredential) return null
            if (regStates[acc.accountKey] != "registered") return null
            val managed = managedAccounts[acc.sipTransportKey()] ?: return null
            return acc to managed
        }
        if (!accountKey.isNullOrBlank()) {
            // Registration can change between tapping Dial and the Telecom callback.
            // Never substitute the default or another registered caller.
            return resolveRegistered(storedOrder.firstOrNull { it.accountKey == accountKey })
        }
        resolveRegistered(storedOrder.firstOrNull { it.isDefault })?.let { return it }
        for (acc in storedOrder) {
            resolveRegistered(acc)?.let { return it }
        }
        return null
    }

    private fun scheduleUaDrainDestroy(sipKey: String, uaPtr: Long) {
        val destroyTask = Runnable {
            drainingUas.remove(uaPtr)
            if (engineStarted) {
                runCatching { BaresipNative.nativeUaDestroy(uaPtr) }
            }
        }
        drainingUas[uaPtr] = sipKey to destroyTask
        runCatching { BaresipNative.nativeUaUnregister(uaPtr) }
        main.postDelayed(destroyTask, UNREGISTER_DRAIN_DELAY_MS)
    }

    private fun flushDrainingUas(onlySipKey: String? = null) {
        val it = drainingUas.entries.iterator()
        while (it.hasNext()) {
            val (uaPtr, pair) = it.next()
            if (onlySipKey != null && pair.first != onlySipKey) continue
            main.removeCallbacks(pair.second)
            it.remove()
            if (engineStarted) {
                runCatching { BaresipNative.nativeUaDestroy(uaPtr) }
            }
        }
    }

    private fun resolveInboundStoredAccount(sipKey: String, ownNumber: String?): StoredSipAccount? {
        val enabledCandidates = storedSnapshot.filter {
            it.enabled && it.hasCredential && it.sipTransportKey() == sipKey
        }
        if (enabledCandidates.isEmpty()) return null
        val cleanOwn = ownNumber?.trim().orEmpty()
        if (cleanOwn.isNotEmpty()) {
            val ownDigits = cleanOwn.removePrefix("+")
            val ownCanonical = local.simhub.phone.PhoneAccountStore.canonicalPhoneIdentity(cleanOwn, "")
            enabledCandidates.firstOrNull { acc ->
                val p = acc.phoneNumber.trim()
                if (p.isNotEmpty() && (p == cleanOwn || p.removePrefix("+") == ownDigits)) {
                    true
                } else if (ownCanonical.isNotEmpty()) {
                    val accCanonical = local.simhub.phone.PhoneAccountStore.canonicalPhoneIdentity(
                        acc.phoneNumber,
                        acc.username,
                    )
                    accCanonical.isNotEmpty() && accCanonical == ownCanonical
                } else {
                    false
                }
            }?.let { return it }
            // Multiplexed device transports share one SIP UA across multiple DIDs; never ring
            // for an X-SimHub-Own-Number that is cleared, disabled, or not bound on this device.
            if (enabledCandidates.any { it.multiplex }) {
                return null
            }
            if (ownCanonical.isNotEmpty()) {
                val anyComparable = enabledCandidates.any {
                    local.simhub.phone.PhoneAccountStore.canonicalPhoneIdentity(
                        it.phoneNumber,
                        it.username,
                    ).isNotEmpty()
                }
                if (anyComparable) return null
            }
        }
        return enabledCandidates.first()
    }

    private fun syncInitialCallAudioState() {
        muted = false
        pendingUserAudioRoute = null
        // Always start a new call on Bluetooth/wired headset if connected, else earpiece;
        // never inherit speakerphone state from a previous call or incoming ringtone.
        currentAudioRoute = PhoneRuntime.context?.let { AudioRouteHelper.preferredInitialRoute(it) }
            ?: "earpiece"
        emit(mapOf("type" to "audioRoute", "route" to currentAudioRoute))
    }

    private fun attachHardwareAudioEffects(sessionId: Int) {
        synchronized(audioFxLock) {
            if (hwFxSessionId == sessionId && (hwAec != null || hwNs != null || hwAgc != null)) {
                return
            }
            releaseHardwareAudioEffectsLocked()
            hwFxSessionId = sessionId
            if (AcousticEchoCanceler.isAvailable()) {
                hwAec = runCatching {
                    AcousticEchoCanceler.create(sessionId)?.apply { enabled = true }
                }.onFailure { err ->
                    Log.w(TAG, "hardware AEC attach failed sessionId=$sessionId: ${err.message}")
                }.getOrNull()
            }
            if (NoiseSuppressor.isAvailable()) {
                hwNs = runCatching {
                    NoiseSuppressor.create(sessionId)?.apply { enabled = true }
                }.onFailure { err ->
                    Log.w(TAG, "hardware NS attach failed sessionId=$sessionId: ${err.message}")
                }.getOrNull()
            }
            if (AutomaticGainControl.isAvailable()) {
                hwAgc = runCatching {
                    AutomaticGainControl.create(sessionId)?.apply { enabled = true }
                }.onFailure { err ->
                    Log.w(TAG, "hardware AGC attach failed sessionId=$sessionId: ${err.message}")
                }.getOrNull()
            }
            Log.i(
                TAG,
                "hardware audio effects sessionId=$sessionId aec=${hwAec?.enabled == true} ns=${hwNs?.enabled == true} agc=${hwAgc?.enabled == true}",
            )
        }
    }

    private fun releaseHardwareAudioEffects() {
        synchronized(audioFxLock) {
            releaseHardwareAudioEffectsLocked()
        }
    }

    private fun releaseHardwareAudioEffectsLocked() {
        runCatching { hwAec?.release() }
        runCatching { hwNs?.release() }
        runCatching { hwAgc?.release() }
        hwAec = null
        hwNs = null
        hwAgc = null
        hwFxSessionId = 0
    }

    private fun quoteAorParam(raw: String): String {
        val escaped = raw.replace("\\", "\\\\").replace("\"", "\\\"")
        return "\"$escaped\""
    }

    private fun normalizeRegistrar(raw: String, transport: String): String {
        var cleaned = raw.trim()
        if (cleaned.startsWith("<") && cleaned.endsWith(">")) {
            cleaned = cleaned.substring(1, cleaned.length - 1).trim()
        }
        if (!cleaned.startsWith("sip:", ignoreCase = true) &&
            !cleaned.startsWith("sips:", ignoreCase = true)
        ) {
            cleaned = "sip:$cleaned"
        }
        val base = cleaned.substringBefore(';')
        val hasTransport = cleaned.contains("transport=", ignoreCase = true)
        return if (hasTransport) cleaned else "$base;transport=$transport"
    }

    private fun proxyUri(registrar: String): String {
        val base = registrar.substringBefore(';')
        val transport = registrar.substringAfter("transport=", "").substringBefore(';')
        return if (transport.isBlank()) "$base;lr" else "$base;lr;transport=$transport"
    }

    private fun parseLeadingSipCode(text: String): Int {
        val match = Regex("""\b([1-6]\d{2})\b""").find(text) ?: return 0
        return match.groupValues[1].toIntOrNull() ?: 0
    }

    private fun parseHeaders(wholeMsg: String): Map<String, String> {
        if (wholeMsg.isBlank()) return emptyMap()
        val result = HashMap<String, String>()
        for (line in wholeMsg.lineSequence()) {
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            val name = line.substring(0, colon).trim().lowercase()
            val value = line.substring(colon + 1).trim()
            if (name.startsWith("x-simhub-")) {
                result[name] = value
            }
        }
        return result
    }

    private fun parseReasonHeaders(wholeMsg: String): List<String> {
        if (wholeMsg.isBlank()) return emptyList()
        val reasons = mutableListOf<String>()
        for (rawLine in wholeMsg.split('\n')) {
            val line = rawLine.trimEnd('\r').trim()
            if (line.startsWith("reason:", ignoreCase = true)) {
                val value = line.substringAfter(':', "").trim()
                if (value.isNotEmpty()) reasons.add(value)
            }
        }
        return reasons
    }

    private fun parsePeer(remoteUri: String, fallback: String): String {
        val value = remoteUri.substringAfter("sip:", remoteUri)
        return value.substringBefore("@").substringBefore(";").substringBefore(">").ifBlank { fallback }
    }

    private fun maskId(value: String): String {
        val clean = value.trim()
        if (clean.length <= 5) return "***"
        return "${clean.take(3)}***${clean.takeLast(2)}"
    }

    private fun emitAccountsSnapshot() {
        emit(mapOf("type" to "accounts", "accounts" to accountsPayload()))
    }

    private fun emitAggregateRegistration(code: Int? = null, reason: String? = null) {
        val state = when {
            regStates.values.any { it == "registered" } -> "registered"
            regStates.values.any { it == "registering" } -> "registering"
            regStates.values.any { it == "failed" } -> "failed"
            else -> "unregistered"
        }
        val map = mutableMapOf<String, Any?>("type" to "registration", "state" to state)
        if (code != null) map["code"] = code
        if (!reason.isNullOrBlank()) map["reason"] = reason
        emit(map)
    }

    private fun callEvent(call: ActiveBaresipCall): Map<String, Any?> {
        return mapOf(
            "type" to "call",
            "call" to mapOf(
                "id" to call.callUid,
                "peer" to call.peer,
                "direction" to if (call.incoming) "incoming" else "outgoing",
                "phase" to call.phase,
                "line_label" to call.lineLabel.ifBlank { call.ownNumber.ifBlank { "本机出局" } },
                "started_at" to call.startedAt,
                "answered_at" to call.answeredAt,
                "muted" to muted,
                "speaker_on" to (currentAudioRoute == "speaker"),
                "account_key" to call.accountKey,
                "own_number" to call.ownNumber,
                "held" to call.held,
                "recording" to call.recording,
                "recording_started_at" to call.recordingStartedAt,
                "line_id" to call.lineId,
                "transfer_source" to call.transferSource,
                "transfer_reason" to call.transferReason,
                "risk_level" to call.riskLevel,
                "risk_tag" to call.riskTag,
                "gateway_call_id" to call.gatewayCallId,
            ),
        )
    }

    private fun emit(event: Map<String, Any?>) {
        main.post { emitEvent(event) }
    }
}
