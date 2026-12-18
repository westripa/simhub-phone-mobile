package local.simhub.phone.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.io.File

/**
 * Plays back locally saved `.m4a` call recordings inside the History screen
 * and reports live progress updates back to Flutter.
 */
internal object RecordingPlaybackHelper {
    private const val TAG = "RecordingPlayback"
    private const val PROGRESS_INTERVAL_MS = 250L

    private val mainHandler = Handler(Looper.getMainLooper())
    private var player: MediaPlayer? = null
    private var currentPath: String? = null
    private var stateSink: ((Map<String, Any?>) -> Unit)? = null

    private val progressRunnable = object : Runnable {
        override fun run() {
            val active = player ?: return
            val path = currentPath ?: return
            val playing = runCatching { active.isPlaying }.getOrDefault(false)
            if (!playing) return
            val pos = runCatching { active.currentPosition }.getOrDefault(0)
            val dur = runCatching { active.duration }.getOrDefault(0).coerceAtLeast(0)
            emitState(path = path, playing = true, positionMs = pos, durationMs = dur)
            mainHandler.postDelayed(this, PROGRESS_INTERVAL_MS)
        }
    }

    fun setEventSink(sink: ((Map<String, Any?>) -> Unit)?) {
        stateSink = sink
    }

    fun play(context: Context, path: String): Boolean {
        val trimmed = path.trim()
        if (trimmed.isEmpty()) return false
        val root = CallRecorder.recordingsDir(context).canonicalFile
        val file = runCatching { File(trimmed).canonicalFile }.getOrNull() ?: return false
        if (file.parentFile != root || !file.isFile) return false

        stop(notify = false)
        return runCatching {
            val mp = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                setDataSource(file.absolutePath)
                setOnCompletionListener {
                    val finishedPath = currentPath
                    val dur = runCatching { duration }.getOrDefault(0).coerceAtLeast(0)
                    stop(notify = false)
                    emitState(path = finishedPath, playing = false, positionMs = 0, durationMs = dur)
                }
                setOnErrorListener { _, what, extra ->
                    Log.w(TAG, "MediaPlayer error what=$what extra=$extra")
                    stop(notify = true)
                    true
                }
                prepare()
                start()
            }
            player = mp
            currentPath = file.absolutePath
            val dur = runCatching { mp.duration }.getOrDefault(0).coerceAtLeast(0)
            emitState(path = file.absolutePath, playing = true, positionMs = 0, durationMs = dur)
            mainHandler.removeCallbacks(progressRunnable)
            mainHandler.postDelayed(progressRunnable, PROGRESS_INTERVAL_MS)
            true
        }.onFailure { err ->
            Log.w(TAG, "play recording failed: ${err.message}")
            stop(notify = true)
        }.getOrDefault(false)
    }

    fun stop(notify: Boolean = true) {
        mainHandler.removeCallbacks(progressRunnable)
        val prevPath = currentPath
        currentPath = null
        player?.let { mp ->
            runCatching { if (mp.isPlaying) mp.stop() }
            runCatching { mp.release() }
        }
        player = null
        if (notify) {
            emitState(path = prevPath, playing = false, positionMs = 0, durationMs = 0)
        }
    }

    private fun emitState(path: String?, playing: Boolean, positionMs: Int, durationMs: Int) {
        val sink = stateSink ?: return
        val payload = mapOf<String, Any?>(
            "type" to "recordingPlayback",
            "path" to path,
            "playing" to playing,
            "position_ms" to positionMs,
            "duration_ms" to durationMs,
        )
        mainHandler.post { sink(payload) }
    }
}
