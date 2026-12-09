package local.simhub.phone.update

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.content.FileProvider
import local.simhub.phone.MainActivity
import local.simhub.phone.PhoneRuntime
import local.simhub.phone.R
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Handles signed in-app APK update verification/installation, update
 * notification reminders, and throttled background manifest checks when the
 * Flutter UI is detached.
 */
object AppUpdateHelper {
    private const val TAG = "AppUpdateHelper"
    const val CHANNEL_UPDATES = "app_updates"
    const val NOTIFICATION_UPDATE = 1003
    const val EXTRA_OPEN_UPDATE_SHEET = "open_update_sheet"

    private const val DEFAULT_MANIFEST_URL =
        "https://github.com/westripa/simhub-phone-mobile/releases/latest/download/latest.json"
    private const val PREFS_NAME = "simhub_phone_updates"
    private const val KEY_LAST_CHECKED_MS = "last_checked_ms"
    private const val KEY_LAST_ATTEMPT_MS = "last_attempt_ms"
    private const val KEY_NOTIFIED_RELEASE = "notified_release"
    private const val CHECK_INTERVAL_MS = 6L * 60L * 60L * 1000L
    private const val RETRY_BACKOFF_MS = 30L * 60L * 1000L
    private const val MAX_MANIFEST_BYTES = 64 * 1024

    private val bgChecking = AtomicBoolean(false)

    fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        val existing = nm.getNotificationChannel(CHANNEL_UPDATES)
        if (existing != null) return
        val channel = NotificationChannel(
            CHANNEL_UPDATES,
            "应用更新",
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = "发现新版本安装包时提醒升级"
        }
        nm.createNotificationChannel(channel)
    }

    fun getAppVersion(context: Context): Map<String, Any> {
        val pkg = context.packageManager.getPackageInfo(context.packageName, 0)
        val versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            pkg.longVersionCode.toInt()
        } else {
            @Suppress("DEPRECATION")
            pkg.versionCode
        }
        return mapOf(
            "version_name" to (pkg.versionName ?: "0.2.1"),
            "version_code" to versionCode,
            "abis" to Build.SUPPORTED_ABIS.toList(),
        )
    }

    fun getUpdateCacheDir(context: Context): String {
        val dir = File(context.cacheDir, "updates")
        if (!dir.exists()) dir.mkdirs()
        return dir.absolutePath
    }

    fun installApk(context: Context, filePath: String, expectedSha256: String): String {
        val cacheRoot = File(context.cacheDir, "updates").canonicalFile
        if (!cacheRoot.exists()) cacheRoot.mkdirs()
        val file = File(filePath.trim()).canonicalFile
        val rootPrefix = cacheRoot.path + File.separator
        if (!file.path.startsWith(rootPrefix) || !file.isFile) {
            throw IllegalArgumentException("无效的安装包文件路径")
        }
        val expected = expectedSha256.trim().lowercase()
        if (expected.isNotEmpty()) {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    digest.update(buf, 0, n)
                }
            }
            val actual = digest.digest().joinToString("") { "%02x".format(it) }
            if (actual != expected) {
                runCatching { file.delete() }
                throw IllegalStateException("安装包 SHA-256 校验失败，已删除损坏文件")
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !context.packageManager.canRequestPackageInstalls()
        ) {
            val permIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}"),
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(permIntent)
            return "permission_required"
        }
        val contentUri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(contentUri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(installIntent)
        cancelUpdateNotification(context, clearNotified = false)
        return "launched"
    }

    fun recordCheckCompleted(context: Context) {
        val now = System.currentTimeMillis()
        prefs(context).edit()
            .putLong(KEY_LAST_CHECKED_MS, now)
            .putLong(KEY_LAST_ATTEMPT_MS, now)
            .apply()
    }

    fun showUpdateNotification(
        context: Context,
        version: String,
        tag: String,
        buildNumber: Int?,
        notes: String,
    ): Boolean {
        val cleanVersion = version.trim().ifEmpty {
            tag.trim().removePrefix("v").removePrefix("V")
        }
        if (cleanVersion.isEmpty()) return false

        val releaseKey = "$cleanVersion+${buildNumber ?: 0}"
        val store = prefs(context)
        if (store.getString(KEY_NOTIFIED_RELEASE, null) == releaseKey) {
            return false
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }

        ensureChannel(context)
        val nm = context.getSystemService(NotificationManager::class.java) ?: return false

        val launchIntent = Intent(context, MainActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP,
            )
            putExtra(EXTRA_OPEN_UPDATE_SHEET, true)
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            NOTIFICATION_UPDATE,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val (contentText, expandedText) = formatNotificationSummary(notes)

        val iconRes = context.applicationInfo.icon.takeIf { it != 0 }
            ?: android.R.drawable.stat_sys_download_done

        @Suppress("DEPRECATION")
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(context, CHANNEL_UPDATES)
        } else {
            Notification.Builder(context)
        }
        builder
            .setSmallIcon(iconRes)
            .setContentTitle("发现 SimHub Phone 新版本 v$cleanVersion")
            .setContentText(contentText)
            .setStyle(Notification.BigTextStyle().bigText(expandedText))
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_RECOMMENDATION)
            .setContentIntent(pendingIntent)

        val posted = runCatching {
            nm.notify(NOTIFICATION_UPDATE, builder.build())
        }.onFailure { err ->
            Log.w(TAG, "notify update failed: ${err.message}")
        }.isSuccess

        if (posted) {
            store.edit().putString(KEY_NOTIFIED_RELEASE, releaseKey).apply()
        }
        return posted
    }

    fun cancelUpdateNotification(context: Context, clearNotified: Boolean = false) {
        runCatching {
            val nm = context.getSystemService(NotificationManager::class.java)
            nm?.cancel(NOTIFICATION_UPDATE)
        }
        if (clearNotified) {
            prefs(context).edit().remove(KEY_NOTIFIED_RELEASE).apply()
        }
    }

    fun maybeCheckInBackground(context: Context) {
        val appContext = context.applicationContext
        if (PhoneRuntime.hasLiveCall() || PhoneRuntime.bridge?.hasListener == true) {
            return
        }
        val now = System.currentTimeMillis()
        val store = prefs(appContext)
        val lastChecked = store.getLong(KEY_LAST_CHECKED_MS, 0L)
        val lastAttempt = store.getLong(KEY_LAST_ATTEMPT_MS, 0L)
        if (now - lastChecked < CHECK_INTERVAL_MS || now - lastAttempt < RETRY_BACKOFF_MS) {
            return
        }
        if (!bgChecking.compareAndSet(false, true)) return

        val thread = Thread(
            {
                try {
                    store.edit().putLong(KEY_LAST_ATTEMPT_MS, System.currentTimeMillis()).apply()
                    val remote = manifestCandidates(appContext).firstNotNullOfOrNull { url ->
                        runCatching { fetchLatestManifest(url) }.getOrNull()
                    } ?: return@Thread
                    store.edit().putLong(KEY_LAST_CHECKED_MS, System.currentTimeMillis()).apply()

                    val versionInfo = getAppVersion(appContext)
                    val localVersion = versionInfo["version_name"]?.toString().orEmpty()
                    val localCode = (versionInfo["version_code"] as? Number)?.toInt() ?: 0

                    val versionCmp = compareSemver(remote.version, localVersion)
                    val isNewer = versionCmp > 0 ||
                        (versionCmp == 0 && remote.buildNumber != null && remote.buildNumber > localCode)

                    if (isNewer) {
                        showUpdateNotification(
                            context = appContext,
                            version = remote.version,
                            tag = remote.tag,
                            buildNumber = remote.buildNumber,
                            notes = remote.notes,
                        )
                    } else {
                        cancelUpdateNotification(appContext, clearNotified = true)
                    }
                } catch (err: Exception) {
                    Log.d(TAG, "background update check skipped: ${err.message}")
                } finally {
                    bgChecking.set(false)
                }
            },
            "simhub-bg-update-check",
        )
        thread.isDaemon = true
        thread.start()
    }

    private data class ManifestRelease(
        val version: String,
        val tag: String,
        val buildNumber: Int?,
        val notes: String,
    )

    private fun manifestCandidates(context: Context): List<String> {
        val out = mutableListOf<String>()
        val configured = runCatching {
            context.getString(R.string.simhub_update_manifest_url).trim()
        }.getOrDefault("")
        if (configured.startsWith("https://", ignoreCase = true)) {
            out.add(configured)
        }
        if (!out.contains(DEFAULT_MANIFEST_URL)) {
            out.add(DEFAULT_MANIFEST_URL)
        }
        return out
    }

    private fun fetchLatestManifest(rawUrl: String): ManifestRelease? {
        val url = URL(rawUrl)
        if (!url.protocol.equals("https", ignoreCase = true)) {
            return null
        }
        val conn = (url.openConnection() as? HttpURLConnection) ?: return null
        try {
            conn.instanceFollowRedirects = true
            conn.connectTimeout = 10_000
            conn.readTimeout = 10_000
            conn.setRequestProperty("Accept", "application/json")
            conn.setRequestProperty("User-Agent", "SimHub-Phone-Updater")
            val code = conn.responseCode
            if (code !in 200..299) {
                return null
            }
            val body = conn.inputStream.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(4096)
                var total = 0
                while (total < MAX_MANIFEST_BYTES) {
                    val read = input.read(buf, 0, minOf(buf.size, MAX_MANIFEST_BYTES - total))
                    if (read <= 0) break
                    out.write(buf, 0, read)
                    total += read
                }
                out.toString(Charsets.UTF_8.name())
            }
            val obj = JSONObject(body)
            val version = obj.optString("version", "").trim()
            val apkUrl = obj.optString("apk_url", "").trim()
            if (version.isEmpty() || apkUrl.isEmpty()) return null
            val tag = obj.optString("tag", "v$version").trim()
            val buildNumber = if (obj.has("build_number") && !obj.isNull("build_number")) {
                obj.optInt("build_number", -1).takeIf { it >= 0 }
            } else {
                null
            }
            val notes = obj.optString("notes", "").trim()
            return ManifestRelease(
                version = version,
                tag = tag,
                buildNumber = buildNumber,
                notes = notes,
            )
        } finally {
            conn.disconnect()
        }
    }

    private fun parseSemverParts(raw: String): List<Int> {
        val cleaned = raw.trim()
            .removePrefix("v")
            .removePrefix("V")
            .substringBefore('+')
            .substringBefore('-')
        if (cleaned.isEmpty()) return listOf(0, 0, 0)
        return cleaned.split('.').map { it.trim().toIntOrNull() ?: 0 }
    }

    private fun compareSemver(a: String, b: String): Int {
        val pa = parseSemverParts(a)
        val pb = parseSemverParts(b)
        val len = maxOf(pa.size, pb.size)
        for (i in 0 until len) {
            val va = if (i < pa.size) pa[i] else 0
            val vb = if (i < pb.size) pb[i] else 0
            if (va != vb) return va.compareTo(vb)
        }
        return 0
    }

    private fun formatNotificationSummary(notes: String): Pair<String, String> {
        val fallback = "点击查看更新内容并一键升级"
        val items = mutableListOf<String>()
        val headings = mutableListOf<String>()
        for (rawLine in notes.replace("\r\n", "\n").lineSequence()) {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty()) continue
            val isHeading = trimmed.startsWith("#")
            val stripped = stripInlineMarkdown(
                trimmed
                    .replace(Regex("^#{1,6}\\s+"), "")
                    .replace(Regex("^[-*•]\\s+"), "")
                    .replace(Regex("^>\\s?"), ""),
            )
            if (stripped.isEmpty()) continue
            if (isHeading) {
                headings.add(stripped)
            } else {
                items.add(stripped)
            }
        }
        if (items.isEmpty()) {
            val single = headings.firstOrNull()?.take(120) ?: fallback
            return single to single
        }
        val shortLine = items.first().take(100)
        val expanded = items.take(4).joinToString("\n") { "• $it" }.take(400)
        return shortLine to expanded
    }

    private fun stripInlineMarkdown(text: String): String =
        text
            .replace(Regex("""\[([^\]\n]+)\]\([^)\s]+\)"""), "$1")
            .replace(Regex("""\*\*([^*\n]+)\*\*"""), "$1")
            .replace(Regex("""__([^_\n]+)__"""), "$1")
            .replace(Regex("""`([^`\n]+)`"""), "$1")
            .replace(Regex("""\*([^*\n]+)\*"""), "$1")
            .trim()

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
