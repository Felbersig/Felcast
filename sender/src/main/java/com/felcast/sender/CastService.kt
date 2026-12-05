package com.felcast.sender

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.view.Display
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.WindowManager
import com.felcast.common.Frame
import com.felcast.common.FrameReader
import com.felcast.common.FrameSink
import com.felcast.common.FrameWriter
import com.felcast.common.NetworkClient
import com.felcast.common.Protocol
import com.felcast.common.StreamConfig
import com.felcast.common.Transport
import java.nio.ByteBuffer
import kotlin.concurrent.thread
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Service de premier plan qui porte la session de diffusion : ouverture du
 * transport, encodage video, capture audio.
 */
class CastService : Service() {

    companion object {
        private const val TAG = "FelcastService"
        private const val CHANNEL_ID = "felcast_cast"
        private const val NOTIF_ID = 1

        const val ACTION_START = "com.felcast.sender.START"
        const val ACTION_STOP = "com.felcast.sender.STOP"
        const val EXTRA_RESULT_CODE = "resultCode"
        const val EXTRA_RESULT_DATA = "resultData"
        const val EXTRA_HOST = "host"

        /**
         * Capture bornee a 720p alors que la dalle accepte 1080p : sur ce Wi-Fi,
         * a debit egal, une image 720p nette remise a l echelle par le
         * projecteur vaut mieux qu une image 1080p qui se delite au mouvement.
         */
        const val MAX_WIDTH = 1280
        const val MAX_HEIGHT = 720
        /**
         * 30 img/s et non 60 : sur Wi-Fi, doubler la cadence double le debit
         * necessaire pour un gain a peine perceptible sur du contenu video.
         * Mieux vaut 30 images stables que 12 images arrachees a une cible de 60.
         */
        const val FRAME_RATE = 30
        const val SAMPLE_RATE = 48_000
        const val CHANNEL_COUNT = 2

        /** Laisse l animation de rotation se terminer avant de remesurer. */
        private const val ROTATION_SETTLE_MS = 400L

        private const val DISCOVERY_ATTEMPTS = 3
        private const val DISCOVERY_RETRY_MS = 2000L

        /** Periode du regulateur de debit. */
        private const val CONTROL_PERIOD_MS = 3000L
        private const val KEYFRAME_MIN_GAP_MS = 1000L

        /** Au-dela de ce remplissage de file, le lien ne suit plus. */
        private const val PRESSURE_HIGH = 0.35
        private const val PRESSURE_LOW = 0.10
        private const val BITRATE_DOWN = 0.75
        private const val BITRATE_UP = 1.15

        /**
         * Debit de depart, en bits par pixel et par image : environ 8 Mbps en
         * 1280x720 a 30 img/s. Le regulateur le fait ensuite varier entre
         * MIN_BITRATE et MAX_BITRATE selon ce que le lien absorbe.
         */
        private const val BITS_PER_PIXEL = 0.30
        private const val MAX_BITRATE = 45_000_000
        /** Assez bas pour que le regulateur puisse converger sur un lien faible. */
        private const val MIN_BITRATE = 1_500_000

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        var statusListener: ((String) -> Unit)? = null
    }

    private val main = Handler(Looper.getMainLooper())

    private var projection: MediaProjection? = null
    private var transport: Transport? = null
    private var writer: FrameWriter? = null
    private var sink: FrameSink? = null
    private var targetBitrate = 0
    private var lastKeyframeAt = 0L
    private var encoder: ScreenEncoder? = null
    private var audio: AudioCapture? = null

    /** Un seul fil pour les operations de controle, jamais le fil principal. */
    private val control = java.util.concurrent.Executors.newSingleThreadExecutor()

    private var wakeLock: PowerManager.WakeLock? = null

    private var rotationListener: DisplayManager.DisplayListener? = null
    private var defaultDisplay: Display? = null
    private var lastRotation = 0

    @Volatile
    private var shuttingDown = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            shutdown("arret demande")
            return START_NOT_STICKY
        }

        createChannel()
        startForegroundCompat()

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
        val resultData: Intent? = if (Build.VERSION.SDK_INT >= 33) {
            intent?.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_RESULT_DATA)
        }
        val host = intent?.getStringExtra(EXTRA_HOST)

        if (resultCode == 0 || resultData == null) {
            shutdown("autorisation de capture manquante")
            return START_NOT_STICKY
        }

        // La decouverte reseau bloque : jamais sur le fil principal.
        thread(name = "felcast-connect") {
            try {
                startCasting(resultCode, resultData, host)
            } catch (t: Throwable) {
                Log.e(TAG, "demarrage impossible", t)
                shutdown(t.message ?: "erreur inconnue")
            }
        }
        return START_NOT_STICKY
    }

    private fun startCasting(resultCode: Int, resultData: Intent, host: String?) {
        notifyStatus("recherche du projecteur...")

        // Le receveur peut etre en train de demarrer : on retente plutot que
        // d abandonner a la premiere sonde restee sans reponse.
        var link: Transport? = null
        var lastError: Throwable? = null
        for (attempt in 1..DISCOVERY_ATTEMPTS) {
            if (shuttingDown) return
            try {
                link = if (host.isNullOrBlank()) {
                    val found = NetworkClient.discover()
                        ?: throw IllegalStateException("aucune reponse a la sonde")
                    NetworkClient.connect(found.address)
                } else {
                    NetworkClient.connect(host)
                }
                break
            } catch (t: Throwable) {
                lastError = t
                Log.w(TAG, "tentative $attempt/$DISCOVERY_ATTEMPTS echouee : ${t.message}")
                if (attempt < DISCOVERY_ATTEMPTS) {
                    notifyStatus("projecteur introuvable, nouvelle tentative...")
                    Thread.sleep(DISCOVERY_RETRY_MS)
                }
            }
        }
        if (link == null) {
            throw IllegalStateException(
                "projecteur introuvable sur le reseau (${lastError?.message})"
            )
        }
        transport = link
        notifyStatus("connecte : ${link.description}")

        // Sans ce verrou, le processeur est suspendu des que l ecran s eteint
        // et l encodage s arrete net. Il ne maintient pas l ecran allume, il
        // garde seulement le processeur actif.
        val power = getSystemService(PowerManager::class.java)
        wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "felcast:diffusion").apply {
            setReferenceCounted(false)
            acquire(4 * 60 * 60 * 1000L)
        }

        val w = FrameWriter(link.output)
        writer = w

        val config = buildConfig()
        Log.i(TAG, "configuration : $config")
        w.write(Protocol.T_HELLO, 0, 0L, ByteBuffer.wrap(config.encode()))

        // Tout le flux passe desormais par la file : les producteurs ne
        // touchent plus jamais le socket directement.
        val queue = FrameSink(
            writer = w,
            // Jeter une image intermediaire brise la chaine de prediction :
            // l ecran reste abime jusqu a la prochaine image de reference. On
            // en redemande donc une tout de suite.
            onVideoDropped = { requestRecoveryKeyframe() },
        ) { t -> shutdown("reseau : ${t.message}") }
        queue.start()
        sink = queue
        targetBitrate = config.bitRate

        val pm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val mp = pm.getMediaProjection(resultCode, resultData)
            ?: throw IllegalStateException("MediaProjection indisponible")
        projection = mp

        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                Log.i(TAG, "MediaProjection arretee par le systeme")
                shutdown("capture interrompue")
            }
        }, main)

        encoder = ScreenEncoder(mp, config, queue, resources.displayMetrics.densityDpi) { t ->
            shutdown("video : ${t.message}")
        }.also { it.start() }

        audio = AudioCapture(mp, config.sampleRate, config.channelCount, queue) { t ->
            Log.w(TAG, "audio desactive", t)
            notifyStatus("diffusion en cours (sans audio)")
        }
        runCatching { audio!!.start() }.onFailure {
            Log.w(TAG, "capture audio indisponible", it)
            audio = null
        }

        startControlReader(link)
        startBitrateControl(config.bitRate)
        // Le suivi de rotation est un confort : son echec ne doit pas
        // interrompre une diffusion par ailleurs fonctionnelle.
        runCatching { watchRotation() }
            .onFailure { Log.w(TAG, "suivi de rotation indisponible", it) }

        isRunning = true
        notifyStatus("diffusion en cours")
    }

    /**
     * Suit les rotations de l ecran.
     *
     * La resolution d encodage derive du rapport d image : en portrait on
     * envoie une bande etroite, en paysage on remplit la dalle. Il faut donc
     * reconstruire la session a chaque bascule. Le receveur sait deja traiter
     * un nouveau HELLO suivi d un nouveau VIDEO_CONFIG en cours de flux.
     */
    private fun watchRotation() {
        // Un Service n est pas un contexte visuel : Context.getDisplay() y leve
        // une exception. On passe donc par le DisplayManager.
        val dm = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val target = dm.getDisplay(Display.DEFAULT_DISPLAY)
        if (target == null) {
            Log.w(TAG, "affichage par defaut introuvable, rotation non suivie")
            return
        }
        defaultDisplay = target
        lastRotation = target.rotation

        rotationListener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = Unit
            override fun onDisplayRemoved(displayId: Int) = Unit

            override fun onDisplayChanged(displayId: Int) {
                if (displayId != Display.DEFAULT_DISPLAY) return
                val rotation = defaultDisplay?.rotation ?: return
                if (rotation == lastRotation || shuttingDown) return
                lastRotation = rotation
                // L animation de rotation dure quelques centaines de ms :
                // reconstruire trop tot donnerait les anciennes dimensions.
                main.removeCallbacks(reconfigure)
                main.postDelayed(reconfigure, ROTATION_SETTLE_MS)
            }
        }
        dm.registerDisplayListener(rotationListener, main)
    }

    /**
     * Le debounce vit sur le fil principal, la reconfiguration non : elle
     * ecrit sur le socket, et Android interdit toute entree-sortie reseau sur
     * le fil principal. L executeur a un seul fil, ce qui serialise aussi deux
     * rotations rapprochees.
     */
    private val reconfigure = Runnable {
        if (shuttingDown) return@Runnable
        control.execute { applyNewGeometry() }
    }

    private fun applyNewGeometry() {
        val mp = projection ?: return
        val w = sink ?: return
        if (shuttingDown) return

        val config = buildConfig()
        Log.i(TAG, "rotation detectee, nouvelle configuration : $config")
        try {
            encoder?.stop()
            w.write(Protocol.T_HELLO, 0, 0L, ByteBuffer.wrap(config.encode()))
            encoder = ScreenEncoder(mp, config, w, resources.displayMetrics.densityDpi) { t ->
                shutdown("video : ${t.message}")
            }.also { it.start() }
            targetBitrate = config.bitRate
        } catch (t: Throwable) {
            Log.e(TAG, "reconfiguration impossible", t)
            shutdown("erreur a la rotation : ${t.message ?: t.javaClass.simpleName}")
        }
    }

    /**
     * Aligne le debit sur la capacite reelle du lien.
     *
     * On ne mesure pas la bande passante directement : le remplissage de la
     * file suffit. Si elle monte, le socket n absorbe pas ce que produit
     * l encodeur, donc on baisse. Si elle reste vide, on remonte prudemment
     * jusqu au plafond negocie.
     */
    private fun startBitrateControl(ceiling: Int) {
        thread(name = "felcast-debit") {
            var current = ceiling
            var lastAt = SystemClock.elapsedRealtime()
            while (!shuttingDown) {
                Thread.sleep(CONTROL_PERIOD_MS)
                if (shuttingDown) return@thread
                val q = sink ?: continue

                val now = SystemClock.elapsedRealtime()
                val elapsed = (now - lastAt).coerceAtLeast(1L)
                lastAt = now

                val sentMbps = q.drainSentBytes() * 8.0 / elapsed / 1000.0
                val dropped = q.drainDropped()
                val pressure = q.pressure()
                val top = if (targetBitrate > 0) targetBitrate else ceiling

                val next = when {
                    pressure > PRESSURE_HIGH || dropped > 0 -> (current * BITRATE_DOWN).toInt()
                    pressure < PRESSURE_LOW -> (current * BITRATE_UP).toInt()
                    else -> current
                }.coerceIn(MIN_BITRATE, top)

                Log.i(
                    TAG,
                    "lien : %.1f Mbps transmis, file a %.0f%%, %d rejets, cible %.1f Mbps"
                        .format(sentMbps, pressure * 100, dropped, next / 1_000_000.0)
                )

                if (kotlin.math.abs(next - current) > current / 20) {
                    encoder?.setBitrate(next)
                    current = next
                }
            }
        }
    }

    /** Au plus une image de reference par seconde, sinon le debit explose. */
    private fun requestRecoveryKeyframe() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastKeyframeAt < KEYFRAME_MIN_GAP_MS) return
        lastKeyframeAt = now
        encoder?.requestKeyframe()
    }

    /** Ecoute les messages de controle du receveur. */
    private fun startControlReader(link: Transport) {
        thread(name = "felcast-ctrl") {
            val reader = FrameReader(link.input)
            val frame = Frame()
            try {
                while (!shuttingDown && reader.read(frame)) {
                    when (frame.type) {
                        Protocol.T_HELLO_ACK -> {
                            Log.i(TAG, "receveur pret")
                            encoder?.requestKeyframe()
                        }
                        Protocol.T_PING -> encoder?.requestKeyframe()
                        Protocol.T_BYE -> {
                            shutdown("le projecteur a ferme la session")
                            return@thread
                        }
                        else -> Log.d(TAG, "trame de controle ignoree : ${Protocol.typeName(frame.type)}")
                    }
                }
                if (!shuttingDown) shutdown("connexion perdue")
            } catch (t: Throwable) {
                if (!shuttingDown) {
                    Log.w(TAG, "lien de controle rompu", t)
                    shutdown("connexion perdue")
                }
            }
        }
    }

    /**
     * Calcule la resolution d encodage en preservant le rapport d image de
     * l ecran, borne a 1920x1080, en dimensions paires comme l exigent les
     * encodeurs.
     */
    private fun buildConfig(): StreamConfig {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val bounds = wm.currentWindowMetrics.bounds
        val srcW = bounds.width()
        val srcH = bounds.height()

        val scale = min(MAX_WIDTH.toDouble() / srcW, MAX_HEIGHT.toDouble() / srcH)
        val dstW = ((srcW * scale).roundToInt() / 2) * 2
        val dstH = ((srcH * scale).roundToInt() / 2) * 2

        val bitrate = (dstW.toLong() * dstH * FRAME_RATE * BITS_PER_PIXEL)
            .toLong()
            .coerceIn(MIN_BITRATE.toLong(), MAX_BITRATE.toLong())
            .toInt()

        val mime = if (hasEncoder(MediaFormat.MIMETYPE_VIDEO_HEVC)) {
            MediaFormat.MIMETYPE_VIDEO_HEVC
        } else {
            MediaFormat.MIMETYPE_VIDEO_AVC
        }

        return StreamConfig(
            videoMime = mime,
            width = dstW,
            height = dstH,
            frameRate = FRAME_RATE,
            bitRate = bitrate,
            sampleRate = SAMPLE_RATE,
            channelCount = CHANNEL_COUNT,
        )
    }

    private fun hasEncoder(mime: String): Boolean =
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any {
            it.isEncoder && it.supportedTypes.any { t -> t.equals(mime, ignoreCase = true) }
        }

    private fun shutdown(reason: String) {
        if (shuttingDown) return
        shuttingDown = true
        isRunning = false
        Log.i(TAG, "arret : $reason")
        notifyStatus(reason)

        main.removeCallbacks(reconfigure)
        rotationListener?.let { l ->
            runCatching {
                (getSystemService(Context.DISPLAY_SERVICE) as DisplayManager).unregisterDisplayListener(l)
            }
        }
        rotationListener = null
        defaultDisplay = null

        // T_BYE est une politesse : le receveur detecte de toute facon la
        // fermeture du socket. On ne l envoie pas depuis le fil principal, ou
        // Android interdit les entrees-sorties reseau.
        if (Looper.myLooper() != Looper.getMainLooper()) {
            runCatching { writer?.writeEmpty(Protocol.T_BYE) }
        }
        runCatching { encoder?.stop() }
        runCatching { audio?.stop() }
        runCatching { sink?.stop() }
        sink = null
        runCatching { projection?.stop() }
        runCatching { transport?.close() }
        runCatching { wakeLock?.release() }
        wakeLock = null

        encoder = null
        audio = null
        projection = null
        writer = null
        transport = null

        control.shutdown()

        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        shutdown("service detruit")
        super.onDestroy()
    }

    private fun notifyStatus(text: String) {
        main.post { statusListener?.invoke(text) }
    }

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, getString(R.string.chan_name), NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    private fun startForegroundCompat() {
        val stopIntent = PendingIntent.getService(
            this, 0,
            Intent(this, CastService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val notif: Notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(R.string.status_casting))
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .addAction(
                Notification.Action.Builder(null, getString(R.string.btn_stop), stopIntent).build()
            )
            .setOngoing(true)
            .build()

        startForeground(
            NOTIF_ID,
            notif,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
        )
    }
}
