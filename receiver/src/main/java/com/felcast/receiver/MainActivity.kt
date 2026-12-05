package com.felcast.receiver

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Bundle
import android.util.Log
import android.view.SurfaceHolder
import android.view.View
import android.view.WindowManager
import androidx.appcompat.app.AppCompatActivity
import com.felcast.common.Frame
import com.felcast.common.FrameReader
import com.felcast.common.FrameWriter
import com.felcast.common.NetworkServer
import com.felcast.common.Protocol
import com.felcast.common.StreamConfig
import com.felcast.common.Transport
import com.felcast.receiver.databinding.ActivityMainBinding
import java.net.Inet4Address
import java.net.NetworkInterface
import kotlin.concurrent.thread
import kotlin.math.min

class MainActivity : AppCompatActivity() {

    private companion object {
        const val TAG = "FelcastReceiver"

        /**
         * Tampon de gigue.
         *
         * Le Wi-Fi arrive par rafales : comme la latence n est pas un critere,
         * on echange un peu de delai contre de la fluidite.
         */
        const val JITTER_BUFFER_MS = 120L

        /** Periode du releve de reception. */
        const val STATS_PERIOD_MS = 5000L
    }

    private lateinit var binding: ActivityMainBinding

    private var surface: android.view.Surface? = null
    private var server: NetworkServer? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    @Volatile
    private var running = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        // Sans ce verrou, Android filtre les datagrammes de diffusion et la
        // detection automatique ne repond jamais.
        val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        multicastLock = wifi.createMulticastLock("felcast").apply {
            setReferenceCounted(false)
            acquire()
        }

        binding.surface.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                surface = holder.surface
                startServer()
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, w: Int, h: Int) = Unit

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                surface = null
                stopServer()
            }
        })
    }

    override fun onDestroy() {
        stopServer()
        runCatching { multicastLock?.release() }
        multicastLock = null
        super.onDestroy()
    }

    private fun startServer() {
        if (running) return
        running = true

        val srv = NetworkServer(android.os.Build.MODEL ?: "Projecteur")
        server = srv

        thread(name = "felcast-accept") {
            try {
                srv.start()
                setStatusAsync(getString(R.string.waiting_net, localAddress() ?: "?"))
                while (running) {
                    val link = srv.accept()
                    runSession(link)
                    if (running) setStatusAsync(getString(R.string.waiting_net, localAddress() ?: "?"))
                }
            } catch (t: Throwable) {
                if (running) {
                    Log.e(TAG, "serveur interrompu", t)
                    setStatusAsync("erreur reseau : ${t.message}")
                }
            }
        }
    }

    private fun stopServer() {
        running = false
        runCatching { server?.close() }
        server = null
    }

    /** Consomme un flux jusqu a sa fin. */
    private fun runSession(link: Transport) {
        val target = surface ?: return
        var video: VideoDecoder? = null
        var audio: AudioPlayer? = null

        try {
            val reader = FrameReader(link.input)
            val writer = FrameWriter(link.output)
            val clock = MediaClock(JITTER_BUFFER_MS)
            val frame = Frame()
            var config: StreamConfig? = null

            setStatusAsync(getString(R.string.linked))

            var frames = 0L
            var bytes = 0L
            var statsSince = android.os.SystemClock.elapsedRealtime()

            while (running && reader.read(frame)) {
                if (frame.type == Protocol.T_VIDEO) {
                    frames++
                    bytes += frame.length
                    val now = android.os.SystemClock.elapsedRealtime()
                    val elapsed = now - statsSince
                    if (elapsed >= STATS_PERIOD_MS) {
                        Log.i(
                            TAG,
                            "recu : %.1f img/s, %.1f Mbps"
                                .format(frames * 1000.0 / elapsed, bytes * 8.0 / elapsed / 1000.0)
                        )
                        frames = 0
                        bytes = 0
                        statsSince = now
                    }
                }
                when (frame.type) {
                    Protocol.T_HELLO -> {
                        val c = StreamConfig.decode(frame.data, frame.length)
                        config = c
                        Log.i(TAG, "flux annonce : $c")
                        runOnUiThread { applyAspectRatio(c.width, c.height) }
                        runCatching { writer.writeEmpty(Protocol.T_HELLO_ACK) }
                    }

                    Protocol.T_VIDEO_CONFIG -> {
                        val c = config
                        if (c != null) {
                            video?.stop()
                            val decoder = VideoDecoder(
                                c.videoMime, c.width, c.height, target, clock,
                                onNeedKeyframe = {
                                    // T_PING declenche une image de reference
                                    // cote emetteur.
                                    runCatching { writer.writeEmpty(Protocol.T_PING) }
                                },
                            ) { t -> Log.e(TAG, "decodeur video en echec", t) }
                            decoder.start(frame.data, frame.length)
                            video = decoder
                            runOnUiThread { binding.txtStatus.visibility = View.GONE }
                        }
                    }

                    Protocol.T_VIDEO ->
                        video?.submit(frame.data, frame.length, frame.ptsUs, frame.isKeyframe)

                    Protocol.T_AUDIO_CONFIG -> {
                        val c = config
                        if (c != null) {
                            audio?.stop()
                            val player = AudioPlayer(c.sampleRate, c.channelCount) { t ->
                                Log.w(TAG, "audio indisponible", t)
                            }
                            audio = runCatching { player.start(); player }
                                .onFailure { Log.w(TAG, "sortie audio impossible", it) }
                                .getOrNull()
                        }
                    }

                    Protocol.T_AUDIO -> audio?.submit(frame.data, frame.length)

                    Protocol.T_BYE -> {
                        Log.i(TAG, "fin de session demandee par l emetteur")
                        return
                    }

                    else -> Log.d(TAG, "trame ignoree : ${Protocol.typeName(frame.type)}")
                }
            }
        } catch (t: Throwable) {
            if (running) Log.w(TAG, "session interrompue", t)
        } finally {
            runCatching { video?.stop() }
            runCatching { audio?.stop() }
            runCatching { link.close() }
            runOnUiThread { binding.txtStatus.visibility = View.VISIBLE }
        }
    }

    /** Cale la SurfaceView sur le rapport d image du telephone, bandes noires comprises. */
    private fun applyAspectRatio(videoWidth: Int, videoHeight: Int) {
        val parentW = binding.root.width
        val parentH = binding.root.height
        if (parentW == 0 || parentH == 0 || videoWidth == 0 || videoHeight == 0) return

        val scale = min(parentW.toDouble() / videoWidth, parentH.toDouble() / videoHeight)
        val lp = binding.surface.layoutParams
        lp.width = (videoWidth * scale).toInt()
        lp.height = (videoHeight * scale).toInt()
        binding.surface.layoutParams = lp
    }

    private fun localAddress(): String? =
        runCatching {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { it.inetAddresses.toList() }
                .filterIsInstance<Inet4Address>()
                .firstOrNull()
                ?.hostAddress
        }.getOrNull()

    private fun setStatusAsync(text: String) {
        runOnUiThread {
            binding.txtStatus.text = text
            Log.i(TAG, "etat : $text")
        }
    }
}
