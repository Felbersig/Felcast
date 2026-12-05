package com.felcast.sender

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.util.Log
import com.felcast.common.FrameOut
import com.felcast.common.Protocol
import kotlin.concurrent.thread

/**
 * Capture l'audio interne du telephone via AudioPlaybackCapture (API 29+).
 *
 * Le PCM part brut, sans reencodage : 48 kHz / 16 bit / stereo = 1,5 Mbps,
 * negligeable face au budget USB, et reellement sans perte.
 *
 * Limite systeme : les applications qui declarent
 * allowAudioPlaybackCapture a false (Spotify, services DRM) restent muettes.
 */
class AudioCapture(
    private val projection: MediaProjection,
    private val sampleRate: Int,
    private val channelCount: Int,
    private val writer: FrameOut,
    private val onError: (Throwable) -> Unit,
) {
    private companion object {
        const val TAG = "FelcastAudio"

        /** Paquets de 10 ms : compromis entre surcout d en-tete et granularite. */
        const val CHUNK_MS = 10
    }

    private var record: AudioRecord? = null
    private var worker: Thread? = null

    @Volatile
    private var running = false

    @SuppressLint("MissingPermission")
    fun start() {
        val channelMask =
            if (channelCount == 1) AudioFormat.CHANNEL_IN_MONO else AudioFormat.CHANNEL_IN_STEREO

        val captureConfig = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()

        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(sampleRate)
            .setChannelMask(channelMask)
            .build()

        val bytesPerFrame = channelCount * 2
        val chunkBytes = sampleRate * CHUNK_MS / 1000 * bytesPerFrame
        val minBuf = AudioRecord.getMinBufferSize(sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT)
        val bufSize = maxOf(minBuf, chunkBytes * 8)

        val ar = AudioRecord.Builder()
            .setAudioFormat(format)
            .setBufferSizeInBytes(bufSize)
            .setAudioPlaybackCaptureConfig(captureConfig)
            .build()

        ar.startRecording()
        record = ar
        running = true
        Log.i(TAG, "capture audio demarree : $sampleRate Hz, $channelCount canaux, buffer $bufSize o")

        writer.write(Protocol.T_AUDIO_CONFIG, 0, 0L, null)

        worker = thread(name = "felcast-audio") {
            val buf = ByteArray(chunkBytes)
            try {
                while (running) {
                    val n = ar.read(buf, 0, buf.size)
                    if (n <= 0) {
                        if (n == AudioRecord.ERROR_INVALID_OPERATION || n == AudioRecord.ERROR_BAD_VALUE) {
                            throw IllegalStateException("AudioRecord.read a renvoye $n")
                        }
                        continue
                    }
                    writer.write(Protocol.T_AUDIO, 0, System.nanoTime() / 1000, buf, 0, n)
                }
            } catch (t: Throwable) {
                if (running) {
                    running = false
                    Log.e(TAG, "echec de la capture audio", t)
                    onError(t)
                }
            }
        }
    }

    fun stop() {
        running = false
        worker?.join(500)
        runCatching { record?.stop() }
        runCatching { record?.release() }
        record = null
        worker = null
    }
}
