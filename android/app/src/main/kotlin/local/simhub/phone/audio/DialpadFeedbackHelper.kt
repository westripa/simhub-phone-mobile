package local.simhub.phone.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

/**
 * Provides native Android tactile vibration for incoming calls, dialpad keys,
 * call actions, and call state transitions, plus native DTMF key tones.
 */
object DialpadFeedbackHelper {
    private const val TONE_IDLE_RELEASE_MS = 5_000L
    private const val TONE_DURATION_MS = 90
    private const val TONE_VOLUME = 70

    private val mainHandler = Handler(Looper.getMainLooper())
    private val toneLock = Any()
    private var toneGenerator: ToneGenerator? = null

    private val releaseToneRunnable = Runnable {
        releaseToneGenerator()
    }

    fun startIncomingVibration(context: Context, pattern: String) {
        val (timings, amplitudes) = waveformFor(pattern)
        vibrateWaveform(
            context = context,
            timings = timings,
            amplitudes = amplitudes,
            repeat = 0,
            usageRingtone = true,
        )
    }

    fun stopVibration(context: Context) {
        runCatching {
            vibratorFor(context)?.cancel()
        }
    }

    fun previewVibrationPattern(context: Context, pattern: String) {
        val (timings, amplitudes) = waveformFor(pattern)
        vibrateWaveform(
            context = context,
            timings = timings,
            amplitudes = amplitudes,
            repeat = -1,
            usageRingtone = true,
        )
    }

    fun previewHapticStrength(context: Context, strength: String) {
        val (durationMs, amplitude) = pulseForStrength(strength, action = false)
        vibrateOneShot(context, durationMs, amplitude, usageRingtone = false)
    }

    fun performHaptic(context: Context, kind: String) {
        val settings = SoundSettingsStore.load(context)
        when (kind) {
            "key" -> {
                if (!settings.dialpadHapticEnabled) return
                val (durationMs, amplitude) = pulseForStrength(settings.dialpadHapticStrength, action = false)
                vibrateOneShot(context, durationMs, amplitude, usageRingtone = false)
            }
            "action" -> {
                if (!settings.dialpadHapticEnabled) return
                val (durationMs, amplitude) = pulseForStrength(settings.dialpadHapticStrength, action = true)
                vibrateOneShot(context, durationMs, amplitude, usageRingtone = false)
            }
            "call_connected" -> {
                if (!settings.callStateVibrate) return
                vibrateWaveform(
                    context = context,
                    timings = longArrayOf(0L, 25L, 45L, 35L),
                    amplitudes = intArrayOf(0, 150, 0, 210),
                    repeat = -1,
                    usageRingtone = false,
                )
            }
            "call_ended" -> {
                if (!settings.callStateVibrate) return
                vibrateOneShot(context, durationMs = 35L, amplitude = 160, usageRingtone = false)
            }
        }
    }

    fun onDialKeyPress(context: Context, digit: String) {
        val settings = SoundSettingsStore.load(context)
        if (settings.dialpadHapticEnabled) {
            val (durationMs, amplitude) = pulseForStrength(settings.dialpadHapticStrength, action = false)
            vibrateOneShot(context, durationMs, amplitude, usageRingtone = false)
        }
        if (settings.dialpadToneEnabled) {
            val audio = context.getSystemService(AudioManager::class.java)
            if (audio == null || audio.ringerMode == AudioManager.RINGER_MODE_NORMAL) {
                playDtmfTone(digit)
            }
        }
    }

    fun release() {
        mainHandler.removeCallbacks(releaseToneRunnable)
        releaseToneGenerator()
    }

    private fun playDtmfTone(digit: String) {
        val toneType = when (digit.trim()) {
            "0", "+" -> ToneGenerator.TONE_DTMF_0
            "1" -> ToneGenerator.TONE_DTMF_1
            "2" -> ToneGenerator.TONE_DTMF_2
            "3" -> ToneGenerator.TONE_DTMF_3
            "4" -> ToneGenerator.TONE_DTMF_4
            "5" -> ToneGenerator.TONE_DTMF_5
            "6" -> ToneGenerator.TONE_DTMF_6
            "7" -> ToneGenerator.TONE_DTMF_7
            "8" -> ToneGenerator.TONE_DTMF_8
            "9" -> ToneGenerator.TONE_DTMF_9
            "*" -> ToneGenerator.TONE_DTMF_S
            "#" -> ToneGenerator.TONE_DTMF_P
            else -> return
        }
        runCatching {
            synchronized(toneLock) {
                val gen = toneGenerator ?: ToneGenerator(AudioManager.STREAM_DTMF, TONE_VOLUME).also {
                    toneGenerator = it
                }
                gen.startTone(toneType, TONE_DURATION_MS)
            }
            mainHandler.removeCallbacks(releaseToneRunnable)
            mainHandler.postDelayed(releaseToneRunnable, TONE_IDLE_RELEASE_MS)
        }
    }

    private fun releaseToneGenerator() {
        synchronized(toneLock) {
            toneGenerator?.let { gen ->
                runCatching { gen.release() }
            }
            toneGenerator = null
        }
    }

    private fun waveformFor(pattern: String): Pair<LongArray, IntArray> = when (pattern) {
        SoundSettings.PATTERN_HEARTBEAT ->
            longArrayOf(0L, 140L, 110L, 220L, 900L) to intArrayOf(0, 160, 0, 240, 0)
        SoundSettings.PATTERN_GENTLE ->
            longArrayOf(0L, 260L, 1000L) to intArrayOf(0, 125, 0)
        SoundSettings.PATTERN_INTENSE ->
            longArrayOf(0L, 1000L, 350L) to intArrayOf(0, 255, 0)
        else ->
            longArrayOf(0L, 700L, 600L, 700L, 1200L) to intArrayOf(0, 220, 0, 220, 0)
    }

    private fun pulseForStrength(strength: String, action: Boolean): Pair<Long, Int> = when (strength) {
        SoundSettings.STRENGTH_LIGHT -> if (action) 14L to 95 else 12L to 75
        SoundSettings.STRENGTH_STRONG -> if (action) 34L to 255 else 30L to 240
        else -> if (action) 22L to 175 else 18L to 150
    }

    private fun vibratorFor(context: Context): Vibrator? {
        val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            context.getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Vibrator::class.java)
        }
        return vibrator?.takeIf { it.hasVibrator() }
    }

    private fun vibrateOneShot(
        context: Context,
        durationMs: Long,
        amplitude: Int,
        usageRingtone: Boolean,
    ) {
        runCatching {
            val vibrator = vibratorFor(context) ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val resolvedAmp = if (vibrator.hasAmplitudeControl()) {
                    amplitude.coerceIn(1, 255)
                } else {
                    VibrationEffect.DEFAULT_AMPLITUDE
                }
                val effect = VibrationEffect.createOneShot(durationMs, resolvedAmp)
                dispatchVibration(vibrator, effect, usageRingtone)
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(durationMs)
            }
        }
    }

    private fun vibrateWaveform(
        context: Context,
        timings: LongArray,
        amplitudes: IntArray,
        repeat: Int,
        usageRingtone: Boolean,
    ) {
        runCatching {
            val vibrator = vibratorFor(context) ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val effect = if (vibrator.hasAmplitudeControl()) {
                    VibrationEffect.createWaveform(timings, amplitudes, repeat)
                } else {
                    VibrationEffect.createWaveform(timings, repeat)
                }
                dispatchVibration(vibrator, effect, usageRingtone)
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(timings, repeat)
            }
        }
    }

    private fun dispatchVibration(
        vibrator: Vibrator,
        effect: VibrationEffect,
        usageRingtone: Boolean,
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val attrs = VibrationAttributes.Builder()
                .setUsage(
                    if (usageRingtone) {
                        VibrationAttributes.USAGE_RINGTONE
                    } else {
                        VibrationAttributes.USAGE_TOUCH
                    },
                )
                .build()
            vibrator.vibrate(effect, attrs)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            @Suppress("DEPRECATION")
            val attrs = AudioAttributes.Builder()
                .setUsage(
                    if (usageRingtone) {
                        AudioAttributes.USAGE_NOTIFICATION_RINGTONE
                    } else {
                        AudioAttributes.USAGE_ASSISTANCE_SONIFICATION
                    },
                )
                .build()
            @Suppress("DEPRECATION")
            vibrator.vibrate(effect, attrs)
        }
    }
}
