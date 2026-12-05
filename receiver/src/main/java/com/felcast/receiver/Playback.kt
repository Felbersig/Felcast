package com.felcast.receiver

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

private const val TAG = "FelcastPlayback"

/**
 * Convertit les horodatages de l emetteur en instants de rendu locaux.
 *
 * Les deux flux partagent la meme horloge monotone cote telephone, donc un
 * unique decalage suffit a les synchroniser. Le retard initial sert de tampon
 * de gigue : la latence n etant pas critique ici, on le prend large, ce qui
 * achete de la fluidite.
 */
class MediaClock(private val bufferMs: Long) {

    private var basePtsUs = Long.MIN_VALUE
    private var baseNanos = 0L

    @Synchronized
    fun renderTimeNs(ptsUs: Long): Long {
        if (basePtsUs == Long.MIN_VALUE) {
            basePtsUs = ptsUs
            baseNanos = System.nanoTime() + bufferMs * 1_000_000
        }
        return baseNanos + (ptsUs - basePtsUs) * 1000
    }

    @Synchronized
    fun reset() {
        basePtsUs = Long.MIN_VALUE
    }
}

/** Decode le flux video materiellement et le rend directement sur la Surface. */
class VideoDecoder(
    private val mime: String,
    private val width: Int,
    private val height: Int,
    private val surface: Surface,
    private val clock: MediaClock,
    private val onNeedKeyframe: () -> Unit,
    private val onError: (Throwable) -> Unit,
) {
    private companion object {
        /** Attente maximale d un tampon d entree avant d abandonner l image. */
        const val INPUT_WAIT_MS = 300L
    }

    private var codec: MediaCodec? = null
    private var outputThread: Thread? = null

    @Volatile
    private var awaitingKeyframe = false

    @Volatile
    private var running = false

    /** [csd] contient les en-tetes VPS/SPS/PPS emis par l encodeur. */
    fun start(csd: ByteArray, csdLength: Int) {
        val format = MediaFormat.createVideoFormat(mime, width, height).apply {
            setByteBuffer("csd-0", ByteBuffer.wrap(csd, 0, csdLength))
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 4 * 1024 * 1024)
        }

        val mc = MediaCodec.createDecoderByType(mime)
        mc.configure(format, surface, null, 0)
        mc.start()
        codec = mc
        running = true
        Log.i(TAG, "decodeur demarre : $mime ${width}x$height")

        outputThread = thread(name = "felcast-video-out") {
            val info = MediaCodec.BufferInfo()
            try {
                while (running) {
                    val index = mc.dequeueOutputBuffer(info, 10_000)
                    when {
                        index >= 0 -> {
                            // Rendu immediat, sans planification.
                            //
                            // Programmer l instant de rendu immobilise le tampon
                            // jusqu a l echeance ; a 60 img/s cela en bloque
                            // presque autant que le decodeur en possede, il
                            // s etrangle et le retard grandit sans fin. La
                            // cadence est deja imposee par l emetteur.
                            mc.releaseOutputBuffer(index, info.size > 0)
                        }
                        index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED ->
                            Log.i(TAG, "format de sortie : ${mc.outputFormat}")
                    }
                }
            } catch (t: Throwable) {
                if (running) {
                    running = false
                    Log.e(TAG, "echec du decodeur video", t)
                    onError(t)
                }
            }
        }
    }

    /**
     * Depose une image compressee.
     *
     * L attente est bornee. Le fil appelant est le seul a vider le socket : le
     * bloquer fait refluer la congestion jusqu a l emetteur et effondre le
     * debit de toute la chaine. Mieux vaut sacrifier une image.
     */
    fun submit(data: ByteArray, length: Int, ptsUs: Long, keyframe: Boolean) {
        val mc = codec ?: return
        if (!running) return

        // Apres un abandon la chaine de prediction est rompue : alimenter le
        // decodeur avec des images intermediaires ne produirait que du bruit.
        if (awaitingKeyframe) {
            if (!keyframe) return
            awaitingKeyframe = false
            Log.i(TAG, "image de reference recue, reprise du decodage")
        }

        val deadline = SystemClock.elapsedRealtime() + INPUT_WAIT_MS
        var index = -1
        while (running && SystemClock.elapsedRealtime() < deadline) {
            index = mc.dequeueInputBuffer(10_000)
            if (index >= 0) break
        }
        if (index < 0) {
            awaitingKeyframe = true
            Log.w(TAG, "decodeur sature, image abandonnee")
            onNeedKeyframe()
            return
        }

        val buf = mc.getInputBuffer(index) ?: return
        buf.clear()
        buf.put(data, 0, length)
        mc.queueInputBuffer(
            index,
            0,
            length,
            ptsUs,
            if (keyframe) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0,
        )
    }

    fun stop() {
        running = false
        outputThread?.join(500)
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        codec = null
        outputThread = null
    }
}

/**
 * Restitue le PCM recu tel quel.
 *
 * AudioTrack.write bloque volontairement pour cadencer la lecture : il lui
 * faut donc son propre fil, sinon il freinerait aussi la video.
 */
class AudioPlayer(
    private val sampleRate: Int,
    private val channelCount: Int,
    private val onError: (Throwable) -> Unit,
) {
    private companion object {
        /** Tampon genereux : la latence importe peu, la continuite si. */
        const val BUFFER_MS = 200
        const val QUEUE_CAPACITY = 128
    }

    private var track: AudioTrack? = null
    private var worker: Thread? = null
    private val queue = ArrayBlockingQueue<ByteArray>(QUEUE_CAPACITY)

    @Volatile
    private var running = false

    fun start() {
        val channelMask =
            if (channelCount == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO

        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(sampleRate)
            .setChannelMask(channelMask)
            .build()

        val minBuf = AudioTrack.getMinBufferSize(sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT)
        val target = sampleRate * BUFFER_MS / 1000 * channelCount * 2
        val bufSize = maxOf(minBuf, target)

        val at = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                    .build()
            )
            .setAudioFormat(format)
            .setBufferSizeInBytes(bufSize)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        at.play()
        track = at
        running = true
        Log.i(TAG, "sortie audio demarree : $sampleRate Hz, $channelCount canaux, buffer $bufSize o")

        worker = thread(name = "felcast-audio-out") {
            try {
                while (running) {
                    val chunk = queue.poll(200, TimeUnit.MILLISECONDS) ?: continue
                    var written = 0
                    while (written < chunk.size && running) {
                        val n = at.write(chunk, written, chunk.size - written)
                        if (n < 0) throw IllegalStateException("AudioTrack.write a renvoye $n")
                        written += n
                    }
                }
            } catch (t: Throwable) {
                if (running) {
                    running = false
                    Log.e(TAG, "echec de la sortie audio", t)
                    onError(t)
                }
            }
        }
    }

    /** Depose un bloc PCM ; en cas de saturation on sacrifie le plus ancien. */
    fun submit(data: ByteArray, length: Int) {
        if (!running) return
        val chunk = data.copyOf(length)
        if (!queue.offer(chunk)) {
            queue.poll()
            queue.offer(chunk)
        }
    }

    fun stop() {
        running = false
        worker?.join(500)
        queue.clear()
        runCatching { track?.stop() }
        runCatching { track?.release() }
        track = null
        worker = null
    }
}
