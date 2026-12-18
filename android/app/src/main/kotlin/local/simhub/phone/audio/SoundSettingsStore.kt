package local.simhub.phone.audio

import android.content.Context
import android.media.AudioManager
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.OpenableColumns
import android.util.Log
import android.webkit.MimeTypeMap
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import kotlin.math.roundToInt

/**
 * Persists user ringtone, incoming vibration, and dialpad haptic/DTMF
 * preferences in SharedPreferences so [local.simhub.phone.PhoneCallService]
 * can read them even when the Flutter UI is closed or locked.
 */
data class SoundSettings(
    val ringtoneMode: String = MODE_SYSTEM_DEFAULT,
    val ringtoneUri: String = "",
    val ringtoneTitle: String = "",
    val customFilePath: String = "",
    val customFileName: String = "",
    val customDurationMs: Long = 0L,
    val ringtoneVolume: Int = 100,
    val ascendingRingtone: Boolean = false,
    val vibrateOnIncoming: Boolean = true,
    val vibrationPattern: String = PATTERN_STANDARD,
    val volumeKeySilencesRing: Boolean = true,
    val dialpadHapticEnabled: Boolean = true,
    val dialpadHapticStrength: String = STRENGTH_MEDIUM,
    val dialpadToneEnabled: Boolean = true,
    val callStateVibrate: Boolean = true,
    val aiNoiseSuppression: Boolean = true,
    val autoRecordCalls: Boolean = false,
) {
    fun toMap(): Map<String, Any?> = mapOf(
        "ringtone_mode" to ringtoneMode,
        "ringtone_uri" to ringtoneUri,
        "ringtone_title" to ringtoneTitle,
        "custom_file_path" to customFilePath,
        "custom_file_name" to customFileName,
        "custom_duration_ms" to customDurationMs,
        "ringtone_volume" to ringtoneVolume,
        "ascending_ringtone" to ascendingRingtone,
        "vibrate_on_incoming" to vibrateOnIncoming,
        "vibration_pattern" to vibrationPattern,
        "volume_key_silences_ring" to volumeKeySilencesRing,
        "dialpad_haptic_enabled" to dialpadHapticEnabled,
        "dialpad_haptic_strength" to dialpadHapticStrength,
        "dialpad_tone_enabled" to dialpadToneEnabled,
        "call_state_vibrate" to callStateVibrate,
        "ai_noise_suppression" to aiNoiseSuppression,
        "auto_record_calls" to autoRecordCalls,
    )

    companion object {
        const val MODE_SYSTEM_DEFAULT = "system_default"
        const val MODE_SYSTEM_URI = "system_uri"
        const val MODE_CUSTOM_FILE = "custom_file"
        const val MODE_BUILTIN_SOFT = "builtin_soft"
        const val MODE_BUILTIN_CLASSIC = "builtin_classic"
        const val MODE_SILENT = "silent"

        const val PATTERN_STANDARD = "standard"
        const val PATTERN_HEARTBEAT = "heartbeat"
        const val PATTERN_GENTLE = "gentle"
        const val PATTERN_INTENSE = "intense"

        const val STRENGTH_LIGHT = "light"
        const val STRENGTH_MEDIUM = "medium"
        const val STRENGTH_STRONG = "strong"
    }
}

object SoundSettingsStore {
    private const val TAG = "SoundSettingsStore"
    private const val PREFS_NAME = "simhub_phone"
    private const val PREF_KEY = "sound_settings_v1"
    private const val RINGTONE_DIR = "ringtones"
    private const val CUSTOM_BASENAME = "custom_ringtone"
    private const val MAX_CUSTOM_AUDIO_BYTES = 25L * 1024L * 1024L

    private val allowedModes = setOf(
        SoundSettings.MODE_SYSTEM_DEFAULT,
        SoundSettings.MODE_SYSTEM_URI,
        SoundSettings.MODE_CUSTOM_FILE,
        SoundSettings.MODE_BUILTIN_SOFT,
        SoundSettings.MODE_BUILTIN_CLASSIC,
        SoundSettings.MODE_SILENT,
    )

    private val allowedPatterns = setOf(
        SoundSettings.PATTERN_STANDARD,
        SoundSettings.PATTERN_HEARTBEAT,
        SoundSettings.PATTERN_GENTLE,
        SoundSettings.PATTERN_INTENSE,
    )

    private val allowedStrengths = setOf(
        SoundSettings.STRENGTH_LIGHT,
        SoundSettings.STRENGTH_MEDIUM,
        SoundSettings.STRENGTH_STRONG,
    )

    private val allowedAudioExts = setOf(
        "mp3",
        "m4a",
        "aac",
        "flac",
        "wav",
        "ogg",
        "opus",
        "3gp",
        "amr",
    )

    fun load(context: Context): SoundSettings {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(PREF_KEY, null)?.trim().orEmpty()
        if (raw.isEmpty()) return SoundSettings()
        val parsed = runCatching { fromJson(JSONObject(raw)) }
            .onFailure { Log.w(TAG, "corrupt sound_settings_v1, using defaults: ${it.message}") }
            .getOrElse { SoundSettings() }
        return sanitizeFilePresence(parsed)
    }

    fun save(context: Context, rawMap: Map<*, *>): SoundSettings {
        val normalized = sanitizeFilePresence(fromMap(rawMap))
        val json = toJson(normalized).toString()
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(PREF_KEY, json)
            .apply()
        return normalized
    }

    fun readEnvironment(context: Context): Map<String, Any?> {
        val audio = context.getSystemService(AudioManager::class.java)
        val ringerMode = when (audio?.ringerMode) {
            AudioManager.RINGER_MODE_SILENT -> "silent"
            AudioManager.RINGER_MODE_VIBRATE -> "vibrate"
            else -> "normal"
        }
        val ringVolumePct = if (audio != null) {
            val max = runCatching { audio.getStreamMaxVolume(AudioManager.STREAM_RING) }.getOrDefault(0)
            val cur = runCatching { audio.getStreamVolume(AudioManager.STREAM_RING) }.getOrDefault(0)
            if (max <= 0) 0 else ((cur * 100f) / max.toFloat()).roundToInt().coerceIn(0, 100)
        } else {
            100
        }
        val defaultTitle = runCatching {
            val uri = RingtoneManager.getActualDefaultRingtoneUri(context, RingtoneManager.TYPE_RINGTONE)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            if (uri != null) resolveRingtoneTitle(context, uri, fallback = "系统默认铃声") else "系统默认铃声"
        }.getOrDefault("系统默认铃声")

        val hasVibrator = runCatching {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                context.getSystemService(VibratorManager::class.java)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Vibrator::class.java)
            }
            vibrator?.hasVibrator() == true
        }.getOrDefault(false)

        val aiNoiseSupported =
            local.simhub.phone.sip.SipCoreFactory.activeEngine() ==
                local.simhub.phone.sip.SipCoreFactory.ENGINE_BARESIP

        return mapOf(
            "supported" to true,
            "system_default_ringtone_title" to defaultTitle,
            "system_ringer_mode" to ringerMode,
            "system_ring_volume_pct" to ringVolumePct,
            "has_vibrator" to hasVibrator,
            "ai_noise_suppression_supported" to aiNoiseSupported,
            "call_recording_supported" to aiNoiseSupported,
        )
    }

    fun resolveRingtoneTitle(context: Context, uri: Uri, fallback: String = "系统铃声"): String {
        return runCatching {
            val ringtone = RingtoneManager.getRingtone(context, uri)
            val title = ringtone?.getTitle(context)?.trim().orEmpty()
            runCatching { ringtone?.stop() }
            title.ifBlank { fallback }
        }.getOrDefault(fallback)
    }

    fun importCustomAudio(context: Context, sourceUri: Uri): Map<String, Any?> {
        val resolver = context.contentResolver
        var displayName = "自定义铃声"
        var declaredSize = -1L
        runCatching {
            resolver.query(
                sourceUri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nameIdx >= 0) {
                        val rawName = cursor.getString(nameIdx)?.trim().orEmpty()
                        if (rawName.isNotEmpty()) displayName = rawName
                    }
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                        declaredSize = cursor.getLong(sizeIdx)
                    }
                }
            }
        }
        if (declaredSize > MAX_CUSTOM_AUDIO_BYTES) {
            throw IllegalArgumentException("音频文件不能超过 25 MB")
        }

        val ext = resolveExtension(displayName, resolver.getType(sourceUri))
        val dir = File(context.filesDir, RINGTONE_DIR).apply { mkdirs() }
        val tempFile = File(dir, "$CUSTOM_BASENAME.tmp.$ext")
        runCatching { tempFile.delete() }

        try {
            val input = resolver.openInputStream(sourceUri)
                ?: throw IllegalArgumentException("无法读取所选音频文件")
            input.use { stream ->
                FileOutputStream(tempFile).use { out ->
                    val buf = ByteArray(16 * 1024)
                    var total = 0L
                    while (true) {
                        val n = stream.read(buf)
                        if (n <= 0) break
                        total += n
                        if (total > MAX_CUSTOM_AUDIO_BYTES) {
                            throw IllegalArgumentException("音频文件不能超过 25 MB")
                        }
                        out.write(buf, 0, n)
                    }
                    if (total == 0L) {
                        throw IllegalArgumentException("所选音频文件为空")
                    }
                    out.flush()
                }
            }

            val durationMs = probeAudioDuration(tempFile)
            dir.listFiles()?.forEach { existing ->
                if (existing.name.startsWith("$CUSTOM_BASENAME.") && existing != tempFile) {
                    runCatching { existing.delete() }
                }
            }
            val dest = File(dir, "$CUSTOM_BASENAME.$ext")
            if (dest.exists()) {
                runCatching { dest.delete() }
            }
            if (!tempFile.renameTo(dest)) {
                tempFile.copyTo(dest, overwrite = true)
                runCatching { tempFile.delete() }
            }
            return mapOf(
                "file_path" to dest.absolutePath,
                "file_name" to displayName,
                "duration_ms" to durationMs,
            )
        } catch (err: Exception) {
            runCatching { tempFile.delete() }
            throw err
        }
    }

    fun deleteCustomAudio(context: Context) {
        val dir = File(context.filesDir, RINGTONE_DIR)
        if (!dir.isDirectory) return
        dir.listFiles()?.forEach { file ->
            if (file.name.startsWith("$CUSTOM_BASENAME.")) {
                runCatching { file.delete() }
            }
        }
    }

    private fun probeAudioDuration(file: File): Long {
        val retriever = MediaMetadataRetriever()
        val durationFromRetriever = runCatching {
            retriever.setDataSource(file.absolutePath)
            val hasAudio = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO)
            val rawDur = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L
            if (hasAudio != null && hasAudio.equals("no", ignoreCase = true)) {
                throw IllegalArgumentException("所选文件不含有效音轨")
            }
            rawDur
        }.getOrElse { err ->
            if (err is IllegalArgumentException) {
                runCatching { retriever.release() }
                throw err
            }
            0L
        }
        runCatching { retriever.release() }
        if (durationFromRetriever > 0L) return durationFromRetriever

        val player = MediaPlayer()
        return try {
            player.setDataSource(file.absolutePath)
            player.prepare()
            val dur = player.duration.toLong().coerceAtLeast(0L)
            if (dur <= 0L) {
                throw IllegalArgumentException("不支持或已损坏的音频文件")
            }
            dur
        } catch (err: IllegalArgumentException) {
            throw err
        } catch (_: Exception) {
            throw IllegalArgumentException("不支持或已损坏的音频文件")
        } finally {
            runCatching { player.release() }
        }
    }

    private fun resolveExtension(displayName: String, mimeType: String?): String {
        val dotExt = displayName.substringAfterLast('.', "").trim().lowercase()
        if (dotExt in allowedAudioExts) return dotExt
        val fromMime = mimeType
            ?.let { MimeTypeMap.getSingleton().getExtensionFromMimeType(it.lowercase()) }
            ?.trim()
            ?.lowercase()
        if (fromMime != null && fromMime in allowedAudioExts) return fromMime
        return when (mimeType?.lowercase()) {
            "audio/mpeg" -> "mp3"
            "audio/mp4", "audio/m4a" -> "m4a"
            "audio/flac", "audio/x-flac" -> "flac"
            "audio/wav", "audio/x-wav", "audio/vnd.wave" -> "wav"
            "audio/ogg", "application/ogg" -> "ogg"
            "audio/opus" -> "opus"
            else -> "audio"
        }
    }

    private fun sanitizeFilePresence(settings: SoundSettings): SoundSettings {
        if (settings.customFilePath.isEmpty()) {
            return if (settings.ringtoneMode == SoundSettings.MODE_CUSTOM_FILE) {
                settings.copy(ringtoneMode = SoundSettings.MODE_SYSTEM_DEFAULT)
            } else {
                settings
            }
        }
        val exists = File(settings.customFilePath).isFile
        if (exists) return settings
        return settings.copy(
            ringtoneMode = if (settings.ringtoneMode == SoundSettings.MODE_CUSTOM_FILE) {
                SoundSettings.MODE_SYSTEM_DEFAULT
            } else {
                settings.ringtoneMode
            },
            customFilePath = "",
            customFileName = "",
            customDurationMs = 0L,
        )
    }

    private fun fromMap(map: Map<*, *>): SoundSettings {
        val mode = normalizeMode(map["ringtone_mode"]?.toString())
        val pattern = normalizePattern(map["vibration_pattern"]?.toString())
        val strength = normalizeStrength(map["dialpad_haptic_strength"]?.toString())
        val vol = (map["ringtone_volume"] as? Number)?.toInt()?.coerceIn(0, 100) ?: 100
        val dur = (map["custom_duration_ms"] as? Number)?.toLong()?.coerceAtLeast(0L) ?: 0L
        return SoundSettings(
            ringtoneMode = mode,
            ringtoneUri = map["ringtone_uri"]?.toString()?.trim().orEmpty(),
            ringtoneTitle = map["ringtone_title"]?.toString()?.trim().orEmpty(),
            customFilePath = map["custom_file_path"]?.toString()?.trim().orEmpty(),
            customFileName = map["custom_file_name"]?.toString()?.trim().orEmpty(),
            customDurationMs = dur,
            ringtoneVolume = vol,
            ascendingRingtone = map["ascending_ringtone"] == true,
            vibrateOnIncoming = map["vibrate_on_incoming"] != false,
            vibrationPattern = pattern,
            volumeKeySilencesRing = map["volume_key_silences_ring"] != false,
            dialpadHapticEnabled = map["dialpad_haptic_enabled"] != false,
            dialpadHapticStrength = strength,
            dialpadToneEnabled = map["dialpad_tone_enabled"] != false,
            callStateVibrate = map["call_state_vibrate"] != false,
            aiNoiseSuppression = map["ai_noise_suppression"] != false,
            autoRecordCalls = map["auto_record_calls"] == true,
        )
    }

    private fun fromJson(obj: JSONObject): SoundSettings = SoundSettings(
        ringtoneMode = normalizeMode(obj.optString("ringtone_mode")),
        ringtoneUri = obj.optString("ringtone_uri", "").trim(),
        ringtoneTitle = obj.optString("ringtone_title", "").trim(),
        customFilePath = obj.optString("custom_file_path", "").trim(),
        customFileName = obj.optString("custom_file_name", "").trim(),
        customDurationMs = obj.optLong("custom_duration_ms", 0L).coerceAtLeast(0L),
        ringtoneVolume = obj.optInt("ringtone_volume", 100).coerceIn(0, 100),
        ascendingRingtone = obj.optBoolean("ascending_ringtone", false),
        vibrateOnIncoming = obj.optBoolean("vibrate_on_incoming", true),
        vibrationPattern = normalizePattern(obj.optString("vibration_pattern")),
        volumeKeySilencesRing = obj.optBoolean("volume_key_silences_ring", true),
        dialpadHapticEnabled = obj.optBoolean("dialpad_haptic_enabled", true),
        dialpadHapticStrength = normalizeStrength(obj.optString("dialpad_haptic_strength")),
        dialpadToneEnabled = obj.optBoolean("dialpad_tone_enabled", true),
        callStateVibrate = obj.optBoolean("call_state_vibrate", true),
        aiNoiseSuppression = obj.optBoolean("ai_noise_suppression", true),
        autoRecordCalls = obj.optBoolean("auto_record_calls", false),
    )

    private fun toJson(s: SoundSettings): JSONObject = JSONObject().apply {
        put("ringtone_mode", s.ringtoneMode)
        put("ringtone_uri", s.ringtoneUri)
        put("ringtone_title", s.ringtoneTitle)
        put("custom_file_path", s.customFilePath)
        put("custom_file_name", s.customFileName)
        put("custom_duration_ms", s.customDurationMs)
        put("ringtone_volume", s.ringtoneVolume)
        put("ascending_ringtone", s.ascendingRingtone)
        put("vibrate_on_incoming", s.vibrateOnIncoming)
        put("vibration_pattern", s.vibrationPattern)
        put("volume_key_silences_ring", s.volumeKeySilencesRing)
        put("dialpad_haptic_enabled", s.dialpadHapticEnabled)
        put("dialpad_haptic_strength", s.dialpadHapticStrength)
        put("dialpad_tone_enabled", s.dialpadToneEnabled)
        put("call_state_vibrate", s.callStateVibrate)
        put("ai_noise_suppression", s.aiNoiseSuppression)
        put("auto_record_calls", s.autoRecordCalls)
    }

    private fun normalizeMode(raw: String?): String {
        val clean = raw?.trim()?.lowercase().orEmpty()
        return if (clean in allowedModes) clean else SoundSettings.MODE_SYSTEM_DEFAULT
    }

    private fun normalizePattern(raw: String?): String {
        val clean = raw?.trim()?.lowercase().orEmpty()
        return if (clean in allowedPatterns) clean else SoundSettings.PATTERN_STANDARD
    }

    private fun normalizeStrength(raw: String?): String {
        val clean = raw?.trim()?.lowercase().orEmpty()
        return if (clean in allowedStrengths) clean else SoundSettings.STRENGTH_MEDIUM
    }
}
