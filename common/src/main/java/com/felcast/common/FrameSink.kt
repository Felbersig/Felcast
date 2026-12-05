package com.felcast.common

import android.util.Log
import java.nio.ByteBuffer
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

private const val TAG = "FelcastSink"

/** Destination de trames, que l ecriture soit directe ou differee. */
interface FrameOut {
    fun write(type: Byte, flags: Int, ptsUs: Long, payload: ByteBuffer?)
    fun write(type: Byte, flags: Int, ptsUs: Long, payload: ByteArray, offset: Int, len: Int)
    fun writeEmpty(type: Byte)
}

/**
 * Interpose une file entre les producteurs et le socket.
 *
 * Ecrire sur le reseau depuis le callback de MediaCodec fait remonter la
 * congestion jusqu a l encodeur, qui cesse alors de consommer les images. Ici
 * les producteurs deposent sans jamais bloquer et un fil dedie vide la file.
 *
 * Les deux flux ont leur propre file. Une file unique ne marche pas : l audio
 * emet cent paquets par seconde contre soixante pour la video, il occupe donc
 * presque toujours la tete, et une politique de rejet qui n examine que la tete
 * ne libere jamais rien. La file croit alors sans borne et le retard s accumule.
 *
 * L audio n est jamais sacrifie : une coupure de son s entend immediatement,
 * alors qu une image manquante passe inapercue.
 */
class FrameSink(
    private val writer: FrameWriter,
    private val videoCapacityBytes: Int = 768 * 1024,
    private val audioCapacityPackets: Int = 200,
    private val onVideoDropped: () -> Unit = {},
    private val onError: (Throwable) -> Unit,
) : FrameOut {

    private class Packet(
        val type: Byte,
        val flags: Int,
        val ptsUs: Long,
        val data: ByteArray,
        val length: Int,
    )

    private val lock = Object()
    private val videoQueue = ArrayDeque<Packet>()
    private val audioQueue = ArrayDeque<Packet>()
    private var videoBytes = 0

    private val sentBytes = AtomicLong()
    private val droppedFrames = AtomicLong()

    private var worker: Thread? = null

    @Volatile
    private var running = false

    fun start() {
        running = true
        worker = thread(name = "felcast-sink") {
            try {
                while (running) {
                    val p = take() ?: continue
                    writer.write(p.type, p.flags, p.ptsUs, p.data, 0, p.length)
                    sentBytes.addAndGet(p.length.toLong())
                }
            } catch (t: Throwable) {
                if (running) {
                    running = false
                    Log.e(TAG, "ecriture interrompue", t)
                    onError(t)
                }
            }
        }
    }

    /** L audio passe devant : il est petit et une coupure s entend. */
    private fun take(): Packet? = synchronized(lock) {
        while (running && audioQueue.isEmpty() && videoQueue.isEmpty()) {
            lock.wait(200)
        }
        if (!running) return null
        audioQueue.pollFirst()?.let { return it }
        videoQueue.pollFirst()?.also { videoBytes -= it.length }
    }

    override fun write(type: Byte, flags: Int, ptsUs: Long, payload: ByteBuffer?) {
        val len = payload?.remaining() ?: 0
        val data = ByteArray(len)
        if (len > 0) payload!!.get(data, 0, len)
        enqueue(Packet(type, flags, ptsUs, data, len))
    }

    override fun write(type: Byte, flags: Int, ptsUs: Long, payload: ByteArray, offset: Int, len: Int) {
        enqueue(Packet(type, flags, ptsUs, payload.copyOfRange(offset, offset + len), len))
    }

    override fun writeEmpty(type: Byte) = enqueue(Packet(type, 0, 0L, ByteArray(0), 0))

    private fun enqueue(p: Packet) {
        if (!running) return
        var dropped = false
        synchronized(lock) {
            if (p.type == Protocol.T_AUDIO || p.type == Protocol.T_AUDIO_CONFIG) {
                if (audioQueue.size >= audioCapacityPackets) {
                    audioQueue.pollFirst()
                    droppedFrames.incrementAndGet()
                }
                audioQueue.addLast(p)
            } else {
                videoQueue.addLast(p)
                videoBytes += p.length
                dropped = trimVideo()
            }
            lock.notifyAll()
        }
        // Hors du verrou : le rappel reconfigure l encodeur.
        if (dropped) onVideoDropped()
    }

    /**
     * Ramene la file video sous sa borne en jetant les images intermediaires
     * les plus anciennes.
     *
     * On epargne les images de reference et les trames de configuration : sans
     * elles le decodeur ne peut plus rien afficher jusqu a la suivante.
     */
    private fun trimVideo(): Boolean {
        var dropped = false
        while (videoBytes > videoCapacityBytes) {
            val victim = videoQueue.firstOrNull { it.type == Protocol.T_VIDEO && it.flags and Protocol.F_KEYFRAME == 0 }
                ?: break
            videoQueue.remove(victim)
            videoBytes -= victim.length
            droppedFrames.incrementAndGet()
            dropped = true
        }
        return dropped
    }

    /** Octets reellement remis au socket depuis le dernier appel. */
    fun drainSentBytes(): Long = sentBytes.getAndSet(0)

    fun drainDropped(): Long = droppedFrames.getAndSet(0)

    /** Remplissage de la file video, de 0 a 1. */
    fun pressure(): Double = synchronized(lock) {
        videoBytes.toDouble() / videoCapacityBytes
    }

    fun stop() {
        running = false
        synchronized(lock) { lock.notifyAll() }
        worker?.join(500)
        synchronized(lock) {
            videoQueue.clear()
            audioQueue.clear()
            videoBytes = 0
        }
        worker = null
    }
}
