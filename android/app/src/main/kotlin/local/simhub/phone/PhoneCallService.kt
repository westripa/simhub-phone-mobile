package local.simhub.phone

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Person
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import local.simhub.phone.audio.AudioRouteHelper
import local.simhub.phone.audio.DialpadFeedbackHelper
import local.simhub.phone.audio.IncomingRingController
import local.simhub.phone.audio.RecordingPlaybackHelper
import local.simhub.phone.update.AppUpdateHelper
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant

/**
 * Owns the process-wide SIP core and keeps it alive after the Flutter activity
 * is closed. The same service renders the ready, incoming and active call
 * notifications and answers/hangs up directly from notification actions.
 */
class PhoneCallService : Service() {
    companion object {
        private const val TAG = "PhoneCallService"
        const val CHANNEL_INCOMING = "incoming_calls_v3"
        private const val LEGACY_CHANNEL_INCOMING = "incoming_calls"
        private const val LEGACY_CHANNEL_INCOMING_V2 = "incoming_calls_v2"
        private const val CHANNEL_ACTIVE = "ongoing_calls"
        private const val CHANNEL_READY = "sip_ready"
        private const val NOTIFICATION_READY = 1000
        private const val NOTIFICATION_INCOMING = 1001
        private const val NOTIFICATION_ACTIVE = 1002
        private const val KEEP_ALIVE_INTERVAL_MS = 20_000L
        private const val KEEP_ALIVE_ALARM_INTERVAL_MS = 110_000L
        private const val KEEP_ALIVE_WAKE_LOCK_MS = 8_000L
        private const val IDLE_SERVICE_STOP_DELAY_MS = 2_600L
        private const val ALARM_REQUEST_CODE = 1009
        const val EXTRA_FROM_INCOMING_CALL = "from_incoming_call"
        private const val ACTION_START_CORE = "local.simhub.phone.START_CORE"
        private const val ACTION_PUSH_WAKEUP = "local.simhub.phone.PUSH_WAKEUP"
        private const val ACTION_KEEPALIVE_ALARM = "local.simhub.phone.KEEPALIVE_ALARM"
        private const val ACTION_READY = "local.simhub.phone.READY"
        private const val ACTION_INCOMING = "local.simhub.phone.INCOMING"
        private const val ACTION_ACTIVE = "local.simhub.phone.ACTIVE"
        private const val ACTION_PREPARE_AUDIO = "local.simhub.phone.PREPARE_AUDIO"
        private const val ACTION_ANSWER = "local.simhub.phone.ANSWER"
        private const val ACTION_HANGUP = "local.simhub.phone.HANGUP"
        private const val EXTRA_CALL_ID = "call_id"
        private const val PROXIMITY_LOCK_TIMEOUT_MS = 2 * 60 * 60 * 1000L

        @Volatile
        private var activeInstance: PhoneCallService? = null
        private const val EXTRA_EXTENSION = "extension"
        private const val EXTRA_PEER = "peer"
        private const val EXTRA_OWN_NUMBER = "own_number"
        private const val EXTRA_TRANSFER_SOURCE = "transfer_source"
        private const val EXTRA_TRANSFER_REASON = "transfer_reason"
        private const val EXTRA_RISK_LEVEL = "risk_level"
        private const val EXTRA_RISK_TAG = "risk_tag"

        fun startCore(context: Context) {
            start(
                context,
                Intent(context, PhoneCallService::class.java).setAction(ACTION_START_CORE),
            )
        }

        fun wakeupForIncomingCall(context: Context, callId: String, extension: String = "") {
            start(
                context,
                Intent(context, PhoneCallService::class.java)
                    .setAction(ACTION_PUSH_WAKEUP)
                    .putExtra(EXTRA_CALL_ID, callId)
                    .putExtra(EXTRA_EXTENSION, extension),
            )
        }

        fun incoming(
            context: Context,
            callId: String,
            peer: String,
            ownNumber: String = "",
            transferSource: String = "",
            transferReason: String = "",
            riskLevel: String = "",
            riskTag: String = "",
        ) {
            start(
                context,
                Intent(context, PhoneCallService::class.java)
                    .setAction(ACTION_INCOMING)
                    .putExtra(EXTRA_CALL_ID, callId)
                    .putExtra(EXTRA_PEER, peer)
                    .putExtra(EXTRA_OWN_NUMBER, ownNumber)
                    .putExtra(EXTRA_TRANSFER_SOURCE, transferSource)
                    .putExtra(EXTRA_TRANSFER_REASON, transferReason)
                    .putExtra(EXTRA_RISK_LEVEL, riskLevel)
                    .putExtra(EXTRA_RISK_TAG, riskTag),
            )
        }

        fun active(context: Context, callId: String, peer: String, ownNumber: String = "") {
            start(
                context,
                Intent(context, PhoneCallService::class.java)
                    .setAction(ACTION_ACTIVE)
                    .putExtra(EXTRA_CALL_ID, callId)
                    .putExtra(EXTRA_PEER, peer)
                    .putExtra(EXTRA_OWN_NUMBER, ownNumber),
            )
        }

        fun prepareCallAudio(context: Context) {
            start(
                context,
                Intent(context, PhoneCallService::class.java).setAction(ACTION_PREPARE_AUDIO),
            )
        }

        fun ready(context: Context) {
            start(
                context,
                Intent(context, PhoneCallService::class.java).setAction(ACTION_READY),
            )
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, PhoneCallService::class.java))
        }

        fun syncIdleState(context: Context) {
            val instance = activeInstance
            if (instance != null) {
                instance.onSyncIdleRequested()
            } else if (PhoneAccountStore.loadAll(context).any { it.enabled && it.hasCredential }) {
                startCore(context)
            }
        }

        fun onCoreEvent(event: Map<String, Any?>) {
            val context = PhoneRuntime.context ?: return
            when (event["type"]) {
                "audioRoute" -> {
                    val route = AudioRouteHelper.normalizeRoute(event["route"]?.toString())
                    activeInstance?.onAudioRouteUpdated(route)
                }
                "registration" -> {
                    if (event["state"] == "registered") ready(context)
                }
                "call" -> {
                    val call = event["call"] as? Map<*, *>
                    if (call == null) {
                        IncomingRingController.stopRinging(context)
                        PhoneRuntime.telecomConnection?.markEnded()
                        PhoneRuntime.telecomConnection = null
                        PhoneRuntime.telecomCallId = null
                        PhoneRuntime.core?.resetCallAudioState()
                        ready(context)
                    } else {
                        val callId = call["id"]?.toString() ?: return
                        val peer = call["peer"]?.toString().orEmpty()
                        val ownNumber = call["own_number"]?.toString().orEmpty()
                        val transferSource = call["transfer_source"]?.toString().orEmpty()
                        val transferReason = call["transfer_reason"]?.toString().orEmpty()
                        val riskLevel = call["risk_level"]?.toString().orEmpty()
                        val riskTag = call["risk_tag"]?.toString().orEmpty()
                        when (call["phase"]?.toString()) {
                            "dialing", "ringing" -> {
                                if (call["direction"]?.toString() == "outgoing") {
                                    prepareCallAudio(context)
                                }
                            }
                            "incoming" -> {
                                // Synchronously grab CPU + screen wake locks before async service
                                // start so Doze/deep-sleep cannot suspend the thread mid-ring.
                                activeInstance?.acquireRingWakeLock()
                                IncomingRingController.startRinging(context, callId)
                                if (PhoneRuntime.telecomCallId != callId) {
                                    PhoneRuntime.telecomCallId = callId
                                    SimHubConnectionService.reportIncoming(context, callId, peer)
                                }
                                incoming(context, callId, peer, ownNumber, transferSource, transferReason, riskLevel, riskTag)
                            }
                            "active" -> {
                                IncomingRingController.stopRinging(context)
                                PhoneRuntime.telecomConnection?.markActive()
                                active(context, callId, peer, ownNumber)
                            }
                        }
                    }
                }
            }
        }

        fun recordEndedCall(call: Map<*, *>, endEvent: Map<String, Any?> = emptyMap()) {
            if (PhoneRuntime.bridge?.hasListener == true) return
            val context = PhoneRuntime.context ?: return
            val direction = call["direction"]?.toString() ?: "outgoing"
            val answeredAt = call["answered_at"]?.toString()?.takeIf { it.isNotBlank() }
            val code = (endEvent["code"] as? Number)?.toInt()
            val localHangup = endEvent["local_hangup"] == true
            val sipReasons = (endEvent["sip_reasons"] as? List<*>)
                ?.mapNotNull { it?.toString() }
                .orEmpty()
            val reasonToken = extractBackgroundReasonToken(sipReasons)
            val q850 = extractBackgroundQ850Cause(sipReasons)
            val completedElsewhere = sipReasons.any {
                it.contains("Call completed elsewhere", ignoreCase = true)
            }
            val midCallFailure = answeredAt != null && !localHangup &&
                (isMidCallFailureToken(reasonToken) || isMidCallFailureQ850(q850))
            val outcome = when {
                midCallFailure -> "failed"
                answeredAt != null -> "completed"
                direction == "incoming" -> when {
                    localHangup -> "rejected"
                    completedElsewhere -> "cancelled"
                    else -> "missed"
                }
                localHangup -> "cancelled"
                code == 486 || code == 603 -> "rejected"
                reasonToken == "CARRIER_BUSY" || reasonToken == "CARRIER_CALL_REJECTED" -> "rejected"
                else -> "failed"
            }
            val durationMs = answeredAt?.let {
                runCatching {
                    (System.currentTimeMillis() - Instant.parse(it).toEpochMilli()).coerceAtLeast(0)
                }.getOrNull()
            }
            val ownNumber = call["own_number"]?.toString()?.trim().orEmpty()
            val transferSource = call["transfer_source"]?.toString()?.trim().orEmpty()
            val transferReason = call["transfer_reason"]?.toString()?.trim().orEmpty()
            val riskLevel = call["risk_level"]?.toString()?.trim().orEmpty()
            val riskTag = call["risk_tag"]?.toString()?.trim().orEmpty()
            val endReason = when {
                outcome == "cancelled" && direction == "incoming" && completedElsewhere ->
                    "已在其他设备接听"
                endEvent["dial_failure"] != null -> "未能发起呼叫（${endEvent["dial_failure"]}）"
                midCallFailure || outcome == "rejected" || outcome == "failed" ->
                    describeBackgroundEndReason(reasonToken, q850, code)
                else -> ""
            }

            val record = JSONObject().apply {
                put("id", call["id"]?.toString() ?: "")
                put("peer", call["peer"]?.toString() ?: "")
                put("direction", direction)
                put("outcome", outcome)
                put("started_at", call["started_at"]?.toString() ?: "")
                put("line_label", call["line_label"]?.toString() ?: "")
                if (durationMs != null) put("duration_ms", durationMs)
                if (ownNumber.isNotEmpty()) put("own_number", ownNumber)
                if (transferSource.isNotEmpty()) put("transfer_source", transferSource)
                if (transferReason.isNotEmpty()) put("transfer_reason", transferReason)
                if (riskLevel.isNotEmpty()) put("risk_level", riskLevel)
                if (riskTag.isNotEmpty()) put("risk_tag", riskTag)
                if (endReason.isNotEmpty()) put("end_reason", endReason)
                (endEvent["recording_path"] as? String)?.takeIf { it.isNotBlank() }?.let { recPath ->
                    put("recording_path", recPath)
                    (endEvent["recording_duration_ms"] as? Number)?.toLong()?.takeIf { it > 0L }?.let { dur ->
                        put("recording_duration_ms", dur)
                    }
                }
                endEvent["diagnostic"]?.let { put("diagnostic", it) }
            }
            val prefs = context.getSharedPreferences("simhub_phone", Context.MODE_PRIVATE)
            val existing = runCatching {
                JSONArray(prefs.getString("call_history", "[]") ?: "[]")
            }.getOrElse { JSONArray() }
            val updated = JSONArray().put(record)
            for (index in 0 until minOf(existing.length(), 199)) {
                updated.put(existing.get(index))
            }
            prefs.edit().putString("call_history", updated.toString()).apply()
            Log.i(TAG, "recorded ended call direction=$direction outcome=$outcome")
        }

        private fun extractBackgroundReasonToken(sipReasons: List<String>): String? {
            val regex = Regex("""SIP\s*;\s*cause\s*=\s*\d{3}\s*(?:;[^;]*)?;\s*text\s*=\s*"([A-Za-z0-9_]+)"""", RegexOption.IGNORE_CASE)
            for (header in sipReasons) {
                val m = regex.find(header)
                if (m != null) return m.groupValues[1].uppercase()
            }
            return null
        }

        private fun extractBackgroundQ850Cause(sipReasons: List<String>): Int? {
            val regex = Regex("""Q\.850\s*;\s*cause\s*=\s*(\d+)""", RegexOption.IGNORE_CASE)
            for (header in sipReasons) {
                val m = regex.find(header)
                if (m != null) return m.groupValues[1].toIntOrNull()
            }
            return null
        }

        private fun isMidCallFailureToken(token: String?): Boolean {
            if (token == null) return false
            return token in setOf(
                "ENGINE_MEDIA_FAILED",
                "ENGINE_MEDIA_TIMEOUT",
                "ENGINE_NO_AUDIO",
                "ENGINE_CALL_POLICY_ENDED",
                "ENGINE_EPOCH_CHANGED",
                "ENGINE_CALL_FAILED",
                "ENGINE_STATE_UNCERTAIN",
                "ENGINE_UNREACHABLE",
                "ENGINE_RESULT_UNKNOWN",
                "ENGINE_CALL_DISAPPEARED",
                "ENGINE_HANGUP_UNCONFIRMED",
                "UPSTREAM_CALL_FAILED",
            ) || token.startsWith("UPSTREAM_SIP_")
        }

        private fun isMidCallFailureQ850(q850: Int?): Boolean {
            return q850 in setOf(38, 41, 47, 102)
        }

        private fun describeBackgroundEndReason(
            token: String?,
            q850: Int?,
            code: Int?,
        ): String {
            return when {
                token == "CARRIER_BUSY" -> "对方正在通话中或忙线。"
                token == "CARRIER_CALL_REJECTED" -> "对方拒绝了来电。"
                token == "CARRIER_NO_ANSWER" -> "对方无人接听。"
                token == "CARRIER_CREDIT_LIMIT" -> "运营商计费拦截：可能是本机线路余额/套餐不足，或对方号码欠费停机。"
                token == "CARRIER_SERVICE_DENIED" -> "运营商拒绝提供本次通话服务。"
                token == "CARRIER_USER_UNKNOWN" -> "拨打的号码不存在。"
                token == "CARRIER_AUTH_REJECTED" -> "当前线路被运营商限制呼出。"
                token == "TEST_ROUTE_DISABLED" -> "该测试短号未启用。"
                token == "TEST_ENGINE_UNAVAILABLE" || token == "TEST_ENGINE_ERROR" -> "测试语音服务暂不可用。"
                token == "ENGINE_IMS_NOT_READY" -> "当前号码线路尚未完成 IMS 注册。"
                token == "ENGINE_LINE_BUSY" || token == "CALL_IN_PROGRESS" -> "当前线路正在通话中。"
                token == "ENGINE_LINE_NOT_FOUND" || token == "OUTBOUND_NOT_BOUND" -> "当前账号未绑定可用的外呼线路。"
                token == "LINE_SUSPENDED" -> "当前号码线路已被停用或暂停服务。"
                token == "LINE_UNAVAILABLE" -> "当前号码线路暂不可用。"
                token == "ENGINE_MEDIA_FAILED" || token == "ENGINE_NO_AUDIO" ->
                    "语音媒体连接中断，通话已结束。"
                token == "ENGINE_MEDIA_TIMEOUT" ->
                    "通话媒体超时中断，已自动结束。"
                token == "ENGINE_MEDIA_NOT_READY" || token == "ENGINE_MEDIA_CONFLICT" ->
                    "线路媒体通道尚未就绪或被占用。"
                token == "ENGINE_CALL_POLICY_ENDED" -> "通话因线路策略限制或资源不可用已结束。"
                token == "ENGINE_EPOCH_CHANGED" -> "网关状态已变更，请重新发起呼叫。"
                token == "ENGINE_DIAL_TIMEOUT" -> "呼叫响应超时，结果未知。"
                token == "ENGINE_UNREACHABLE" || token == "ENGINE_CALL_FAILED" -> "网关或线路异常，通话未能维持。"
                token == "ENGINE_RESULT_UNKNOWN" || token == "ENGINE_STATE_UNCERTAIN" || token == "ENGINE_CALL_DISAPPEARED" || token == "ENGINE_HANGUP_UNCONFIRMED" ->
                    "通话状态未确认，请先核对线路状态。"
                token == "UPSTREAM_SIP_487" || token == "UPSTREAM_CALL_FAILED" -> "呼叫被上游网络中止。"
                token == "CODEC_MISMATCH" -> "双方没有可用的音频编码。"
                token == "FORBIDDEN" || token == "MISSING_GATEWAY_ACCOUNT" || token == "ENGINE_UNAUTHORIZED" ->
                    "当前账号无权拨打该号码。"
                q850 == 41 -> "语音媒体连接中断，通话已结束。"
                q850 == 102 -> "通话媒体超时中断，已自动结束。"
                q850 == 47 -> "通话因线路策略限制或资源不可用已结束。"
                q850 == 38 -> "网关或线路连接异常，通话已中断。"
                q850 == 1 -> "拨打的号码不存在。"
                q850 == 17 -> "对方正在通话中或忙线。"
                q850 == 19 -> "对方无人接听。"
                q850 == 20 -> "对方暂时关机或不在服务区。"
                q850 == 21 -> "呼叫被对方或运营商拒绝。"
                code == 486 || code == 603 -> "对方正忙或已拒接。"
                code == 487 -> "呼叫被远端中止。"
                code != null && code >= 400 -> "未接通（SIP $code）"
                else -> "呼叫未成功"
            }
        }

        fun isHardwareSpeakerActive(context: Context): Boolean =
            AudioRouteHelper.currentRoute(context) == AudioRouteHelper.ROUTE_SPEAKER

        fun setSpeaker(context: Context, on: Boolean) {
            AudioRouteHelper.applyRoute(
                context,
                if (on) AudioRouteHelper.ROUTE_SPEAKER else AudioRouteHelper.ROUTE_EARPIECE,
            )
        }

        private fun start(context: Context, intent: Intent) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (error: Exception) {
                Log.e(TAG, "could not start call service", error)
            }
        }
    }

    private lateinit var manager: NotificationManager
    private var audioManager: AudioManager? = null
    private var focusRequest: AudioFocusRequest? = null
    private val ringWakeLockMonitor = Any()
    private var wakeLock: PowerManager.WakeLock? = null
    private var ringWakeLock: PowerManager.WakeLock? = null
    private var ringPartialWakeLock: PowerManager.WakeLock? = null
    private var keepAliveWakeLock: PowerManager.WakeLock? = null
    private var proximityWakeLock: PowerManager.WakeLock? = null
    private var currentCallAudioRoute: String = AudioRouteHelper.ROUTE_EARPIECE
    private var wifiLock: WifiManager.WifiLock? = null
    private var connectivityManager: ConnectivityManager? = null
    private var lastNetworkHandle: Long? = null
    private var lastLinkSignature: String? = null
    private var networkWasLost = false
    private var audioDeviceCallback: AudioDeviceCallback? = null
    private var commDeviceListener: Any? = null
    private var screenReceiverRegistered = false
    private var keepAliveAlarmReceiverRegistered = false
    private val mainHandler = Handler(Looper.getMainLooper())

    private val keepAliveRunnable = object : Runnable {
        override fun run() {
            if (hasEnabledAccounts()) {
                PhoneRuntime.core?.keepAliveOrRefresh(forceRegister = false)
            }
            AppUpdateHelper.maybeCheckInBackground(this@PhoneCallService)
            mainHandler.postDelayed(this, KEEP_ALIVE_INTERVAL_MS)
        }
    }

    private val idleStopRunnable = Runnable {
        if (!hasEnabledAccounts() && audioManager == null && PhoneRuntime.lastCall?.get("call") == null) {
            Log.i(TAG, "no enabled SIP accounts remain; stopping foreground service")
            stopSelf()
        }
    }

    private val screenOnReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            // Skip forced re-REGISTER while a call is active (e.g. proximity wake-up
            // when pulling the phone away from the ear).
            if (intent?.action == Intent.ACTION_SCREEN_ON && audioManager == null && hasEnabledAccounts()) {
                Log.i(TAG, "screen on, refreshing SIP transport & registration")
                PhoneRuntime.core?.keepAliveOrRefresh(forceRegister = true)
            }
        }
    }

    private val keepAliveAlarmReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != ACTION_KEEPALIVE_ALARM) return
            if (!hasEnabledAccounts()) {
                cancelKeepAliveAlarm()
                return
            }
            acquireKeepAliveWakeLock()
            Log.i(TAG, "wakeup alarm fired; refreshing SIP registration")
            PhoneRuntime.core?.keepAliveOrRefresh(forceRegister = true)
            scheduleKeepAliveAlarm()
        }
    }

    private val networkChangedRunnable = Runnable {
        Log.i(TAG, "network settled (handle=$lastNetworkHandle); refreshing SIP transport & registration")
        PhoneRuntime.core?.onNetworkChanged()
    }

    private val networkLostRunnable = Runnable {
        val active = connectivityManager?.activeNetwork
        if (active == null) {
            networkWasLost = true
            lastNetworkHandle = null
            lastLinkSignature = null
            Log.i(TAG, "default network lost; notifying SIP core")
            PhoneRuntime.core?.onNetworkLost()
        }
    }

    private fun buildLinkSignature(props: LinkProperties?): String {
        if (props == null) return ""
        val ifname = props.interfaceName.orEmpty()
        val ips = props.linkAddresses
            .mapNotNull { it.address }
            .filter { !it.isLoopbackAddress && !it.isLinkLocalAddress && !it.isAnyLocalAddress }
            .mapNotNull { it.hostAddress?.substringBefore('%') }
            .sorted()
            .joinToString(",")
        if (ips.isEmpty()) return ""
        val dns = props.dnsServers
            .mapNotNull { it.hostAddress?.substringBefore('%') }
            .sorted()
            .joinToString(",")
        return "$ifname|$ips|$dns"
    }

    private fun scheduleNetworkChanged() {
        mainHandler.removeCallbacks(networkLostRunnable)
        mainHandler.removeCallbacks(networkChangedRunnable)
        mainHandler.postDelayed(networkChangedRunnable, 250L)
    }

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val handle = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                network.networkHandle
            } else {
                0L
            }
            mainHandler.post {
                mainHandler.removeCallbacks(networkLostRunnable)
                local.simhub.phone.mobile.DeviceAccess.refresh()
                val props = runCatching { connectivityManager?.getLinkProperties(network) }.getOrNull()
                val sig = buildLinkSignature(props)
                val switched = networkWasLost ||
                    (lastNetworkHandle != null && lastNetworkHandle != handle) ||
                    (sig.isNotEmpty() && lastLinkSignature != null && lastLinkSignature != sig)
                networkWasLost = false
                lastNetworkHandle = handle
                if (sig.isNotEmpty()) lastLinkSignature = sig
                if (switched) {
                    scheduleNetworkChanged()
                } else {
                    Log.i(TAG, "network available, verifying SIP transport & registration")
                    PhoneRuntime.core?.keepAliveOrRefresh(forceRegister = false)
                }
            }
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            val handle = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                network.networkHandle
            } else {
                0L
            }
            val sig = buildLinkSignature(linkProperties)
            if (sig.isEmpty()) return
            mainHandler.post {
                mainHandler.removeCallbacks(networkLostRunnable)
                val changed = networkWasLost ||
                    (lastNetworkHandle != null && lastNetworkHandle != handle) ||
                    (lastLinkSignature != null && lastLinkSignature != sig)
                networkWasLost = false
                lastNetworkHandle = handle
                lastLinkSignature = sig
                if (changed) {
                    scheduleNetworkChanged()
                }
            }
        }

        override fun onLost(network: Network) {
            mainHandler.post {
                mainHandler.removeCallbacks(networkLostRunnable)
                // Brief grace period for Wi-Fi <-> cellular handoff before declaring offline.
                mainHandler.postDelayed(networkLostRunnable, 350L)
            }
        }
    }

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        Log.i(TAG, "audio focus changed: $change")
    }

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        PhoneRuntime.context = applicationContext
        manager = getSystemService(NotificationManager::class.java)
        SimHubConnectionService.ensureRegistered(applicationContext)
        createChannels()
        AppUpdateHelper.ensureChannel(this)
        connectivityManager = getSystemService(ConnectivityManager::class.java)
        runCatching {
            connectivityManager?.registerDefaultNetworkCallback(networkCallback)
        }.onFailure { err ->
            Log.w(TAG, "registerDefaultNetworkCallback failed: ${err.message}")
        }
        runCatching {
            val filter = IntentFilter(Intent.ACTION_SCREEN_ON)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(screenOnReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                registerReceiver(screenOnReceiver, filter)
            }
            screenReceiverRegistered = true
        }.onFailure { err ->
            Log.w(TAG, "registerReceiver ACTION_SCREEN_ON failed: ${err.message}")
        }
        runCatching {
            val alarmFilter = IntentFilter(ACTION_KEEPALIVE_ALARM)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(keepAliveAlarmReceiver, alarmFilter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                registerReceiver(keepAliveAlarmReceiver, alarmFilter)
            }
            keepAliveAlarmReceiverRegistered = true
        }.onFailure { err ->
            Log.w(TAG, "registerReceiver ACTION_KEEPALIVE_ALARM failed: ${err.message}")
        }
        mainHandler.postDelayed(keepAliveRunnable, KEEP_ALIVE_INTERVAL_MS)
        if (hasEnabledAccounts()) {
            scheduleKeepAliveAlarm()
        }
    }

    private fun hasEnabledAccounts(): Boolean =
        PhoneAccountStore.loadAll(applicationContext).any { it.enabled && it.hasCredential }

    private fun onSyncIdleRequested() {
        mainHandler.post {
            if (hasEnabledAccounts()) {
                mainHandler.removeCallbacks(idleStopRunnable)
                scheduleKeepAliveAlarm()
            } else {
                cancelKeepAliveAlarm()
                mainHandler.removeCallbacks(idleStopRunnable)
                mainHandler.postDelayed(idleStopRunnable, IDLE_SERVICE_STOP_DELAY_MS)
            }
        }
    }

    private fun ensureCoreBootstrapped() {
        val existingCore = PhoneRuntime.core
        if (existingCore == null) {
            val stored = PhoneAccountStore.loadAll(applicationContext)
            if (stored.any { it.enabled }) {
                val core = local.simhub.phone.sip.SipCoreFactory.create(PhoneRuntime::onCoreEvent)
                PhoneRuntime.core = core
                core.syncAccounts(stored, registerNow = true)
            } else {
                val config = PhoneRuntime.pendingConfig
                if (config != null) {
                    val core = local.simhub.phone.sip.SipCoreFactory.create(PhoneRuntime::onCoreEvent)
                    core.initialize(config)
                    PhoneRuntime.core = core
                    core.registerAll()
                }
            }
        } else {
            existingCore.ensureRegistered()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        PhoneRuntime.context = applicationContext
        when (intent?.action) {
            null, ACTION_START_CORE -> {
                val hasEnabled = hasEnabledAccounts()
                if (intent == null && !hasEnabled) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                showCurrentNotification()
                ensureCoreBootstrapped()
                if (hasEnabled) {
                    mainHandler.removeCallbacks(idleStopRunnable)
                    scheduleKeepAliveAlarm()
                } else {
                    cancelKeepAliveAlarm()
                    mainHandler.removeCallbacks(idleStopRunnable)
                    if (PhoneRuntime.pendingConfig == null) {
                        mainHandler.postDelayed(idleStopRunnable, IDLE_SERVICE_STOP_DELAY_MS)
                    }
                }
                return if (hasEnabled || PhoneRuntime.pendingConfig != null) {
                    START_STICKY
                } else {
                    START_NOT_STICKY
                }
            }
            ACTION_PUSH_WAKEUP -> {
                val hasEnabled = hasEnabledAccounts()
                if (!hasEnabled) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                val targetExtension = intent.getStringExtra(EXTRA_EXTENSION).orEmpty()
                mainHandler.removeCallbacks(idleStopRunnable)
                showCurrentNotification()
                acquireRingWakeLock()
                ensureCoreBootstrapped()
                PhoneRuntime.core?.onPushWakeup(targetExtension)
                return START_STICKY
            }
            ACTION_READY -> {
                IncomingRingController.stopRinging(applicationContext)
                stopRingWakeLock()
                showCurrentNotification()
                val hasEnabled = hasEnabledAccounts()
                if (hasEnabled) {
                    mainHandler.removeCallbacks(idleStopRunnable)
                    scheduleKeepAliveAlarm()
                } else {
                    cancelKeepAliveAlarm()
                    mainHandler.removeCallbacks(idleStopRunnable)
                    mainHandler.postDelayed(idleStopRunnable, IDLE_SERVICE_STOP_DELAY_MS)
                }
                return if (hasEnabled) START_STICKY else START_NOT_STICKY
            }
            ACTION_INCOMING -> {
                val callId = intent.getStringExtra(EXTRA_CALL_ID) ?: return START_STICKY
                val peer = intent.getStringExtra(EXTRA_PEER).orEmpty()
                val ownNumber = intent.getStringExtra(EXTRA_OWN_NUMBER).orEmpty()
                val transferSource = intent.getStringExtra(EXTRA_TRANSFER_SOURCE).orEmpty()
                val transferReason = intent.getStringExtra(EXTRA_TRANSFER_REASON).orEmpty()
                val riskLevel = intent.getStringExtra(EXTRA_RISK_LEVEL).orEmpty()
                val riskTag = intent.getStringExtra(EXTRA_RISK_TAG).orEmpty()
                IncomingRingController.startRinging(applicationContext, callId)
                mainHandler.removeCallbacks(idleStopRunnable)
                acquireRingWakeLock()
                manager.cancel(NOTIFICATION_READY)
                manager.cancel(NOTIFICATION_ACTIVE)
                showForeground(
                    NOTIFICATION_INCOMING,
                    incomingNotification(callId, peer, ownNumber, transferSource, transferReason, riskLevel, riskTag),
                )
                return START_STICKY
            }
            ACTION_ACTIVE -> {
                val callId = intent.getStringExtra(EXTRA_CALL_ID) ?: return START_STICKY
                val peer = intent.getStringExtra(EXTRA_PEER).orEmpty()
                val ownNumber = intent.getStringExtra(EXTRA_OWN_NUMBER).orEmpty()
                IncomingRingController.stopRinging(applicationContext)
                stopRingWakeLock()
                startCallAudio()
                manager.cancel(NOTIFICATION_READY)
                manager.cancel(NOTIFICATION_INCOMING)
                showForeground(NOTIFICATION_ACTIVE, activeNotification(callId, peer, ownNumber))
                return START_STICKY
            }
            ACTION_PREPARE_AUDIO -> {
                startCallAudio()
                return START_STICKY
            }
            ACTION_ANSWER -> {
                val callId = intent.getStringExtra(EXTRA_CALL_ID) ?: return START_STICKY
                IncomingRingController.stopRinging(applicationContext)
                stopRingWakeLock()
                startCallAudio()
                PhoneRuntime.core?.answer(callId)
                return START_STICKY
            }
            ACTION_HANGUP -> {
                val callId = intent.getStringExtra(EXTRA_CALL_ID) ?: return START_STICKY
                IncomingRingController.stopRinging(applicationContext)
                stopRingWakeLock()
                PhoneRuntime.core?.hangup(callId)
                return if (hasEnabledAccounts()) START_STICKY else START_NOT_STICKY
            }
            else -> {
                stopSelf()
                return START_NOT_STICKY
            }
        }
    }

    override fun onDestroy() {
        local.simhub.phone.mobile.DeviceAccess.configure(emptyList())
        mainHandler.removeCallbacks(keepAliveRunnable)
        mainHandler.removeCallbacks(idleStopRunnable)
        mainHandler.removeCallbacks(networkChangedRunnable)
        mainHandler.removeCallbacks(networkLostRunnable)
        cancelKeepAliveAlarm()
        if (screenReceiverRegistered) {
            runCatching { unregisterReceiver(screenOnReceiver) }
            screenReceiverRegistered = false
        }
        if (keepAliveAlarmReceiverRegistered) {
            runCatching { unregisterReceiver(keepAliveAlarmReceiver) }
            keepAliveAlarmReceiverRegistered = false
        }
        keepAliveWakeLock?.let { wl ->
            runCatching { if (wl.isHeld) wl.release() }
        }
        keepAliveWakeLock = null
        runCatching {
            connectivityManager?.unregisterNetworkCallback(networkCallback)
        }
        connectivityManager = null
        IncomingRingController.stopAll(applicationContext)
        DialpadFeedbackHelper.release()
        stopRingWakeLock()
        stopCallAudio()
        releaseProximityWakeLock(waitForNoProximity = false)
        if (activeInstance === this) {
            activeInstance = null
        }
        PhoneRuntime.core?.dispose()
        PhoneRuntime.core = null
        manager.cancel(NOTIFICATION_READY)
        manager.cancel(NOTIFICATION_INCOMING)
        manager.cancel(NOTIFICATION_ACTIVE)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun showCurrentNotification() {
        val call = PhoneRuntime.lastCall?.get("call") as? Map<*, *>
        if (call == null) {
            IncomingRingController.stopRinging(applicationContext)
            showReady()
            return
        }
        val callId = call["id"]?.toString()
        val peer = call["peer"]?.toString().orEmpty()
        val ownNumber = call["own_number"]?.toString().orEmpty()
        val transferSource = call["transfer_source"]?.toString().orEmpty()
        val transferReason = call["transfer_reason"]?.toString().orEmpty()
        val riskLevel = call["risk_level"]?.toString().orEmpty()
        val riskTag = call["risk_tag"]?.toString().orEmpty()
        when (call["phase"]?.toString()) {
            "incoming" -> if (callId != null) {
                manager.cancel(NOTIFICATION_READY)
                manager.cancel(NOTIFICATION_ACTIVE)
                showForeground(
                    NOTIFICATION_INCOMING,
                    incomingNotification(callId, peer, ownNumber, transferSource, transferReason, riskLevel, riskTag),
                )
            } else {
                IncomingRingController.stopRinging(applicationContext)
                showReady()
            }
            "active" -> if (callId != null) {
                IncomingRingController.stopRinging(applicationContext)
                manager.cancel(NOTIFICATION_READY)
                manager.cancel(NOTIFICATION_INCOMING)
                showForeground(NOTIFICATION_ACTIVE, activeNotification(callId, peer, ownNumber))
            } else {
                IncomingRingController.stopRinging(applicationContext)
                showReady()
            }
            else -> {
                IncomingRingController.stopRinging(applicationContext)
                showReady()
            }
        }
    }

    private fun showReady() {
        stopCallAudio()
        manager.cancel(NOTIFICATION_INCOMING)
        manager.cancel(NOTIFICATION_ACTIVE)
        showForeground(NOTIFICATION_READY, readyNotification())
    }

    private fun startCallAudio() {
        if (audioManager != null) return
        RecordingPlaybackHelper.stop(notify = true)
        val audio = getSystemService(AudioManager::class.java)
        audioManager = audio
        audio.mode = AudioManager.MODE_IN_COMMUNICATION
        val core = PhoneRuntime.core
        // Honor an explicit in-call user route toggle during dialing/ringing; otherwise
        // always start on Bluetooth/wired headset if connected, or earpiece (never sticky speaker).
        val desiredRoute = core?.pendingUserAudioRoute()
            ?: AudioRouteHelper.preferredInitialRoute(applicationContext)
        AudioRouteHelper.applyRoute(applicationContext, desiredRoute)
        PhoneRuntime.telecomConnection?.setCallAudioRoute(desiredRoute)
        val actualRoute = AudioRouteHelper.currentRoute(applicationContext)
        currentCallAudioRoute = actualRoute
        core?.emitAudioRoutes(AudioRouteHelper.listAvailableRoutes(applicationContext))
        core?.syncHardwareAudioRoute(actualRoute)
        registerAudioCallbacks(audio)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                .setOnAudioFocusChangeListener(focusListener)
                .build()
            focusRequest = request
            audio.requestAudioFocus(request)
        } else {
            @Suppress("DEPRECATION")
            audio.requestAudioFocus(
                focusListener,
                AudioManager.STREAM_VOICE_CALL,
                AudioManager.AUDIOFOCUS_GAIN_TRANSIENT,
            )
        }
        val power = getSystemService(PowerManager::class.java)
        wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SimHubPhone:call").apply {
            setReferenceCounted(false)
            acquire(10 * 60 * 1000L)
        }
        val wifi = applicationContext.getSystemService(WifiManager::class.java)
        wifiLock = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "SimHubPhone:call").apply {
            setReferenceCounted(false)
            acquire()
        }
        updateProximityWakeLock()
    }

    private fun stopCallAudio() {
        releaseProximityWakeLock(waitForNoProximity = true)
        currentCallAudioRoute = AudioRouteHelper.ROUTE_EARPIECE
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        wifiLock?.let { if (it.isHeld) it.release() }
        wifiLock = null
        audioManager?.let { audio ->
            unregisterAudioCallbacks(audio)
            AudioRouteHelper.clearRoute(applicationContext)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                focusRequest?.let { audio.abandonAudioFocusRequest(it) }
            } else {
                @Suppress("DEPRECATION")
                audio.abandonAudioFocus(focusListener)
            }
            audio.mode = AudioManager.MODE_NORMAL
        }
        PhoneRuntime.core?.resetCallAudioState()
        PhoneRuntime.core?.emitAudioRoutes(AudioRouteHelper.listAvailableRoutes(applicationContext))
        focusRequest = null
        audioManager = null
    }

    private fun registerAudioCallbacks(audio: AudioManager) {
        val deviceCb = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
                refreshAudioRoutesSnapshot()
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
                refreshAudioRoutesSnapshot()
            }
        }
        audioDeviceCallback = deviceCb
        runCatching { audio.registerAudioDeviceCallback(deviceCb, mainHandler) }
            .onFailure { Log.w(TAG, "registerAudioDeviceCallback failed: ${it.message}") }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val listener = AudioManager.OnCommunicationDeviceChangedListener {
                refreshAudioRoutesSnapshot()
            }
            commDeviceListener = listener
            runCatching { audio.addOnCommunicationDeviceChangedListener(mainExecutor, listener) }
                .onFailure { Log.w(TAG, "addOnCommunicationDeviceChangedListener failed: ${it.message}") }
        }
    }

    private fun unregisterAudioCallbacks(audio: AudioManager) {
        audioDeviceCallback?.let { cb ->
            runCatching { audio.unregisterAudioDeviceCallback(cb) }
        }
        audioDeviceCallback = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (commDeviceListener as? AudioManager.OnCommunicationDeviceChangedListener)?.let { l ->
                runCatching { audio.removeOnCommunicationDeviceChangedListener(l) }
            }
        }
        commDeviceListener = null
    }

    private fun refreshAudioRoutesSnapshot() {
        val actualRoute = AudioRouteHelper.currentRoute(applicationContext)
        currentCallAudioRoute = actualRoute
        updateProximityWakeLock()
        val core = PhoneRuntime.core ?: return
        core.emitAudioRoutes(AudioRouteHelper.listAvailableRoutes(applicationContext))
        core.syncHardwareAudioRoute(actualRoute)
    }

    private fun onAudioRouteUpdated(route: String) {
        mainHandler.post {
            currentCallAudioRoute = AudioRouteHelper.normalizeRoute(route)
            updateProximityWakeLock()
        }
    }

    private fun updateProximityWakeLock() {
        val shouldHold = audioManager != null && currentCallAudioRoute == AudioRouteHelper.ROUTE_EARPIECE
        if (shouldHold) {
            acquireProximityWakeLock()
        } else {
            releaseProximityWakeLock(waitForNoProximity = true)
        }
    }

    private fun acquireProximityWakeLock() {
        if (proximityWakeLock?.isHeld == true) return
        val power = getSystemService(PowerManager::class.java) ?: return
        if (!power.isWakeLockLevelSupported(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK)) {
            return
        }
        proximityWakeLock = runCatching {
            power.newWakeLock(
                PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK,
                "SimHubPhone:proximity",
            ).apply {
                setReferenceCounted(false)
                acquire(PROXIMITY_LOCK_TIMEOUT_MS)
            }
        }.onFailure { err ->
            Log.w(TAG, "acquireProximityWakeLock failed: ${err.message}")
        }.getOrNull()
        if (proximityWakeLock?.isHeld == true) {
            Log.i(TAG, "proximity screen-off lock acquired (route=$currentCallAudioRoute)")
        }
    }

    private fun releaseProximityWakeLock(waitForNoProximity: Boolean) {
        val wl = proximityWakeLock ?: return
        proximityWakeLock = null
        runCatching {
            if (wl.isHeld) {
                if (waitForNoProximity) {
                    wl.release(PowerManager.RELEASE_FLAG_WAIT_FOR_NO_PROXIMITY)
                } else {
                    wl.release()
                }
                Log.i(TAG, "proximity screen-off lock released (waitForNoProximity=$waitForNoProximity)")
            }
        }.onFailure { err ->
            Log.w(TAG, "releaseProximityWakeLock failed: ${err.message}")
        }
    }

    private fun keepAliveAlarmIntent(): PendingIntent =
        PendingIntent.getBroadcast(
            this,
            ALARM_REQUEST_CODE,
            Intent(ACTION_KEEPALIVE_ALARM).setPackage(packageName),
            pendingIntentFlags(),
        )

    private fun scheduleKeepAliveAlarm() {
        if (!hasEnabledAccounts()) {
            cancelKeepAliveAlarm()
            return
        }
        val alarm = getSystemService(AlarmManager::class.java) ?: return
        val triggerAt = SystemClock.elapsedRealtime() + KEEP_ALIVE_ALARM_INTERVAL_MS
        val pi = keepAliveAlarmIntent()
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                alarm.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
            } else {
                alarm.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
            }
        }.onFailure { err ->
            Log.w(TAG, "scheduleKeepAliveAlarm failed: ${err.message}")
        }
    }

    private fun cancelKeepAliveAlarm() {
        val alarm = getSystemService(AlarmManager::class.java) ?: return
        runCatching { alarm.cancel(keepAliveAlarmIntent()) }
    }

    private fun acquireKeepAliveWakeLock() {
        val power = getSystemService(PowerManager::class.java) ?: return
        val wl = keepAliveWakeLock ?: power.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "SimHubPhone:keepalive_tick",
        ).apply {
            setReferenceCounted(false)
            keepAliveWakeLock = this
        }
        runCatching { wl.acquire(KEEP_ALIVE_WAKE_LOCK_MS) }
            .onFailure { err -> Log.w(TAG, "acquireKeepAliveWakeLock failed: ${err.message}") }
    }

    private fun acquireRingWakeLock() {
        val power = getSystemService(PowerManager::class.java) ?: return
        synchronized(ringWakeLockMonitor) {
            if (ringPartialWakeLock?.isHeld != true) {
                ringPartialWakeLock = runCatching {
                    power.newWakeLock(
                        PowerManager.PARTIAL_WAKE_LOCK,
                        "SimHubPhone:incoming_cpu",
                    ).apply {
                        setReferenceCounted(false)
                        acquire(35_000L)
                    }
                }.onFailure { err ->
                    Log.w(TAG, "acquireRingPartialWakeLock failed: ${err.message}")
                }.getOrNull()
            }
            if (ringWakeLock?.isHeld != true) {
                @Suppress("DEPRECATION")
                ringWakeLock = runCatching {
                    power.newWakeLock(
                        PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                            PowerManager.ACQUIRE_CAUSES_WAKEUP or
                            PowerManager.ON_AFTER_RELEASE,
                        "SimHubPhone:incoming_ring",
                    ).apply {
                        setReferenceCounted(false)
                        acquire(35_000L)
                    }
                }.onFailure { err ->
                    Log.w(TAG, "acquireRingWakeLock failed: ${err.message}")
                }.getOrNull()
            }
        }
    }

    private fun stopRingWakeLock() {
        synchronized(ringWakeLockMonitor) {
            ringWakeLock?.let { wl ->
                runCatching {
                    if (wl.isHeld) wl.release()
                }
            }
            ringWakeLock = null
            ringPartialWakeLock?.let { wl ->
                runCatching {
                    if (wl.isHeld) wl.release()
                }
            }
            ringPartialWakeLock = null
        }
    }

    private fun showForeground(id: Int, notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val needsMicrophone = id == NOTIFICATION_ACTIVE
            val type = if (needsMicrophone) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL
            }
            try {
                startForeground(id, notification, type)
                return
            } catch (error: Exception) {
                Log.e(TAG, "phoneCall foreground type failed", error)
            }
            if (needsMicrophone) {
                try {
                    startForeground(id, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL)
                    return
                } catch (error: Exception) {
                    Log.e(TAG, "fallback phoneCall foreground type failed", error)
                }
            }
        }
        startForeground(id, notification)
    }

    private fun createChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        runCatching { manager.deleteNotificationChannel(LEGACY_CHANNEL_INCOMING) }
        runCatching { manager.deleteNotificationChannel(LEGACY_CHANNEL_INCOMING_V2) }
        val incoming = NotificationChannel(
            CHANNEL_INCOMING,
            "来电",
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = "SIP 来电"
            // Incoming ringtone & vibration are owned by IncomingRingController so the app
            // supports custom/system ringtones, vibration patterns, and volume-key silencing.
            enableVibration(false)
            setSound(null, null)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            runCatching { setBypassDnd(true) }
        }
        val active = NotificationChannel(
            CHANNEL_ACTIVE,
            "通话中",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "正在进行的 SIP 通话"
        }
        val ready = NotificationChannel(
            CHANNEL_READY,
            "SIP 在线",
            NotificationManager.IMPORTANCE_MIN,
        ).apply {
            description = "保持 SIP 注册和后台接听"
            setShowBadge(false)
        }
        manager.createNotificationChannels(listOf(incoming, active, ready))
    }

    private fun builder(channel: String): Notification.Builder =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, channel)
        } else {
            Notification.Builder(this)
        }

    private fun pendingIntentFlags(): Int =
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE

    private fun openIntent(): PendingIntent =
        PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            pendingIntentFlags(),
        )

    private fun openIncomingIntent(callId: String): PendingIntent =
        PendingIntent.getActivity(
            this,
            10,
            Intent(this, MainActivity::class.java)
                .addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP,
                )
                .putExtra(EXTRA_FROM_INCOMING_CALL, true)
                .putExtra(EXTRA_CALL_ID, callId),
            pendingIntentFlags(),
        )

    private fun actionIntent(action: String, requestCode: Int, callId: String): PendingIntent =
        PendingIntent.getService(
            this,
            requestCode,
            Intent(this, PhoneCallService::class.java)
                .setAction(action)
                .putExtra(EXTRA_CALL_ID, callId),
            pendingIntentFlags(),
        )

    private fun readyNotification(): Notification =
        builder(CHANNEL_READY)
            .setSmallIcon(android.R.drawable.ic_menu_call)
            .setContentTitle("SIP 在线")
            .setContentText("等待来电")
            .setContentIntent(openIntent())
            .setCategory(Notification.CATEGORY_SERVICE)
            .setPriority(Notification.PRIORITY_MIN)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()

    private fun incomingNotification(
        callId: String,
        peer: String,
        ownNumber: String,
        transferSource: String,
        transferReason: String = "",
        riskLevel: String = "",
        riskTag: String = "",
    ): Notification {
        val caller = peer.ifBlank { "未知号码" }
        val isAi = transferSource.equals("ai", ignoreCase = true) ||
            transferSource.startsWith("ai", ignoreCase = true)
        val riskPrefix = when (riskLevel.lowercase()) {
            "high_risk" -> "[高危预警] "
            "warn", "suspect" -> "[疑似骚扰] "
            else -> ""
        }
        val baseTitle = if (isAi) {
            "AI 转人工来电 · $caller"
        } else {
            "来电 · $caller"
        }
        val title = "$riskPrefix$baseTitle"
        val textParts = mutableListOf<String>()
        if (ownNumber.isNotBlank()) textParts.add("打给本机号码：$ownNumber")
        if (riskPrefix.isNotEmpty() && riskTag.isNotBlank()) textParts.add("风险标记：$riskTag")
        if (isAi && transferReason.isNotBlank()) textParts.add("转接原因：$transferReason")
        val text = if (textParts.isNotEmpty()) textParts.joinToString(" · ") else "点击接听或拒接"
        val incomingPending = openIncomingIntent(callId)
        val answerPending = actionIntent(ACTION_ANSWER, 1, callId)
        val declinePending = actionIntent(ACTION_HANGUP, 2, callId)
        val builder = builder(CHANNEL_INCOMING)
            .setSmallIcon(android.R.drawable.ic_menu_call)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(incomingPending)
            .setFullScreenIntent(incomingPending, true)
            .setCategory(Notification.CATEGORY_CALL)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setPriority(Notification.PRIORITY_MAX)
            .setOngoing(true)
            .setAutoCancel(false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val callerPerson = Person.Builder()
                .setName(caller)
                .setImportant(true)
                .build()
            builder.setStyle(
                Notification.CallStyle.forIncomingCall(
                    callerPerson,
                    declinePending,
                    answerPending,
                ),
            )
        } else {
            builder.addAction(
                android.R.drawable.ic_menu_call,
                "接听",
                answerPending,
            )
            builder.addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                "拒接",
                declinePending,
            )
        }
        return builder.build()
    }

    private fun activeNotification(callId: String, peer: String, ownNumber: String): Notification {
        val caller = peer.ifBlank { "未知号码" }
        val title = "通话中 · $caller"
        val text = if (ownNumber.isNotBlank()) "本机号码：$ownNumber" else caller
        val hangupPending = actionIntent(ACTION_HANGUP, 1, callId)
        val builder = builder(CHANNEL_ACTIVE)
            .setSmallIcon(android.R.drawable.ic_menu_call)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(openIntent())
            .setCategory(Notification.CATEGORY_CALL)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setPriority(Notification.PRIORITY_LOW)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val callerPerson = Person.Builder()
                .setName(caller)
                .setImportant(true)
                .build()
            builder.setUsesChronometer(true)
            builder.setStyle(Notification.CallStyle.forOngoingCall(callerPerson, hangupPending))
        } else {
            builder.addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                "挂断",
                hangupPending,
            )
        }
        return builder.build()
    }
}
