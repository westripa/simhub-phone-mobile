package local.simhub.phone.sip

/**
 * Callback interface invoked from the baresip native re_main event loop thread.
 */
internal interface BaresipEventSink {
    fun onUaEvent(eventType: String, uaPtr: Long, text: String)

    /**
     * Synchronously evaluates an incoming INVITE before baresip creates the call.
     * Return `0` to accept via `ua_accept`, or a SIP 4xx-6xx code (e.g. `486`) to reject immediately.
     */
    fun onIncomingInvite(
        uaPtr: Long,
        sipCallId: String,
        remoteUri: String,
        headers: String,
    ): Int

    /**
     * Receives SIP `Reason:` header lines observed on inbound responses, CANCEL, or BYE
     * messages for the given SIP Call-ID so rich failure / completed-elsewhere semantics
     * match [local.simhub.phone.PjsipCore].
     */
    fun onCallReasonHeaders(sipCallId: String, reasonsText: String)

    fun onCallEvent(
        eventType: String,
        uaPtr: Long,
        callPtr: Long,
        sipCallId: String,
        peerUri: String,
        scode: Int,
        text: String,
    )

    /**
     * Notified when Android AAudio opens/reopens its capture stream so Kotlin can
     * explicitly attach hardware AcousticEchoCanceler / NoiseSuppressor / AGC.
     */
    fun onAudioRecorderSessionId(sessionId: Int)

    fun onOptionsResult(uaPtr: Long, err: Int, scode: Int)
}

/**
 * Thin JNI bridge to `libsimhub_baresip.so` (BSD-3-Clause libre + baresip + libopus + Apache-2.0 OpenSSL).
 */
internal object BaresipNative {
    @Volatile
    private var libraryLoaded = false

    fun ensureLoaded() {
        if (libraryLoaded) return
        synchronized(this) {
            if (!libraryLoaded) {
                System.loadLibrary("simhub_baresip")
                libraryLoaded = true
            }
        }
    }

    fun setNoiseSuppressionIfLoaded(enabled: Boolean) {
        if (!libraryLoaded) return
        runCatching { nativeSetNoiseSuppression(enabled) }
    }

    external fun nativeStart(configText: String, callback: BaresipEventSink): Int
    external fun nativeStop()
    external fun nativeSetDnsServers(servers: Array<String>): Int
    external fun nativeSetLocalAddresses(ifnames: Array<String>, addrs: Array<String>): Int

    external fun nativeUaAlloc(aor: String): Long
    external fun nativeUaRegister(uaPtr: Long): Int
    external fun nativeUaUnregister(uaPtr: Long)
    external fun nativeUaDestroy(uaPtr: Long)
    external fun nativeUaSendOptions(uaPtr: Long, targetUri: String): Int
    external fun nativeResetTransports(reRegister: Boolean, reinvite: Boolean): Int

    external fun nativeDialWithCaller(
        uaPtr: Long, targetUri: String, caller: String, result: LongArray,
    ): Int
    external fun nativeAnswer(uaPtr: Long, callPtr: Long): Int
    external fun nativeHangup(uaPtr: Long, callPtr: Long, code: Int, reason: String)
    external fun nativeSetMute(callPtr: Long, muted: Boolean): Int
    external fun nativeSetHold(callPtr: Long, hold: Boolean): Int
    external fun nativeSendDtmf(callPtr: Long, digit: Char): Int
    external fun nativeSetNoiseSuppression(enabled: Boolean)
    external fun nativeStartRecording(): Int
    external fun nativeStopRecording()
    external fun nativeDrainRecordingStereo(
        outStereo: ShortArray,
        targetSampleRate: Int,
        flush: Boolean,
    ): Int
}
