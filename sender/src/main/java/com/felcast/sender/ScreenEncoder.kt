package com.felcast.sender

import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import com.felcast.common.FrameOut
import com.felcast.common.Protocol
import com.felcast.common.StreamConfig
import java.nio.ByteBuffer

/**
 * Capture l'ecran via MediaProjection et l'encode en HEVC (ou AVC en repli).
 *
 * Le debit est fixe par CastService et ajuste en cours de route par son
 * regulateur.
 */
class ScreenEncoder(
    private val projection: MediaProjection,
    private val config: StreamConfig,
    private val writer: FrameOut,
    private val densityDpi: Int,
    private val onError: (Throwable) -> Unit,
) {
    private companion object {
        const val TAG = "FelcastEncoder"

        /** Reemet la derniere image quand l'ecran est fige, pour garder le decodeur alimente. */
        const val REPEAT_AFTER_US = 100_000L

        /** Periode du releve de debit, utile pour diagnostiquer les coupures. */
        const val STATS_PERIOD_MS = 5000L
    }

    private var codec: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var virtualDisplay: VirtualDisplay? = null
    private val thread = HandlerThread("felcast-video")

    private var frames = 0L
    private var bytes = 0L
    private var statsSince = 0L

    @Volatile
    private var stopped = false

    fun start() {
        thread.start()
        val handler = Handler(thread.looper)

        val format = MediaFormat.createVideoFormat(config.videoMime, config.width, config.height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, config.bitRate)
            setInteger(MediaFormat.KEY_FRAME_RATE, config.frameRate)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
            setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, REPEAT_AFTER_US)
            // Avec une entree Surface, KEY_FRAME_RATE ne pilote que le controle
            // de debit : la cadence reelle est celle de l ecran. Cette cle
            // proprietaire Qualcomm plafonne l entree ; les encodeurs qui ne la
            // connaissent pas l ignorent sans erreur.
            setInteger("max-fps-to-encoder", config.frameRate)
            setInteger(MediaFormat.KEY_OPERATING_RATE, config.frameRate)
        }

        val name = selectEncoder(config.videoMime)
            ?: throw IllegalStateException("aucun encodeur disponible pour " + config.videoMime)
        Log.i(TAG, "encodeur retenu : $name (${config.width}x${config.height}@${config.frameRate}, ${config.bitRate / 1_000_000} Mbps)")

        val mc = MediaCodec.createByCodecName(name)
        mc.setCallback(object : MediaCodec.Callback() {
            override fun onInputBufferAvailable(c: MediaCodec, index: Int) = Unit

            override fun onOutputBufferAvailable(c: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
                if (stopped) return
                try {
                    val buf: ByteBuffer? = c.getOutputBuffer(index)
                    if (buf != null && info.size > 0) {
                        buf.position(info.offset)
                        buf.limit(info.offset + info.size)
                        val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                        val isKey = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                        writer.write(
                            if (isConfig) Protocol.T_VIDEO_CONFIG else Protocol.T_VIDEO,
                            if (isKey) Protocol.F_KEYFRAME else 0,
                            info.presentationTimeUs,
                            buf,
                        )
                    }
                    c.releaseOutputBuffer(index, false)
                    recordStats(info.size)
                } catch (t: Throwable) {
                    fail(t)
                }
            }

            override fun onError(c: MediaCodec, e: MediaCodec.CodecException) = fail(e)

            override fun onOutputFormatChanged(c: MediaCodec, f: MediaFormat) {
                Log.i(TAG, "format de sortie : $f")
            }
        }, handler)

        mc.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        inputSurface = mc.createInputSurface()
        mc.start()
        codec = mc

        virtualDisplay = projection.createVirtualDisplay(
            "felcast",
            config.width,
            config.height,
            densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            inputSurface,
            null,
            handler,
        )
        Log.i(TAG, "affichage virtuel cree")
    }

    /**
     * Publie le debit reel toutes les cinq secondes.
     *
     * Un debit qui tombe a zero signale que la source ne produit plus d image,
     * par exemple quand la dalle s eteint : le compteur distingue cette panne
     * d une coupure reseau.
     */
    private fun recordStats(size: Int) {
        frames++
        bytes += size
        val now = SystemClock.elapsedRealtime()
        if (statsSince == 0L) {
            statsSince = now
            return
        }
        val elapsed = now - statsSince
        if (elapsed < STATS_PERIOD_MS) return

        val fps = frames * 1000.0 / elapsed
        val mbps = bytes * 8.0 / elapsed / 1000.0
        Log.i(TAG, "debit : %.1f img/s, %.1f Mbps".format(fps, mbps))
        frames = 0
        bytes = 0
        statsSince = now
    }

    /** Force une image de reference, utile quand le receveur vient de se reconnecter. */
    fun requestKeyframe() {
        val c = codec ?: return
        runCatching {
            c.setParameters(Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            })
        }
    }

    /**
     * Ajuste le debit a chaud, sans recreer l encodeur.
     *
     * C est ce qui permet de suivre la capacite reelle du lien au lieu de
     * s obstiner a un debit que le reseau ne peut pas absorber.
     */
    fun setBitrate(bitsPerSecond: Int) {
        val c = codec ?: return
        runCatching {
            c.setParameters(Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, bitsPerSecond)
            })
        }.onFailure { Log.w(TAG, "ajustement de debit refuse", it) }
    }

    fun stop() {
        stopped = true
        runCatching { virtualDisplay?.release() }
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        runCatching { inputSurface?.release() }
        virtualDisplay = null
        codec = null
        inputSurface = null
        thread.quitSafely()
    }

    private fun fail(t: Throwable) {
        if (stopped) return
        stopped = true
        Log.e(TAG, "echec de l encodeur", t)
        onError(t)
    }

    /** Prefere un encodeur materiel, sinon prend le premier disponible. */
    private fun selectEncoder(mime: String): String? {
        val infos = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
        var fallback: String? = null
        for (info in infos) {
            if (!info.isEncoder) continue
            if (info.supportedTypes.none { it.equals(mime, ignoreCase = true) }) continue
            if (info.isHardwareAccelerated) return info.name
            if (fallback == null) fallback = info.name
        }
        return fallback
    }
}
