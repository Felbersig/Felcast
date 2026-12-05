package com.felcast.common

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer

/** Trame reutilisable, pour eviter d'allouer a chaque image. */
class Frame {
    var type: Byte = 0
    var flags: Int = 0
    var ptsUs: Long = 0
    var length: Int = 0
    var data: ByteArray = ByteArray(256 * 1024)

    val isKeyframe: Boolean get() = flags and Protocol.F_KEYFRAME != 0

    internal fun ensure(capacity: Int) {
        if (data.size < capacity) {
            var n = data.size
            while (n < capacity) n = n shl 1
            data = ByteArray(n)
        }
    }
}

/**
 * Ecrit les trames sur le tuyau AOA.
 *
 * Les fils video et audio partagent la meme sortie, les ecritures sont donc
 * serialisees : une trame ne doit jamais etre entrelacee avec une autre.
 */
class FrameWriter(private val out: OutputStream) : FrameOut {
    private val header = ByteArray(Protocol.HEADER_SIZE)
    private var scratch = ByteArray(256 * 1024)

    private fun fillHeader(type: Byte, flags: Int, ptsUs: Long, length: Int) {
        putInt(header, 0, Protocol.MAGIC)
        header[4] = type
        header[5] = flags.toByte()
        header[6] = 0
        header[7] = 0
        putInt(header, 8, length)
        putLong(header, 12, ptsUs)
    }

    @Synchronized
    @Throws(IOException::class)
    override fun write(type: Byte, flags: Int, ptsUs: Long, payload: ByteBuffer?) {
        val len = payload?.remaining() ?: 0
        require(len <= Protocol.MAX_PAYLOAD) { "charge utile trop grande : $len" }
        fillHeader(type, flags, ptsUs, len)
        out.write(header)
        if (len > 0) {
            if (scratch.size < len) scratch = ByteArray(len)
            payload!!.get(scratch, 0, len)
            out.write(scratch, 0, len)
        }
        out.flush()
    }

    @Synchronized
    @Throws(IOException::class)
    override fun write(type: Byte, flags: Int, ptsUs: Long, payload: ByteArray, offset: Int, len: Int) {
        require(len <= Protocol.MAX_PAYLOAD) { "charge utile trop grande : $len" }
        fillHeader(type, flags, ptsUs, len)
        out.write(header)
        if (len > 0) out.write(payload, offset, len)
        out.flush()
    }

    @Throws(IOException::class)
    override fun writeEmpty(type: Byte) = write(type, 0, 0L, null)
}

/** Lit les trames depuis le tuyau AOA, avec resynchronisation sur le magic. */
class FrameReader(private val inp: InputStream) {
    private val header = ByteArray(Protocol.HEADER_SIZE)

    /** Renvoie false quand le flux est termine. */
    @Throws(IOException::class)
    fun read(frame: Frame): Boolean {
        if (!readFully(header, 0, Protocol.HEADER_SIZE)) return false

        // Un tuyau bulk peut se desynchroniser : on rebalaye jusqu'au prochain magic.
        while (getInt(header, 0) != Protocol.MAGIC) {
            System.arraycopy(header, 1, header, 0, Protocol.HEADER_SIZE - 1)
            val b = inp.read()
            if (b < 0) return false
            header[Protocol.HEADER_SIZE - 1] = b.toByte()
        }

        frame.type = header[4]
        frame.flags = header[5].toInt() and 0xFF
        val len = getInt(header, 8)
        if (len < 0 || len > Protocol.MAX_PAYLOAD) {
            throw IOException("taille de trame invalide : $len")
        }
        frame.ptsUs = getLong(header, 12)
        frame.length = len
        if (len > 0) {
            frame.ensure(len)
            if (!readFully(frame.data, 0, len)) return false
        }
        return true
    }

    private fun readFully(dst: ByteArray, offset: Int, len: Int): Boolean {
        var read = 0
        while (read < len) {
            val n = inp.read(dst, offset + read, len - read)
            if (n < 0) return false
            read += n
        }
        return true
    }
}

internal fun putInt(a: ByteArray, o: Int, v: Int) {
    a[o] = (v ushr 24).toByte()
    a[o + 1] = (v ushr 16).toByte()
    a[o + 2] = (v ushr 8).toByte()
    a[o + 3] = v.toByte()
}

internal fun putLong(a: ByteArray, o: Int, v: Long) {
    putInt(a, o, (v ushr 32).toInt())
    putInt(a, o + 4, v.toInt())
}

internal fun getInt(a: ByteArray, o: Int): Int =
    ((a[o].toInt() and 0xFF) shl 24) or
        ((a[o + 1].toInt() and 0xFF) shl 16) or
        ((a[o + 2].toInt() and 0xFF) shl 8) or
        (a[o + 3].toInt() and 0xFF)

internal fun getLong(a: ByteArray, o: Int): Long =
    ((getInt(a, o).toLong() and 0xFFFFFFFFL) shl 32) or
        (getInt(a, o + 4).toLong() and 0xFFFFFFFFL)
