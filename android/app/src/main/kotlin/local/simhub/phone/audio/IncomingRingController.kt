package local.simhub.phone.audio

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.Ringtone
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import local.simhub.phone.PhoneRuntime
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * Authoritative process-wide controller for incoming call ringing, incoming
 * vibration, hardware volume/screen-off ring silencing, and settings auditioning.
 */
object IncomingRingController {
    private const val TAG = "IncomingRingController"
    private const val RING_SAFETY_TIMEOUT_MS = 90_000L
    private const val PREVIEW_AUTO_STOP_MS = 15_000L
    private const val ASCENDING_DURATION_MS = 6_000L
    private const val ASCENDING_STEP_MS = 250L

    private val mainHandler = Handler(Looper.getMainLooper())
    private val prepareExecutor = Executors.newSingleThreadExecutor()
    private val generation = AtomicLong(0L)

    private var ringingCallId: String? = null
    private var silencedCallId: String? = null
    private var previewing: Boolean = false

    private var mediaPlayer: MediaPlayer? = null
    private var fallbackRingtone: Ringtone? = null
    private var focusRequest: AudioFocusRequest? = null
    private var audioManager: AudioManager? = null
    private var screenOffReceiver: BroadcastReceiver? = null
    private var appContext: Context? = null

    private var targetVolumeFloat: Float = 1.0f
    private var rampStartTimeMs: Long = 0L

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        if (change == AudioManager.AUDIOFOCUS_LOSS ||
            change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
        ) {
            Log.i(TAG, "ring audio focus lost: $change")
        }
    }

    private val rampRunnable = object : Runnable {
        override fun run() {
            val player = mediaPlayer ?: return
            val elapsed = (System.currentTimeMillis() - rampStartTimeMs).coerceAtLeast(0L)
            val progress = (elapsed.toFloat() / ASCENDING_DURATION_MS.toFloat()).coerceIn(0f, 1f)
            val gain = targetVolumeFloat * (0.15f + 0.85f * progress)
            runCatching { player.setVolume(gain, gain) }
            if (progress < 1f) {
                mainHandler.postDelayed(this, ASCENDING_STEP_MS)
            }
        }
    }

    private val ringTimeoutRunnable = Runnable {
        appContext?.let { stopRinging(it) }
    }

    private val previewTimeoutRunnable = Runnable {
        appContext?.let { stopPreview(it) }
    }

    fun startRinging(context: Context, callId: String) {
        val ctx = context.applicationContext
        runOnMain {
            appContext = ctx
            if (silencedCallId == callId || ringingCallId == callId) {
                return@runOnMain
            }
            stopPreviewInternal(ctx, emitEvent = previewing)
            cleanupPlayback(ctx)
            unregisterScreenOffReceiver(ctx)

            ringingCallId = callId
            silencedCallId = null
            PhoneRuntime.emitAuxEvent(mapOf("type" to "ringSilenced", "silenced" to false))

            val settings = SoundSettingsStore.load(ctx)
            val audio = ctx.getSystemService(AudioManager::class.java)
            val ringerMode = audio?.ringerMode ?: AudioManager.RINGER_MODE_NORMAL

            when (ringerMode) {
                AudioManager.RINGER_MODE_SILENT -> {
                    // Respect system total silent mode.
                }
                AudioManager.RINGER_MODE_VIBRATE -> {
                    if (settings.vibrateOnIncoming) {
                        DialpadFeedbackHelper.startIncomingVibration(ctx, settings.vibrationPattern)
                    }
                }
                else -> {
                    if (settings.ringtoneMode != SoundSettings.MODE_SILENT && settings.ringtoneVolume > 0) {
                        beginAudioPlayback(
                            ctx = ctx,
                            settings = settings,
                            loop = true,
                            ascending = settings.ascendingRingtone,
                            gen = generation.incrementAndGet(),
                        )
                    }
                    if (settings.vibrateOnIncoming) {
                        DialpadFeedbackHelper.startIncomingVibration(ctx, settings.vibrationPattern)
                    }
                }
            }

            if (settings.volumeKeySilencesRing) {
                registerScreenOffReceiver(ctx)
            }
            mainHandler.removeCallbacks(ringTimeoutRunnable)
            mainHandler.postDelayed(ringTimeoutRunnable, RING_SAFETY_TIMEOUT_MS)
        }
    }

    fun silenceCurrentRing(context: Context) {
        val ctx = context.applicationContext
        runOnMain {
            val activeId = ringingCallId ?: return@runOnMain
            silencedCallId = activeId
            generation.incrementAndGet()
            cleanupPlayback(ctx)
            DialpadFeedbackHelper.stopVibration(ctx)
            unregisterScreenOffReceiver(ctx)
            mainHandler.removeCallbacks(ringTimeoutRunnable)
            PhoneRuntime.emitAuxEvent(mapOf("type" to "ringSilenced", "silenced" to true))
            Log.i(TAG, "incoming ring silenced for call=${activeId.take(8)}")
        }
    }

    fun handleVolumeKeyDown(context: Context): Boolean {
        val activeId = ringingCallId ?: return false
        if (silencedCallId == activeId) return false
        val settings = SoundSettingsStore.load(context.applicationContext)
        if (!settings.volumeKeySilencesRing) return false
        silenceCurrentRing(context)
        return true
    }

    fun stopRinging(context: Context) {
        val ctx = context.applicationContext
        runOnMain {
            if (ringingCallId == null && silencedCallId == null) return@runOnMain
            ringingCallId = null
            silencedCallId = null
            generation.incrementAndGet()
            mainHandler.removeCallbacks(ringTimeoutRunnable)
            cleanupPlayback(ctx)
            DialpadFeedbackHelper.stopVibration(ctx)
            unregisterScreenOffReceiver(ctx)
        }
    }

    fun startPreview(
        context: Context,
        loop: Boolean = false,
        withVibration: Boolean = false,
    ): Map<String, Any> {
        val ctx = context.applicationContext
        val audio = ctx.getSystemService(AudioManager::class.java)
        val ringerMode = audio?.ringerMode ?: AudioManager.RINGER_MODE_NORMAL
        val ringVol = runCatching { audio?.getStreamVolume(AudioManager.STREAM_RING) ?: 1 }.getOrDefault(1)
        val systemMuted = ringerMode != AudioManager.RINGER_MODE_NORMAL || ringVol <= 0

        if (PhoneRuntime.hasLiveCall() && !loop) {
            return mapOf("started" to false, "system_muted" to systemMuted)
        }

        runOnMain {
            appContext = ctx
            stopPreviewInternal(ctx, emitEvent = false)
            if (ringingCallId != null && !loop) {
                return@runOnMain
            }
            val settings = SoundSettingsStore.load(ctx)
            previewing = true
            val gen = generation.incrementAndGet()

            if (settings.ringtoneMode != SoundSettings.MODE_SILENT &&
                settings.ringtoneVolume > 0 &&
                ringerMode == AudioManager.RINGER_MODE_NORMAL
            ) {
                beginAudioPlayback(
                    ctx = ctx,
                    settings = settings,
                    loop = true,
                    ascending = false,
                    gen = gen,
                )
            }
            if (withVibration && settings.vibrateOnIncoming && ringerMode != AudioManager.RINGER_MODE_SILENT) {
                DialpadFeedbackHelper.startIncomingVibration(ctx, settings.vibrationPattern)
            }
            mainHandler.removeCallbacks(previewTimeoutRunnable)
            if (!loop) {
                mainHandler.postDelayed(previewTimeoutRunnable, PREVIEW_AUTO_STOP_MS)
            }
            PhoneRuntime.emitAuxEvent(mapOf("type" to "ringtonePreview", "playing" to true))
        }
        return mapOf("started" to true, "system_muted" to systemMuted)
    }

    fun updatePreviewVolume(volume: Int) {
        val clamped = volume.coerceIn(0, 100) / 100f
        runOnMain {
            targetVolumeFloat = clamped
            if (previewing) {
                runCatching { mediaPlayer?.setVolume(clamped, clamped) }
            }
        }
    }

    fun stopPreview(context: Context) {
        val ctx = context.applicationContext
        runOnMain {
            stopPreviewInternal(ctx, emitEvent = true)
        }
    }

    fun stopAll(context: Context) {
        val ctx = context.applicationContext
        runOnMain {
            ringingCallId = null
            silencedCallId = null
            mainHandler.removeCallbacks(ringTimeoutRunnable)
            unregisterScreenOffReceiver(ctx)
            stopPreviewInternal(ctx, emitEvent = previewing)
            generation.incrementAndGet()
            cleanupPlayback(ctx)
            DialpadFeedbackHelper.stopVibration(ctx)
        }
    }

    private fun stopPreviewInternal(ctx: Context, emitEvent: Boolean) {
        mainHandler.removeCallbacks(previewTimeoutRunnable)
        val wasPreviewing = previewing
        previewing = false
        if (wasPreviewing) {
            generation.incrementAndGet()
            cleanupPlayback(ctx)
            DialpadFeedbackHelper.stopVibration(ctx)
            if (emitEvent) {
                PhoneRuntime.emitAuxEvent(mapOf("type" to "ringtonePreview", "playing" to false))
            }
        }
    }

    private fun beginAudioPlayback(
        ctx: Context,
        settings: SoundSettings,
        loop: Boolean,
        ascending: Boolean,
        gen: Long,
    ) {
        val targetVol = settings.ringtoneVolume.coerceIn(0, 100) / 100f
        targetVolumeFloat = targetVol
        val initialVol = if (ascending) targetVol * 0.15f else targetVol
        requestRingFocus(ctx)

        prepareExecutor.execute {
            if (generation.get() != gen) return@execute
            val prepared = preparePlayerWithFallback(ctx, settings, loop, initialVol)
            mainHandler.post {
                if (generation.get() != gen) {
                    runCatching { prepared?.release() }
                    return@post
                }
                if (prepared != null) {
                    mediaPlayer = prepared
                    runCatching { prepared.start() }.onFailure { err ->
                        Log.w(TAG, "mediaPlayer.start failed: ${err.message}")
                        runCatching { prepared.release() }
                        mediaPlayer = null
                        startFallbackRingtone(ctx)
                    }
                    if (mediaPlayer != null && ascending) {
                        rampStartTimeMs = System.currentTimeMillis()
                        mainHandler.removeCallbacks(rampRunnable)
                        mainHandler.postDelayed(rampRunnable, ASCENDING_STEP_MS)
                    }
                } else {
                    startFallbackRingtone(ctx)
                }
            }
        }
    }

    private fun preparePlayerWithFallback(
        ctx: Context,
        settings: SoundSettings,
        loop: Boolean,
        initialVol: Float,
    ): MediaPlayer? {
        val candidates = buildCandidateSources(ctx, settings)
        for (source in candidates) {
            val player = runCatching {
                MediaPlayer().apply {
                    setAudioAttributes(ringtoneAttributes())
                    isLooping = loop
                    when (source) {
                        is File -> setDataSource(source.absolutePath)
                        is Uri -> setDataSource(ctx, source)
                        else -> throw IllegalArgumentException("unsupported source")
                    }
                    prepare()
                    setVolume(initialVol, initialVol)
                }
            }.onFailure { err ->
                Log.w(TAG, "ringtone source prepare failed ($source): ${err.message}")
            }.getOrNull()
            if (player != null) return player
        }
        return null
    }

    private fun buildCandidateSources(ctx: Context, settings: SoundSettings): List<Any> {
        val sources = mutableListOf<Any>()
        when (settings.ringtoneMode) {
            SoundSettings.MODE_CUSTOM_FILE -> {
                if (settings.customFilePath.isNotBlank()) {
                    val file = File(settings.customFilePath)
                    if (file.isFile) sources.add(file)
                }
            }
            SoundSettings.MODE_SYSTEM_URI -> {
                if (settings.ringtoneUri.isNotBlank()) {
                    runCatching { Uri.parse(settings.ringtoneUri) }.getOrNull()?.let { sources.add(it) }
                }
            }
            SoundSettings.MODE_BUILTIN_SOFT -> {
                runCatching { RingtoneSynthesizer.ensureWavFile(ctx, SoundSettings.MODE_BUILTIN_SOFT) }
                    .getOrNull()?.let { sources.add(it) }
            }
            SoundSettings.MODE_BUILTIN_CLASSIC -> {
                runCatching { RingtoneSynthesizer.ensureWavFile(ctx, SoundSettings.MODE_BUILTIN_CLASSIC) }
                    .getOrNull()?.let { sources.add(it) }
            }
            else -> {
                RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)?.let { sources.add(it) }
            }
        }
        RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)?.let { defUri ->
            if (!sources.contains(defUri)) sources.add(defUri)
        }
        runCatching { RingtoneSynthesizer.ensureWavFile(ctx, SoundSettings.MODE_BUILTIN_CLASSIC) }
            .getOrNull()?.let { wav ->
                if (!sources.contains(wav)) sources.add(wav)
            }
        return sources
    }

    private fun startFallbackRingtone(ctx: Context) {
        runCatching {
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE) ?: return
            val ringtone = RingtoneManager.getRingtone(ctx, uri) ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                ringtone.isLooping = true
            }
            ringtone.audioAttributes = ringtoneAttributes()
            fallbackRingtone = ringtone
            ringtone.play()
        }
    }

    private fun cleanupPlayback(ctx: Context) {
        mainHandler.removeCallbacks(rampRunnable)
        mediaPlayer?.let { player ->
            runCatching { if (player.isPlaying) player.stop() }
            runCatching { player.release() }
        }
        mediaPlayer = null
        fallbackRingtone?.let { ring ->
            runCatching { if (ring.isPlaying) ring.stop() }
        }
        fallbackRingtone = null
        abandonRingFocus(ctx)
    }

    private fun requestRingFocus(ctx: Context) {
        val audio = audioManager ?: ctx.getSystemService(AudioManager::class.java).also {
            audioManager = it
        } ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (focusRequest != null) return
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(ringtoneAttributes())
                .setOnAudioFocusChangeListener(focusListener)
                .build()
            focusRequest = req
            runCatching { audio.requestAudioFocus(req) }
        } else {
            @Suppress("DEPRECATION")
            runCatching {
                audio.requestAudioFocus(
                    focusListener,
                    AudioManager.STREAM_RING,
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT,
                )
            }
        }
    }

    private fun abandonRingFocus(ctx: Context) {
        val audio = audioManager ?: ctx.getSystemService(AudioManager::class.java) ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            focusRequest?.let { req ->
                runCatching { audio.abandonAudioFocusRequest(req) }
            }
            focusRequest = null
        } else {
            @Suppress("DEPRECATION")
            runCatching { audio.abandonAudioFocus(focusListener) }
        }
    }

    private fun registerScreenOffReceiver(ctx: Context) {
        if (screenOffReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == Intent.ACTION_SCREEN_OFF) {
                    silenceCurrentRing(ctx)
                }
            }
        }
        screenOffReceiver = receiver
        val filter = IntentFilter(Intent.ACTION_SCREEN_OFF)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ctx.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                ctx.registerReceiver(receiver, filter)
            }
        }.onFailure {
            screenOffReceiver = null
        }
    }

    private fun unregisterScreenOffReceiver(ctx: Context) {
        val receiver = screenOffReceiver ?: return
        screenOffReceiver = null
        runCatching { ctx.unregisterReceiver(receiver) }
    }

    private fun ringtoneAttributes(): AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
        .build()

    private inline fun runOnMain(crossinline block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post { block() }
        }
    }
}
