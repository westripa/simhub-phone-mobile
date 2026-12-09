package local.simhub.phone.push

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import local.simhub.phone.PhoneCallService
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Executors

/**
 * Provider-neutral Android push wakeup coordinator.
 *
 * Bridges any incoming push SDK (FCM, UniPush, JPush, vivo/HMS/MiPush/OPPO/Honor)
 * into [PhoneCallService] so a sleeping or cold-started device immediately acquires
 * a short wake lock, re-establishes SIP/TLS registration, and triggers server-side
 * Park-and-Ring INVITE delivery.
 */
object PushWakeupCoordinator {
    private const val TAG = "PushWakeup"
    private const val PREFS_NAME = "simhub_push"
    private const val KEY_DEVICE_ID = "device_id"
    private const val KEY_CHANNELS = "registered_channels"
    private const val WAKEUP_DEDUP_WINDOW_MS = 60_000L
    private const val WAKE_LOCK_TIMEOUT_MS = 15_000L
    private const val HTTP_TIMEOUT_MS = 5_000

    private val allowedWakeupTypes = setOf("incoming_call", "ai_transfer")
    private val allowedChannels = setOf(
        "fcm",
        "unipush",
        "jpush",
        "vivo",
        "huawei",
        "xiaomi",
        "oppo",
        "honor",
        "webhook",
    )

    private val dedupLock = Any()
    private val seenCallIds = LinkedHashMap<String, Long>()
    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    fun deviceId(context: Context): String {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val existing = prefs.getString(KEY_DEVICE_ID, null)?.trim()
        if (!existing.isNullOrEmpty()) return existing
        val created = "and-${UUID.randomUUID().toString().replace("-", "").take(20)}"
        prefs.edit().putString(KEY_DEVICE_ID, created).apply()
        return created
    }

    fun vendorTag(): String =
        Build.MANUFACTURER.orEmpty()
            .trim()
            .lowercase()
            .replace(Regex("[^a-z0-9._-]"), "")
            .take(32)
            .ifBlank { "android" }

    /**
     * Handles an incoming wakeup payload from any push channel (FCM or domestic vendor SDK).
     * Returns true if a wakeup was accepted and forwarded to [PhoneCallService].
     */
    fun handleIncomingWakeup(context: Context, payload: Map<String, String>): Boolean {
        val appContext = context.applicationContext
        val type = payload["type"]?.trim()?.lowercase().orEmpty().ifBlank { "incoming_call" }
        if (type !in allowedWakeupTypes) {
            Log.d(TAG, "ignoring non-wakeup push type=$type")
            return false
        }
        val callId = payload["call_id"]?.trim().orEmpty()
        val extension = payload["extension"]?.trim().orEmpty()
        if (callId.isEmpty() || callId.length > 256 || extension.isEmpty() || extension.length > 64) {
            Log.w(TAG, "rejected malformed push wakeup payload")
            return false
        }
        val expiresAtRaw = payload["expires_at"]?.trim().orEmpty()
        if (expiresAtRaw.isNotEmpty()) {
            val expired = runCatching {
                Instant.parse(expiresAtRaw).isBefore(Instant.now().minusSeconds(5))
            }.getOrDefault(false)
            if (expired) {
                Log.i(TAG, "ignoring expired push wakeup call_id=${mask(callId)}")
                return false
            }
        }
        if (!recordIfNew(callId)) {
            Log.i(TAG, "deduplicated multi-channel push wakeup call_id=${mask(callId)}")
            return false
        }
        acquireWakeupLock(appContext)
        Log.i(TAG, "accepted push wakeup type=$type call_id=${mask(callId)} ext=${mask(extension)}")
        PhoneCallService.wakeupForIncomingCall(appContext, callId = callId, extension = extension)
        return true
    }

    fun registerDeviceToken(
        context: Context,
        gatewayBaseUrl: String,
        bearerToken: String,
        channel: String,
        token: String,
        extension: String = "",
        onComplete: (Boolean, String?) -> Unit,
    ) {
        val appContext = context.applicationContext
        val cleanBase = gatewayBaseUrl.trim().trimEnd('/')
        val cleanBearer = bearerToken.trim()
        val cleanChannel = channel.trim().lowercase().ifBlank { "fcm" }
        val cleanToken = token.trim()
        val cleanExt = extension.trim()
        if (cleanBase.isEmpty() || cleanBearer.isEmpty() || cleanChannel !in allowedChannels || cleanToken.length < 16) {
            postResult(onComplete, false, "invalid push registration parameters")
            return
        }
        val devId = deviceId(appContext)
        val vendor = vendorTag()

        executor.execute {
            val (ok, err) = postJson(
                urlStr = "$cleanBase/api/v1/push/devices",
                method = "POST",
                bearerToken = cleanBearer,
                body = JSONObject().apply {
                    put("platform", "android")
                    put("channel", cleanChannel)
                    put("token", cleanToken)
                    if (cleanExt.isNotEmpty()) put("extension", cleanExt)
                    put("device_id", devId)
                    put("vendor", vendor)
                }.toString(),
            )
            if (ok) {
                saveChannelRegistration(appContext, cleanChannel, cleanExt)
                Log.i(TAG, "registered push channel=$cleanChannel vendor=$vendor")
            } else {
                Log.w(TAG, "failed registering push channel=$cleanChannel: $err")
            }
            postResult(onComplete, ok, err)
        }
    }

    fun unregisterDeviceToken(
        context: Context,
        gatewayBaseUrl: String,
        bearerToken: String,
        channel: String,
        token: String,
        onComplete: (Boolean, String?) -> Unit,
    ) {
        val appContext = context.applicationContext
        val cleanBase = gatewayBaseUrl.trim().trimEnd('/')
        val cleanBearer = bearerToken.trim()
        val cleanChannel = channel.trim().lowercase()
        val cleanToken = token.trim()
        if (cleanBase.isEmpty() || cleanBearer.isEmpty() || cleanToken.length < 16) {
            postResult(onComplete, false, "invalid push unregistration parameters")
            return
        }
        executor.execute {
            val (ok, err) = postJson(
                urlStr = "$cleanBase/api/v1/push/devices",
                method = "DELETE",
                bearerToken = cleanBearer,
                body = JSONObject().put("token", cleanToken).toString(),
                acceptNotFound = true,
            )
            if (ok && cleanChannel.isNotEmpty()) {
                removeChannelRegistration(appContext, cleanChannel)
            }
            postResult(onComplete, ok, err)
        }
    }

    /**
     * Returns redacted registration metadata for diagnostics/UI (never includes raw push tokens).
     */
    fun statusSnapshot(context: Context): Map<String, Any> {
        val appContext = context.applicationContext
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val arr = runCatching {
            JSONArray(prefs.getString(KEY_CHANNELS, "[]") ?: "[]")
        }.getOrElse { JSONArray() }
        val channels = mutableListOf<Map<String, Any>>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            channels.add(
                mapOf(
                    "channel" to obj.optString("channel"),
                    "extension" to obj.optString("extension"),
                    "updated_at" to obj.optString("updated_at"),
                ),
            )
        }
        return mapOf(
            "device_id" to deviceId(appContext),
            "vendor" to vendorTag(),
            "channels" to channels,
        )
    }

    private fun recordIfNew(callId: String): Boolean {
        val now = SystemClock.elapsedRealtime()
        synchronized(dedupLock) {
            val iter = seenCallIds.entries.iterator()
            while (iter.hasNext()) {
                if ((now - iter.next().value) > WAKEUP_DEDUP_WINDOW_MS) {
                    iter.remove()
                }
            }
            if (seenCallIds.containsKey(callId)) return false
            seenCallIds[callId] = now
            return true
        }
    }

    private fun acquireWakeupLock(context: Context) {
        runCatching {
            val power = context.getSystemService(PowerManager::class.java) ?: return
            power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SimHubPhone:push_wakeup").apply {
                setReferenceCounted(false)
                acquire(WAKE_LOCK_TIMEOUT_MS)
            }
        }.onFailure { err ->
            Log.w(TAG, "push wakeup wakelock failed: ${err.message}")
        }
    }

    private fun postJson(
        urlStr: String,
        method: String,
        bearerToken: String,
        body: String,
        acceptNotFound: Boolean = false,
    ): Pair<Boolean, String?> {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = HTTP_TIMEOUT_MS
                readTimeout = HTTP_TIMEOUT_MS
                instanceFollowRedirects = false
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Authorization", "Bearer $bearerToken")
            }
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(body) }
            val code = conn.responseCode
            val ok = (code in 200..299) || (acceptNotFound && code == 404)
            if (ok) true to null else false to "HTTP $code"
        } catch (err: Exception) {
            false to (err.message ?: "network error")
        } finally {
            conn?.disconnect()
        }
    }

    private fun saveChannelRegistration(context: Context, channel: String, extension: String) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val existing = runCatching {
            JSONArray(prefs.getString(KEY_CHANNELS, "[]") ?: "[]")
        }.getOrElse { JSONArray() }
        val updated = JSONArray()
        for (i in 0 until existing.length()) {
            val obj = existing.optJSONObject(i) ?: continue
            if (obj.optString("channel") != channel) {
                updated.put(obj)
            }
        }
        updated.put(
            JSONObject().apply {
                put("channel", channel)
                put("extension", extension)
                put("updated_at", Instant.now().toString())
            },
        )
        prefs.edit().putString(KEY_CHANNELS, updated.toString()).apply()
    }

    private fun removeChannelRegistration(context: Context, channel: String) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val existing = runCatching {
            JSONArray(prefs.getString(KEY_CHANNELS, "[]") ?: "[]")
        }.getOrElse { JSONArray() }
        val updated = JSONArray()
        for (i in 0 until existing.length()) {
            val obj = existing.optJSONObject(i) ?: continue
            if (obj.optString("channel") != channel) {
                updated.put(obj)
            }
        }
        prefs.edit().putString(KEY_CHANNELS, updated.toString()).apply()
    }

    private fun postResult(cb: (Boolean, String?) -> Unit, ok: Boolean, err: String?) {
        mainHandler.post { cb(ok, err) }
    }

    private fun mask(value: String): String {
        if (value.length <= 5) return "***"
        return "${value.take(3)}***${value.takeLast(2)}"
    }
}
