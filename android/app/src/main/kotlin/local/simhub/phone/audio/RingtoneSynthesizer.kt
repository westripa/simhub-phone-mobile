package local.simhub.phone.audio

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.sin

/**
 * Generates clean local 16 kHz 16-bit mono PCM WAV ringtones on first use so the
 * app works offline without bundling binary audio assets.
 */
object RingtoneSynthesizer {
    private const val SAMPLE_RATE = 16_000
    private const val RINGTONE_DIR = "ringtones"
    private const val FILE_SOFT = "builtin_soft_v1.wav"
    private const val FILE_CLASSIC = "builtin_classic_v1.wav"

    @Synchronized
    fun ensureWavFile(context: Context, mode: String): File {
        val isSoft = mode == SoundSettings.MODE_BUILTIN_SOFT
        val fileName = if (isSoft) FILE_SOFT else FILE_CLASSIC
        val dir = File(context.filesDir, RINGTONE_DIR).apply { mkdirs() }
        val target = File(dir, fileName)
        if (target.isFile && target.length() > 44L) {
            return target
        }

        val durationSec = if (isSoft) 3.2 else 3.0
        val sampleCount = (SAMPLE_RATE * durationSec).toInt()
        val dataBytes = sampleCount * 2
        val wav = ByteArray(44 + dataBytes)
        writeWavHeader(wav, sampleRate = SAMPLE_RATE, dataBytes = dataBytes)

        for (i in 0 until sampleCount) {
            val t = i.toDouble() / SAMPLE_RATE.toDouble()
            val signal = if (isSoft) sampleSoft(t) else sampleClassic(t)
            val pcm = (signal.coerceIn(-1.0, 1.0) * 32767.0).toInt()
            val offset = 44 + i * 2
            wav[offset] = (pcm and 0xFF).toByte()
            wav[offset + 1] = ((pcm shr 8) and 0xFF).toByte()
        }

        val tmp = File(dir, "$fileName.tmp")
        FileOutputStream(tmp).use { out ->
            out.write(wav)
            out.flush()
        }
        if (target.exists()) target.delete()
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
        return target
    }

    private fun sampleSoft(t: Double): Double {
        // Warm harmonic arpeggio: C5 -> E5 -> G5 -> C6 with gentle overtones and decay.
        val n1 = note(t, start = 0.04, length = 0.36, hz = 523.25)
        val n2 = note(t, start = 0.24, length = 0.36, hz = 659.25)
        val n3 = note(t, start = 0.44, length = 0.42, hz = 783.99)
        val n4 = note(t, start = 0.66, length = 0.85, hz = 1046.50)
        return (n1 + n2 + n3 + n4) * 0.34
    }

    private fun sampleClassic(t: Double): Double {
        // Clear modern dual-burst ring (660 Hz + 880 Hz) followed by a clean pause.
        val env = envelope(t, start = 0.05, length = 0.40) +
            envelope(t, start = 0.60, length = 0.40)
        val tone = sine(t, 660.0) + 0.85 * sine(t, 880.0)
        return tone * env * 0.28
    }

    private fun note(t: Double, start: Double, length: Double, hz: Double): Double {
        if (t < start || t >= start + length) return 0.0
        val local = t - start
        val env = envelope(t, start, length) * exp(-local * 2.4)
        return (sine(t, hz) + 0.25 * sine(t, hz * 2.0)) * env
    }

    private fun sine(t: Double, hz: Double): Double = sin(2.0 * PI * hz * t)

    private fun envelope(t: Double, start: Double, length: Double): Double {
        if (t < start || t >= start + length) return 0.0
        val attack = (t - start) / 0.012
        val release = (start + length - t) / 0.035
        return min(1.0, min(attack, release))
    }

    private fun writeWavHeader(buf: ByteArray, sampleRate: Int, dataBytes: Int) {
        val chunkSize = 36 + dataBytes
        putAscii(buf, 0, "RIFF")
        putIntLE(buf, 4, chunkSize)
        putAscii(buf, 8, "WAVE")
        putAscii(buf, 12, "fmt ")
        putIntLE(buf, 16, 16)
        putShortLE(buf, 20, 1) // PCM
        putShortLE(buf, 22, 1) // Mono
        putIntLE(buf, 24, sampleRate)
        putIntLE(buf, 28, sampleRate * 2)
        putShortLE(buf, 32, 2)
        putShortLE(buf, 34, 16)
        putAscii(buf, 36, "data")
        putIntLE(buf, 40, dataBytes)
    }

    private fun putAscii(buf: ByteArray, offset: Int, text: String) {
        for (i in text.indices) {
            buf[offset + i] = text[i].code.toByte()
        }
    }

    private fun putIntLE(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = (value and 0xFF).toByte()
        buf[offset + 1] = ((value shr 8) and 0xFF).toByte()
        buf[offset + 2] = ((value shr 16) and 0xFF).toByte()
        buf[offset + 3] = ((value shr 24) and 0xFF).toByte()
    }

    private fun putShortLE(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = (value and 0xFF).toByte()
        buf[offset + 1] = ((value shr 8) and 0xFF).toByte()
    }
}
