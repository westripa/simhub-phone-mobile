package local.simhub.phone.mobile

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import io.flutter.plugin.common.MethodCall
import local.simhub.phone.BuildConfig
import local.simhub.phone.PhoneRuntime
import local.simhub.phone.StoredSipAccount
import org.json.JSONArray
import org.json.JSONObject
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.Executors
import javax.net.ssl.HttpsURLConnection

/** One sync per provisioned SIP device, not per phone number. Mutations run on main. */
internal object DeviceAccess {
    private const val REFRESH_MS = 300_000L
    private val main = Handler(Looper.getMainLooper())
    private val workers = Executors.newFixedThreadPool(4)
    private val watchers = Executors.newFixedThreadPool(8)
    private var visible = false
    private var sessions = emptyMap<Pair<String, String>, Session>()
    private var byAccount = emptyMap<String, Pair<Session, String>>()
    @Volatile private var states = emptyMap<String, String>()

    fun access(account: StoredSipAccount): String? = states[account.accountKey]
    fun blocked(key: String?) = states[key]?.takeUnless { it == "READY" }

    fun configure(accounts: List<StoredSipAccount>) {
        val next = mutableMapOf<Pair<String, String>, Session>()
        val keys = mutableMapOf<String, Pair<Session, String>>()
        for (acc in accounts) {
            if (!acc.enabled || !acc.multiplex || acc.syncToken.isBlank() ||
                acc.syncKey.isBlank() || !acc.syncOrigin.startsWith("https://")) continue
            val key = acc.syncOrigin to acc.syncToken
            val session = next.getOrPut(key) { sessions[key] ?: Session(key.first, key.second) }
            keys[acc.accountKey] = session to acc.syncKey
        }
        for ((key, value) in sessions) if (key !in next) value.stop()
        sessions = next
        byAccount = keys
        publish(false)
        sessions.values.forEach { it.start() }
    }

    fun foreground(active: Boolean) {
        visible = active
        if (active) refresh()
    }

    fun refresh() = sessions.values.forEach { it.schedule(0) }

    private fun publish(notify: Boolean = true) {
        val next = byAccount.mapValues { (_, item) -> item.first.state(item.second) }
        if (next == states) return
        states = next
        if (notify) PhoneRuntime.core?.accountsPayload()?.let {
            PhoneRuntime.onCoreEvent(mapOf("type" to "accounts", "accounts" to it))
        }
    }

    private val codes = setOf(
        "TELECOM_REJECTED", "TELECOM_TIMEOUT", "DIAL_TIMEOUT", "NO_ACCOUNT",
        "CALL_BUSY", "CORE_UNAVAILABLE", "INVALID_DESTINATION", "NETWORK_OFFLINE",
        "BARESIP_ERROR", "ACCOUNT_DISABLED", "OUTBOUND_NOT_ALLOWED", "OUTBOUND_NUMBER_NOT_BOUND",
        "BINDING_EXPIRED", "LINE_SUSPENDED", "LINE_OFFLINE", "LINE_BUSY", "ENGINE_UNAUTHORIZED",
        "MISSING_GATEWAY_ACCOUNT", "FORBIDDEN", "OUTBOUND_NOT_BOUND", "OUTBOUND_NUMBER_REQUIRED",
        "DESTINATION_FORBIDDEN", "SYNC_UNAVAILABLE", "SYNC_PENDING", "SYNC_REVOKED",
    )

    fun report(call: MethodCall) {
        val (session, tag) = byAccount[call.argument<String>("account_key")] ?: return
        val attempt = call.argument<String>("attempt") ?: return
        if (!attempt.matches(Regex("[a-f0-9]{16}"))) return
        val status = call.argument<Int>("status") ?: 0
        val reason = call.argument<String>("reason")?.takeIf { it in codes }
            ?: if (status in 300..699) "SIP_$status" else "NO_STATUS"
        if (reason in setOf("OUTBOUND_NUMBER_NOT_BOUND", "OUTBOUND_NOT_ALLOWED",
                "LINE_SUSPENDED", "BINDING_EXPIRED", "ACCOUNT_DISABLED")) {
            session.deny(tag, reason)
        }
        session.enqueue(JSONObject()
            .put("attempt", attempt).put("code", reason)
            .put("elapsed_ms", (call.argument<Number>("elapsed")?.toLong() ?: 0).coerceIn(0, 3600000))
            .put("occurred_at", System.currentTimeMillis() / 1000)
            .put("engine", BuildConfig.SIP_ENGINE).put("version", BuildConfig.VERSION_NAME)
            .put("sdk", Build.VERSION.SDK_INT))
    }

    private class Session(private val origin: String, private val token: String) {
        private val queueKey = MessageDigest.getInstance("SHA-256").digest(token.toByteArray())
            .take(16).joinToString("") { "%02x".format(it) }
        private val prefs = PhoneRuntime.context!!.applicationContext
            .getSharedPreferences("mobile_dial_reports", Context.MODE_PRIVATE)
        private val queue = mutableListOf<JSONObject>()
        private var revision = ""
        private var cursor = 0L
        private var checked = 0L
        private var invalid: String? = "SYNC_PENDING"
        private val lines = mutableMapOf<String, String>()
        private var running = false
        private var stopped = false
        private var watching = false
        private var generation = 0
        private val tick = Runnable { request(false) }
        private val listen = Runnable { request(true) }

        init {
            val saved = runCatching { JSONArray(prefs.getString(queueKey, "[]")) }.getOrDefault(JSONArray())
            for (i in 0 until saved.length()) saved.optJSONObject(i)?.let { queue.add(it) }
        }

        fun state(tag: String): String {
            val state = lines[tag] ?: "OUTBOUND_NUMBER_NOT_BOUND"
            if (invalid == "SYNC_UNAVAILABLE" && checked != 0L &&
                state in setOf("OUTBOUND_NUMBER_NOT_BOUND", "OUTBOUND_NOT_ALLOWED", "BINDING_EXPIRED")) return state
            return invalid ?: state
        }

        fun deny(tag: String, reason: String) {
            lines[tag] = reason
            revision = ""
            generation++
            publish()
        }

        fun enqueue(report: JSONObject) {
            queue.add(report)
            while (queue.size > 20) queue.removeAt(0)
            persist()
            schedule(0)
        }

        private fun persist() {
            prefs.edit().putString(queueKey, JSONArray(queue).toString()).apply()
        }

        fun start() {
            if (revision.isEmpty() && !running) schedule(0)
        }

        fun stop() {
            stopped = true
            main.removeCallbacks(tick)
            main.removeCallbacks(listen)
        }

        fun schedule(delay: Long) {
            main.removeCallbacks(tick)
            main.postDelayed(tick, delay)
        }

        private fun request(watch: Boolean) {
            if (stopped) return
            if (watch && (!visible || watching || running || revision.isEmpty() || invalid != null)) return
            if (!watch && running) {
                schedule(1000)
                return
            }
            if (watch) watching = true else running = true
            val seq = if (watch) generation else ++generation
            val now = System.currentTimeMillis() / 1000
            if (queue.removeAll { it.optLong("occurred_at") !in (now - 604700)..(now + 240) }) persist()
            val batch = if (watch) emptyList() else queue.toList()
            val payload = JSONObject().put("revision", revision).put("cursor", cursor)
                .put("watch", watch).put("reports", JSONArray(batch)).toString()
            (if (watch) watchers else workers).execute {
                val result = runCatching { exchange(payload, watch) }.getOrNull()
                main.post {
                    if (watch) watching = false else running = false
                    if (stopped) return@post
                    if (seq == generation) {
                        when {
                            result?.first == 400 && batch.isNotEmpty() -> {
                                // An invalid report (e.g. skewed device time) must not block authorization.
                                queue.removeAll(batch.toSet())
                                persist()
                                schedule(0)
                            }
                            result?.first == 401 -> {
                                invalid = "SYNC_REVOKED"
                                publish()
                                schedule(REFRESH_MS)
                            }
                            result?.second != null -> {
                                val snapshot = result.second!!
                                if (snapshot.full) lines.clear()
                                for ((key, value) in snapshot.lines) {
                                    if (value == "REMOVED") lines.remove(key) else lines[key] = value
                                }
                                revision = snapshot.revision
                                cursor = snapshot.cursor
                                invalid = null
                                checked = SystemClock.elapsedRealtime()
                                queue.removeAll(batch.toSet())
                                if (batch.isNotEmpty()) persist()
                                publish()
                                schedule(when {
                                    queue.isNotEmpty() -> 0L
                                    visible && lines.containsValue("LINE_BUSY") -> 30_000L
                                    else -> REFRESH_MS
                                })
                            }
                            !watch -> {
                                if (invalid != "SYNC_REVOKED" &&
                                    (checked == 0L || SystemClock.elapsedRealtime() - checked >= REFRESH_MS)) {
                                    invalid = "SYNC_UNAVAILABLE"
                                    publish()
                                }
                                schedule(30_000)
                            }
                        }
                    } else if (!watch) schedule(0)
                    main.removeCallbacks(listen)
                    if (visible) main.postDelayed(listen, if (result == null) 15_000 else 500)
                }
            }
        }

        private fun exchange(body: String, watch: Boolean): Pair<Int, Snapshot?> {
            val conn = URL("$origin/api/v1/mobile/sync").openConnection() as HttpsURLConnection
            try {
                conn.instanceFollowRedirects = false
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.connectTimeout = 6000
                conn.readTimeout = if (watch) 24000 else 8000
                conn.setRequestProperty("Authorization", "Bearer $token")
                conn.setRequestProperty("Content-Type", "application/json")
                conn.outputStream.use { it.write(body.toByteArray()) }
                val code = conn.responseCode
                if (code == 400 || code == 401 || (watch && code == 204)) return code to null
                check(code == 200)
                val raw = conn.inputStream.bufferedReader().use { it.readText() }
                val data = JSONObject(raw)
                val changes = data.getJSONObject("lines")
                val parsed = changes.keys().asSequence().associateWith { changes.getString(it) }
                val rev = data.getString("revision")
                require(rev.matches(Regex("[0-9a-f]{32}")))
                return code to Snapshot(rev, data.getLong("cursor"), data.getBoolean("full"), parsed)
            } finally {
                conn.disconnect()
            }
        }
    }

    private class Snapshot(val revision: String, val cursor: Long, val full: Boolean, val lines: Map<String, String>)
}
