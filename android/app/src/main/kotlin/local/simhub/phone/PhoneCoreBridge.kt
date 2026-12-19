package local.simhub.phone

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import local.simhub.phone.audio.AudioRouteHelper
import local.simhub.phone.audio.CallRecorder
import local.simhub.phone.audio.DialpadFeedbackHelper
import local.simhub.phone.audio.IncomingRingController
import local.simhub.phone.audio.RecordingPlaybackHelper
import local.simhub.phone.audio.SoundSettingsStore
import local.simhub.phone.push.PushWakeupCoordinator
import local.simhub.phone.sip.OutgoingDial
import local.simhub.phone.update.AppUpdateHelper

/**
 * Bridge between Flutter's PhoneCore and the process-wide SIP core owned by
 * [PhoneCallService]. Destroying the Flutter activity hides the UI but does not
 * stop SIP registration, the call or the audio path.
 */
class PhoneCoreBridge(
    engine: FlutterEngine,
    private val onScanQrRequested: ((Boolean, MethodChannel.Result) -> Unit)? = null,
    private val onPickSystemRingtone: ((MethodChannel.Result) -> Unit)? = null,
    private val onPickCustomRingtone: ((MethodChannel.Result) -> Unit)? = null,
    private val onRequestMicrophone: (() -> Unit)? = null,
) : MethodChannel.MethodCallHandler, EventChannel.StreamHandler {

    private val methods =
        MethodChannel(engine.dartExecutor.binaryMessenger, "simhub.phone/core")
    private val events =
        EventChannel(engine.dartExecutor.binaryMessenger, "simhub.phone/events")
    private var eventSink: EventChannel.EventSink? = null

    init {
        methods.setMethodCallHandler(this)
        events.setStreamHandler(this)
        PhoneRuntime.bridge = this
        RecordingPlaybackHelper.setEventSink { emitFromService(it) }
    }

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        try {
            when (call.method) {
                "initialize" -> {
                    val args = call.arguments as? Map<*, *>
                        ?: throw IllegalArgumentException("initialize requires a map")
                    PhoneRuntime.pendingConfig = args
                    ensureCore().initialize(args)
                    PhoneCallService.startCore(requireContext())
                    replayState()
                    result.success(null)
                }
                "loadAccounts" -> {
                    val ctx = requireContext()
                    val stored = PhoneAccountStore.loadAll(ctx)
                    val core = ensureCore()
                    if (stored.isNotEmpty()) {
                        core.syncAccounts(stored, registerNow = false)
                        if (stored.any { it.enabled && it.hasCredential }) {
                            PhoneCallService.startCore(ctx)
                        } else {
                            PhoneCallService.syncIdleState(ctx)
                        }
                    }
                    result.success(core.accountsPayload())
                }
                "upsertAccounts" -> {
                    val ctx = requireContext()
                    @Suppress("UNCHECKED_CAST")
                    val rawAccounts = (call.argument<List<*>>("accounts") ?: emptyList<Any>())
                        .filterIsInstance<Map<*, *>>()
                    val registerNow = call.argument<Boolean>("register_now") != false
                    val stored = PhoneAccountStore.upsert(ctx, rawAccounts)
                    val core = ensureCore()
                    core.syncAccounts(stored, registerNow = registerNow)
                    if (stored.any { it.enabled && it.hasCredential }) {
                        PhoneCallService.startCore(ctx)
                    } else {
                        PhoneCallService.syncIdleState(ctx)
                    }
                    result.success(core.accountsPayload())
                }
                "updateAccountMeta" -> {
                    val ctx = requireContext()
                    val key = call.argument<String>("account_key").orEmpty()
                    val label = call.argument<String>("label")
                    val group = call.argument<String>("group")
                    val stored = PhoneAccountStore.updateMeta(ctx, key, label, group)
                    ensureCore().syncAccounts(stored, registerNow = false)
                    result.success(null)
                }
                "setAccountEnabled" -> {
                    val ctx = requireContext()
                    val key = call.argument<String>("account_key").orEmpty()
                    val enabled = call.argument<Boolean>("enabled") == true
                    val stored = PhoneAccountStore.setEnabled(ctx, key, enabled)
                    ensureCore().syncAccounts(stored, registerNow = enabled)
                    if (stored.any { it.enabled && it.hasCredential }) {
                        PhoneCallService.startCore(ctx)
                    } else {
                        PhoneCallService.syncIdleState(ctx)
                    }
                    result.success(null)
                }
                "removeAccount" -> {
                    val ctx = requireContext()
                    val key = call.argument<String>("account_key").orEmpty()
                    val stored = PhoneAccountStore.remove(ctx, key)
                    ensureCore().syncAccounts(stored, registerNow = false)
                    PhoneCallService.syncIdleState(ctx)
                    result.success(null)
                }
                "removeAccounts" -> {
                    val ctx = requireContext()
                    val keys = (call.argument<List<*>>("account_keys") ?: emptyList<Any>())
                        .mapNotNull { it?.toString()?.trim()?.takeIf { s -> s.isNotEmpty() } }
                    val stored = PhoneAccountStore.removeMany(ctx, keys)
                    val core = ensureCore()
                    core.syncAccounts(stored, registerNow = false)
                    PhoneCallService.syncIdleState(ctx)
                    result.success(core.accountsPayload())
                }
                "selectDefaultAccount" -> {
                    val ctx = requireContext()
                    val key = call.argument<String>("account_key").orEmpty()
                    val stored = PhoneAccountStore.selectDefault(ctx, key)
                    ensureCore().syncAccounts(stored, registerNow = false)
                    result.success(null)
                }
                "register" -> {
                    local.simhub.phone.mobile.DeviceAccess.refresh()
                    val ctx = requireContext()
                    val stored = PhoneAccountStore.loadAll(ctx)
                    val core = ensureCore()
                    if (stored.isNotEmpty()) {
                        core.syncAccounts(stored, registerNow = true)
                        PhoneCallService.startCore(ctx)
                    }
                    core.registerAll()
                    result.success(null)
                }
                "unregister" -> {
                    PhoneRuntime.core?.unregisterAll()
                    result.success(null)
                }
                "reportDialFailure" -> {
                    local.simhub.phone.mobile.DeviceAccess.report(call)
                    result.success(null)
                }
                "dial" -> {
                    val number = call.argument<String>("number").orEmpty()
                    val accountKey = call.argument<String>("account_key")
                    val request = OutgoingDial(number, accountKey, call.argument("attempt_id"), result)
                    SimHubConnectionService.place(requireContext(), request)
                }
                "answer" -> {
                    val ctx = requireContext()
                    IncomingRingController.stopRinging(ctx)
                    PhoneCallService.prepareCallAudio(ctx)
                    requireCore().answer(call.argument<String>("call_id").orEmpty())
                    result.success(null)
                }
                "hangup" -> {
                    IncomingRingController.stopRinging(requireContext())
                    requireCore().hangup(call.argument<String>("call_id"))
                    result.success(null)
                }
                "setMute" -> {
                    requireCore().setMute(call.argument<Boolean>("muted") == true)
                    result.success(null)
                }
                "setHold" -> {
                    requireCore().setHold(call.argument<Boolean>("held") == true)
                    result.success(null)
                }
                "setRecording" -> {
                    val ok = requireCore().setRecording(call.argument<Boolean>("enabled") == true)
                    result.success(ok)
                }
                "playRecording" -> {
                    val path = call.argument<String>("path").orEmpty()
                    result.success(RecordingPlaybackHelper.play(requireContext(), path))
                }
                "stopRecordingPlayback" -> {
                    RecordingPlaybackHelper.stop(notify = true)
                    result.success(null)
                }
                "shareRecording" -> {
                    val path = call.argument<String>("path").orEmpty()
                    result.success(CallRecorder.shareRecording(requireContext(), path))
                }
                "deleteRecording" -> {
                    val path = call.argument<String>("path").orEmpty()
                    RecordingPlaybackHelper.stop(notify = true)
                    result.success(CallRecorder.deleteRecording(requireContext(), path))
                }
                "clearRecordings" -> {
                    RecordingPlaybackHelper.stop(notify = true)
                    CallRecorder.clearAllRecordings(requireContext())
                    result.success(null)
                }
                "setAudioRoute" -> {
                    val ctx = requireContext()
                    val route = AudioRouteHelper.normalizeRoute(call.argument<String>("route"))
                    val deviceId = call.argument<Number>("device_id")?.toInt()
                    requireCore().setAudioRoute(route)
                    AudioRouteHelper.applyRoute(ctx, route, deviceId)
                    PhoneRuntime.telecomConnection?.setCallAudioRoute(route)
                    result.success(null)
                }
                "getAudioRoutes" -> {
                    result.success(AudioRouteHelper.listAvailableRoutes(requireContext()))
                }
                "sendDtmf" -> {
                    requireCore().sendDtmf(call.argument<String>("digit").orEmpty())
                    result.success(null)
                }
                "scanQrCode" -> {
                    val scanner = onScanQrRequested
                    if (scanner != null) {
                        scanner(false, result)
                    } else {
                        result.success(null)
                    }
                }
                "scanQrCodes" -> {
                    val scanner = onScanQrRequested
                    if (scanner != null) {
                        scanner(true, result)
                    } else {
                        result.success(emptyList<String>())
                    }
                }
                "reportBatchScanStatus" -> {
                    val value = call.argument<String>("value").orEmpty()
                    val ok = call.argument<Boolean>("ok") ?: true
                    val message = call.argument<String>("message").orEmpty()
                    QrScanActivity.activeInstance?.onBatchImportFeedback(value, ok, message)
                    result.success(null)
                }
                "loadHistory" -> {
                    result.success(historyPrefs().getString("call_history", "[]"))
                }
                "saveHistory" -> {
                    val json = call.argument<String>("json").orEmpty()
                    historyPrefs().edit().putString("call_history", json).apply()
                    result.success(null)
                }
                "getBackgroundReadiness" -> {
                    result.success(BackgroundReadinessHelper.readStatus(requireContext()))
                }
                "getPushStatus" -> {
                    result.success(PushWakeupCoordinator.statusSnapshot(requireContext()))
                }
                "registerPushToken" -> {
                    PushWakeupCoordinator.registerDeviceToken(
                        context = requireContext(),
                        gatewayBaseUrl = call.argument<String>("gateway_base_url").orEmpty(),
                        bearerToken = call.argument<String>("bearer_token").orEmpty(),
                        channel = call.argument<String>("channel").orEmpty(),
                        token = call.argument<String>("token").orEmpty(),
                        extension = call.argument<String>("extension").orEmpty(),
                    ) { ok, err ->
                        if (ok) {
                            result.success(PushWakeupCoordinator.statusSnapshot(requireContext()))
                        } else {
                            result.error("push_register_failed", err ?: "register push token failed", null)
                        }
                    }
                }
                "unregisterPushToken" -> {
                    PushWakeupCoordinator.unregisterDeviceToken(
                        context = requireContext(),
                        gatewayBaseUrl = call.argument<String>("gateway_base_url").orEmpty(),
                        bearerToken = call.argument<String>("bearer_token").orEmpty(),
                        channel = call.argument<String>("channel").orEmpty(),
                        token = call.argument<String>("token").orEmpty(),
                    ) { ok, err ->
                        if (ok) {
                            result.success(PushWakeupCoordinator.statusSnapshot(requireContext()))
                        } else {
                            result.error("push_unregister_failed", err ?: "unregister push token failed", null)
                        }
                    }
                }
                "dismissBackgroundReadinessPrompt" -> {
                    val ctx = requireContext()
                    BackgroundReadinessHelper.dismissPrompt(ctx)
                    result.success(BackgroundReadinessHelper.readStatus(ctx))
                }
                "openBackgroundSetting" -> {
                    val target = call.argument<String>("target").orEmpty()
                    if (target == "microphone" && onRequestMicrophone != null) {
                        onRequestMicrophone.invoke()
                    } else {
                        BackgroundReadinessHelper.openSetting(requireContext(), target)
                    }
                    result.success(null)
                }
                "getAppVersion" -> {
                    result.success(AppUpdateHelper.getAppVersion(requireContext()))
                }
                "getUpdateCacheDir" -> {
                    result.success(AppUpdateHelper.getUpdateCacheDir(requireContext()))
                }
                "installApk" -> {
                    val path = call.argument<String>("file_path").orEmpty()
                    val expectedSha256 = call.argument<String>("expected_sha256").orEmpty()
                    result.success(AppUpdateHelper.installApk(requireContext(), path, expectedSha256))
                }
                "recordUpdateCheck" -> {
                    AppUpdateHelper.recordCheckCompleted(requireContext())
                    result.success(null)
                }
                "showUpdateNotification" -> {
                    val version = call.argument<String>("version").orEmpty()
                    val tag = call.argument<String>("tag").orEmpty()
                    val buildNumber = call.argument<Number>("build_number")?.toInt()
                    val notes = call.argument<String>("notes").orEmpty()
                    result.success(
                        AppUpdateHelper.showUpdateNotification(
                            context = requireContext(),
                            version = version,
                            tag = tag,
                            buildNumber = buildNumber,
                            notes = notes,
                        ),
                    )
                }
                "cancelUpdateNotification" -> {
                    val clearNotified = call.argument<Boolean>("clear_notified") == true
                    AppUpdateHelper.cancelUpdateNotification(
                        context = requireContext(),
                        clearNotified = clearNotified,
                    )
                    result.success(null)
                }
                "consumePendingUpdateOpen" -> {
                    val pending = PhoneRuntime.pendingOpenUpdateSheet
                    PhoneRuntime.pendingOpenUpdateSheet = false
                    result.success(pending)
                }
                "loadSoundSettings" -> {
                    val ctx = requireContext()
                    result.success(
                        mapOf(
                            "settings" to SoundSettingsStore.load(ctx).toMap(),
                            "environment" to SoundSettingsStore.readEnvironment(ctx),
                        ),
                    )
                }
                "saveSoundSettings" -> {
                    val args = call.arguments as? Map<*, *>
                        ?: throw IllegalArgumentException("saveSoundSettings requires a map")
                    val saved = SoundSettingsStore.save(requireContext(), args)
                    if (local.simhub.phone.sip.SipCoreFactory.activeEngine() ==
                        local.simhub.phone.sip.SipCoreFactory.ENGINE_BARESIP
                    ) {
                        local.simhub.phone.sip.BaresipNative.setNoiseSuppressionIfLoaded(
                            saved.aiNoiseSuppression,
                        )
                    }
                    result.success(saved.toMap())
                }
                "pickSystemRingtone" -> {
                    val picker = onPickSystemRingtone
                    if (picker != null) {
                        picker(result)
                    } else {
                        result.success(null)
                    }
                }
                "pickCustomRingtone" -> {
                    val picker = onPickCustomRingtone
                    if (picker != null) {
                        picker(result)
                    } else {
                        result.success(null)
                    }
                }
                "deleteCustomRingtone" -> {
                    SoundSettingsStore.deleteCustomAudio(requireContext())
                    result.success(null)
                }
                "startRingtonePreview" -> {
                    val loop = call.argument<Boolean>("loop") == true
                    val withVibration = call.argument<Boolean>("with_vibration") == true
                    result.success(
                        IncomingRingController.startPreview(
                            requireContext(),
                            loop = loop,
                            withVibration = withVibration,
                        ),
                    )
                }
                "updateRingtonePreviewVolume" -> {
                    val volume = call.argument<Number>("volume")?.toInt() ?: 100
                    IncomingRingController.updatePreviewVolume(volume)
                    result.success(null)
                }
                "stopRingtonePreview" -> {
                    IncomingRingController.stopPreview(requireContext())
                    result.success(null)
                }
                "silenceIncomingRing" -> {
                    IncomingRingController.silenceCurrentRing(requireContext())
                    result.success(null)
                }
                "dialKeyFeedback" -> {
                    val digit = call.argument<String>("digit").orEmpty()
                    DialpadFeedbackHelper.onDialKeyPress(requireContext(), digit)
                    result.success(null)
                }
                "hapticFeedback" -> {
                    val kind = call.argument<String>("kind").orEmpty()
                    DialpadFeedbackHelper.performHaptic(requireContext(), kind)
                    result.success(null)
                }
                "previewHapticStrength" -> {
                    val strength = call.argument<String>("strength").orEmpty()
                    DialpadFeedbackHelper.previewHapticStrength(requireContext(), strength)
                    result.success(null)
                }
                "previewVibrationPattern" -> {
                    val pattern = call.argument<String>("pattern").orEmpty()
                    DialpadFeedbackHelper.previewVibrationPattern(requireContext(), pattern)
                    result.success(null)
                }
                else -> result.notImplemented()
            }
        } catch (error: SipCapacityExceededException) {
            Log.w("PhoneCoreBridge", "${call.method} capacity rejected: ${error.message}")
            result.error("SIP_CAPACITY_EXCEEDED", error.message ?: "capacity limit exceeded", null)
        } catch (error: Exception) {
            Log.e("PhoneCoreBridge", "${call.method} failed: ${error.message}")
            result.error("PJSIP_ERROR", error.message ?: "native core error", null)
        }
    }

    override fun onListen(arguments: Any?, events: EventChannel.EventSink?) {
        eventSink = events
        replayState()
    }

    override fun onCancel(arguments: Any?) {
        RecordingPlaybackHelper.stop(notify = false)
        RecordingPlaybackHelper.setEventSink(null)
        eventSink = null
        if (PhoneRuntime.bridge === this) PhoneRuntime.bridge = null
    }

    internal fun emitFromService(event: Map<String, Any?>) {
        try {
            eventSink?.success(event)
        } catch (error: Exception) {
            Log.e("PhoneCoreBridge", "event delivery failed", error)
        }
    }

    internal val hasListener: Boolean
        get() = eventSink != null

    internal fun notifyOpenUpdateSheet() {
        Handler(Looper.getMainLooper()).post {
            runCatching { methods.invokeMethod("openUpdateSheet", null) }
                .onFailure { Log.w("PhoneCoreBridge", "notifyOpenUpdateSheet failed: ${it.message}") }
        }
    }

    private fun replayState() {
        PhoneRuntime.lastAccounts?.let { emitFromService(it) }
        PhoneRuntime.lastRegistration?.let { emitFromService(it) }
        PhoneRuntime.lastCall?.let { emitFromService(it) }
        PhoneRuntime.lastAudioRoute?.let { emitFromService(it) }
        PhoneRuntime.lastAudioRoutes?.let { emitFromService(it) }
            ?: PhoneRuntime.context?.let { ctx ->
                emitFromService(mapOf("type" to "audioRoutes", "routes" to AudioRouteHelper.listAvailableRoutes(ctx)))
            }
    }

    private fun ensureCore(): local.simhub.phone.sip.NativeSipCore {
        val existing = PhoneRuntime.core
        if (existing != null) return existing
        val created = local.simhub.phone.sip.SipCoreFactory.create(PhoneRuntime::onCoreEvent)
        PhoneRuntime.core = created
        return created
    }

    private fun requireCore(): local.simhub.phone.sip.NativeSipCore =
        PhoneRuntime.core ?: throw IllegalStateException("SIP core is not initialized")

    private fun requireContext(): Context =
        PhoneRuntime.context ?: throw IllegalStateException("application context is not set")

    private fun historyPrefs() =
        requireContext().getSharedPreferences("simhub_phone", Context.MODE_PRIVATE)
}
