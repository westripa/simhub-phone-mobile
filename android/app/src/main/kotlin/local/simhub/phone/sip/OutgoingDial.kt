package local.simhub.phone.sip

import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import io.flutter.plugin.common.MethodChannel
import local.simhub.phone.BuildConfig
import local.simhub.phone.PhoneCallService
import local.simhub.phone.PhoneRuntime
import java.time.Instant
import java.util.UUID

internal class DialFailure(val code: String, val nativeStatus: Int? = null) : Exception(code)

/** One Android placement at a time. Both platform channels and Telecom run on main. */
internal class OutgoingDial(
    val number: String,
    private val accountKey: String?,
    attemptId: String?,
    private val reply: MethodChannel.Result,
) {
    val id = attemptId?.takeIf { it.matches(Regex("[a-f0-9]{16}")) }
        ?: UUID.randomUUID().toString().replace("-", "").take(16)
    private val start = SystemClock.elapsedRealtime()
    private val startedAt = Instant.now().toString()
    private val timeout = Runnable { take(id)?.fail("TELECOM_TIMEOUT") }

    companion object {
        private const val TELECOM_WAIT_MS = 10_000L
        private val handler = Handler(Looper.getMainLooper())
        private var pending: OutgoingDial? = null

        fun take(id: String?): OutgoingDial? {
            val request = pending ?: return null
            if (id != request.id) return null
            pending = null
            handler.removeCallbacks(request.timeout)
            if (SystemClock.elapsedRealtime() - request.start >= TELECOM_WAIT_MS) {
                request.fail("TELECOM_TIMEOUT")
                return null
            }
            return request
        }

        fun reject(id: String?) {
            take(id ?: pending?.id)?.fail("TELECOM_REJECTED")
        }
    }

    fun begin(context: Context): Boolean {
        val error = when {
            number.isBlank() -> "INVALID_DESTINATION"
            pending != null || PhoneRuntime.hasLiveCall() -> "CALL_BUSY"
            PhoneRuntime.core == null -> "CORE_UNAVAILABLE"
            context.getSystemService(ConnectivityManager::class.java)?.activeNetwork == null -> "NETWORK_OFFLINE"
            else -> null
        }
        if (error != null) {
            fail(error)
            return false
        }
        pending = this
        handler.postDelayed(timeout, TELECOM_WAIT_MS)
        return true
    }

    fun dial(): Boolean {
        try {
            local.simhub.phone.mobile.DeviceAccess.blocked(accountKey)?.let { throw DialFailure(it) }
            val core = PhoneRuntime.core ?: throw DialFailure("CORE_UNAVAILABLE")
            core.dial(number, accountKey)
        } catch (error: Exception) {
            val code = (error as? DialFailure)?.code
                ?: if (BuildConfig.SIP_ENGINE == "pjsip") "PJSIP_ERROR" else "BARESIP_ERROR"
            // PJSUA2 can append the URI and other identifying data to the exception.
            // Extract only a numeric pj_status_t, never forward the raw text.
            val status = if (code == "PJSIP_ERROR") {
                Regex("""(?i)\bstatus[ :=]+(\d{5,6})\b""").find(error.message.orEmpty())?.groupValues?.get(1)?.toInt()
            } else (error as? DialFailure)?.nativeStatus
            fail(code, status)
            return false
        }
        log("accepted")
        reply.success(null)
        return true
    }

    fun fail(code: String, status: Int? = null) {
        log(if (status == null) code else "$code status=$status")
        // If the activity detached while Android was deciding, keep the failure locally.
        val diagnostic = if (code == "BARESIP_ERROR" && status != null) "Baresip $status" else code
        PhoneCallService.recordEndedCall(
            mapOf("id" to id, "peer" to number, "started_at" to startedAt, "direction" to "outgoing"),
            mapOf("dial_failure" to code, "diagnostic" to "$diagnostic · $id"),
        )
        reply.error(code, code, status)
    }

    private fun log(result: String) {
        Log.i("SimHubDial", "attempt=$id engine=${BuildConfig.SIP_ENGINE} version=${BuildConfig.VERSION_NAME} " +
            "sdk=${Build.VERSION.SDK_INT} result=$result elapsed_ms=${SystemClock.elapsedRealtime() - start}")
    }
}
