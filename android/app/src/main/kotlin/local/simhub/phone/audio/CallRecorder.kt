package local.simhub.phone.audio

import android.content.Context
import android.content.Intent
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Process
import android.util.Log
import androidx.core.content.FileProvider
import local.simhub.phone.sip.BaresipNative
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

internal data class CallRecordingResult(
    val path: String,
    val durationMs: Long,
)

/**
 * Encodes bidirectional call PCM tapped from `baresip`'s `simhub_dsp` `aufilt`
 * into an app-private stereo AAC `.m4a` file (Left = local TX, Right = remote RX).
 *
 * All encoding and file I/O run on a dedicated low-priority background thread so
 * real-time voice audio threads never block on disk or MediaCodec.
 */
internal class CallRecorder {
    companion object {
        private const val TAG = "CallRecorder"
        private const val SAMPLE_RATE = 48_000
        private const val CHANNEL_COUNT = 2
        private const val BIT_RATE = 64_000
        private const val MIN_VALID_DURATION_MS = 200L
        private const val RECORDINGS_DIR_NAME = "recordings"

        fun recordingsDir(context: Context): File =
            File(context.filesDir, RECORDINGS_DIR_NAME).apply { mkdirs() }

        private fun resolveOwnedFile(context: Context, path: String): File? {
            val trimmed = path.trim()
            if (trimmed.isEmpty()) return null
            return runCatching {
                val root = recordingsDir(context).canonicalFile
                val target = File(trimmed).canonicalFile
                if (target.parentFile == root && target.isFile) target else null
            }.getOrNull()
        }

        fun deleteRecording(context: Context, path: String): Boolean {
            val file = resolveOwnedFile(context, path) ?: return false
            return runCatching { file.delete() }.getOrDefault(false)
        }

        fun clearAllRecordings(context: Context) {
            val dir = recordingsDir(context)
            dir.listFiles()?.forEach { file ->
                if (file.isFile) {
                    runCatching { file.delete() }
                }
            }
        }

        fun shareRecording(context: Context, path: String): Boolean {
            val file = resolveOwnedFile(context, path) ?: return false
            return runCatching {
                val uri = FileProvider.getUriForFile(
                    context,
                    "${context.packageName}.fileprovider",
                    file,
                )
                val sendIntent = Intent(Intent.ACTION_SEND).apply {
                    type = "audio/mp4"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    putExtra(Intent.EXTRA_SUBJECT, file.name)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                val chooser = Intent.createChooser(sendIntent, "导出通话录音").apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(chooser)
                true
            }.onFailure { err ->
                Log.w(TAG, "shareRecording failed: ${err.message}")
            }.getOrDefault(false)
        }

        private fun sanitizePeer(peer: String): String {
            val clean = peer.replace(Regex("[^A-Za-z0-9+]"), "")
            return clean.takeLast(16).ifEmpty { "call" }
        }
    }

    private val lock = Any()
    private val running = AtomicBoolean(false)
    private var workerThread: Thread? = null
    private var outputFile: File? = null
    @Volatile
    private var totalFramesWritten: Long = 0L

    val isRecording: Boolean
        get() = running.get()

    fun start(context: Context, peer: String): Boolean {
        synchronized(lock) {
            if (running.get()) return true
            val dir = recordingsDir(context)
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val file = File(dir, "call_${stamp}_${sanitizePeer(peer)}.m4a")
            if (BaresipNative.nativeStartRecording() != 0) {
                Log.w(TAG, "nativeStartRecording failed")
                return false
            }
            outputFile = file
            totalFramesWritten = 0L
            running.set(true)
            val thread = Thread(
                { runEncoderLoop(file) },
                "SimHubCallRecorder",
            )
            workerThread = thread
            thread.start()
            Log.i(TAG, "recording started file=${file.name}")
            return true
        }
    }

    fun stop(): CallRecordingResult? {
        val thread: Thread?
        val file: File?
        synchronized(lock) {
            if (!running.getAndSet(false) && workerThread == null) {
                return null
            }
            BaresipNative.nativeStopRecording()
            thread = workerThread
            workerThread = null
            file = outputFile
            outputFile = null
        }
        runCatching { thread?.join(2500L) }
        val durationMs = (totalFramesWritten * 1000L) / SAMPLE_RATE
        if (file == null || !file.isFile || file.length() == 0L || durationMs < MIN_VALID_DURATION_MS) {
            file?.let { runCatching { it.delete() } }
            Log.i(TAG, "recording discarded (durationMs=$durationMs)")
            return null
        }
        Log.i(TAG, "recording saved file=${file.name} durationMs=$durationMs bytes=${file.length()}")
        return CallRecordingResult(path = file.absolutePath, durationMs = durationMs)
    }

    private fun runEncoderLoop(file: File) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
        var codec: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        var trackIndex = -1
        var ptsFrames = 0L

        try {
            val format = MediaFormat.createAudioFormat(
                MediaFormat.MIMETYPE_AUDIO_AAC,
                SAMPLE_RATE,
                CHANNEL_COUNT,
            ).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
            }
            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
                configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                start()
            }
            muxer = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

            val bufferInfo = MediaCodec.BufferInfo()
            val stereoShorts = ShortArray(2048 * CHANNEL_COUNT)
            val byteScratch = ByteArray(stereoShorts.size * 2)

            fun drainEncoder(endOfStream: Boolean) {
                val enc = codec ?: return
                val mux = muxer ?: return
                while (true) {
                    val outIndex = enc.dequeueOutputBuffer(bufferInfo, if (endOfStream) 10_000L else 0L)
                    when {
                        outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                            if (!endOfStream) return
                        }
                        outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            if (!muxerStarted) {
                                trackIndex = mux.addTrack(enc.outputFormat)
                                mux.start()
                                muxerStarted = true
                            }
                        }
                        outIndex >= 0 -> {
                            val outBuf = enc.getOutputBuffer(outIndex)
                            if (outBuf != null && bufferInfo.size > 0 &&
                                (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 &&
                                muxerStarted && trackIndex >= 0
                            ) {
                                outBuf.position(bufferInfo.offset)
                                outBuf.limit(bufferInfo.offset + bufferInfo.size)
                                mux.writeSampleData(trackIndex, outBuf, bufferInfo)
                            }
                            val eos = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                            enc.releaseOutputBuffer(outIndex, false)
                            if (eos) return
                        }
                    }
                }
            }

            fun feedStereoFrames(frames: Int) {
                val enc = codec ?: return
                var offsetFrames = 0
                while (offsetFrames < frames) {
                    val inIndex = enc.dequeueInputBuffer(10_000L)
                    if (inIndex < 0) {
                        drainEncoder(endOfStream = false)
                        continue
                    }
                    val inBuf = enc.getInputBuffer(inIndex) ?: break
                    inBuf.clear()
                    val maxFramesForBuf = inBuf.remaining() / (CHANNEL_COUNT * 2)
                    val batch = minOf(frames - offsetFrames, maxFramesForBuf)
                    val byteCount = batch * CHANNEL_COUNT * 2
                    val bb = ByteBuffer.wrap(byteScratch, 0, byteCount).order(ByteOrder.LITTLE_ENDIAN)
                    val shortStart = offsetFrames * CHANNEL_COUNT
                    val shortCount = batch * CHANNEL_COUNT
                    for (i in 0 until shortCount) {
                        bb.putShort(stereoShorts[shortStart + i])
                    }
                    inBuf.put(byteScratch, 0, byteCount)
                    val ptsUs = (ptsFrames * 1_000_000L) / SAMPLE_RATE
                    enc.queueInputBuffer(inIndex, 0, byteCount, ptsUs, 0)
                    ptsFrames += batch
                    totalFramesWritten = ptsFrames
                    offsetFrames += batch
                    drainEncoder(endOfStream = false)
                }
            }

            while (running.get()) {
                val frames = BaresipNative.nativeDrainRecordingStereo(
                    stereoShorts,
                    SAMPLE_RATE,
                    flush = false,
                )
                if (frames > 0) {
                    feedStereoFrames(frames)
                } else {
                    drainEncoder(endOfStream = false)
                    Thread.sleep(15L)
                }
            }

            // Final flush of remaining ring buffer audio after nativeStopRecording().
            while (true) {
                val frames = BaresipNative.nativeDrainRecordingStereo(
                    stereoShorts,
                    SAMPLE_RATE,
                    flush = true,
                )
                if (frames <= 0) break
                feedStereoFrames(frames)
            }

            // Signal EOS to flush AAC encoder tail frames cleanly.
            val enc = codec
            if (enc != null) {
                val inIndex = enc.dequeueInputBuffer(20_000L)
                if (inIndex >= 0) {
                    val ptsUs = (ptsFrames * 1_000_000L) / SAMPLE_RATE
                    enc.queueInputBuffer(inIndex, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    drainEncoder(endOfStream = true)
                }
            }
        } catch (err: Exception) {
            Log.e(TAG, "call recorder encoder failed: ${err.message}", err)
            totalFramesWritten = 0L
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            if (muxerStarted) {
                runCatching { muxer?.stop() }
            }
            runCatching { muxer?.release() }
        }
    }
}
