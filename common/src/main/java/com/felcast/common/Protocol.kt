package com.felcast.common

/**
 * Trames echangees sur le tuyau bulk AOA.
 *
 * En-tete de 20 octets, big-endian :
 *   0  u32  magic "FELC"
 *   4  u8   type
 *   5  u8   flags
 *   6  u16  reserve
 *   8  u32  taille de la charge utile
 *   12 i64  pts en microsecondes (horloge monotone de l'emetteur)
 *   20 ...  charge utile
 */
object Protocol {
    const val MAGIC = 0x46454C43
    const val HEADER_SIZE = 20
    const val VERSION = 1

    const val T_HELLO: Byte = 0x10
    const val T_HELLO_ACK: Byte = 0x11
    const val T_VIDEO_CONFIG: Byte = 0x20
    const val T_VIDEO: Byte = 0x21
    const val T_AUDIO_CONFIG: Byte = 0x30
    const val T_AUDIO: Byte = 0x31
    const val T_PING: Byte = 0x40
    const val T_BYE: Byte = 0x41

    /** Trame video de reference (IDR). */
    const val F_KEYFRAME = 0x01

    /** Charge utile maximale acceptee, garde-fou contre une desynchronisation du flux. */
    const val MAX_PAYLOAD = 8 * 1024 * 1024

    fun typeName(t: Byte): String = when (t) {
        T_HELLO -> "HELLO"
        T_HELLO_ACK -> "HELLO_ACK"
        T_VIDEO_CONFIG -> "VIDEO_CONFIG"
        T_VIDEO -> "VIDEO"
        T_AUDIO_CONFIG -> "AUDIO_CONFIG"
        T_AUDIO -> "AUDIO"
        T_PING -> "PING"
        T_BYE -> "BYE"
        else -> "UNKNOWN(0x%02X)".format(t)
    }
}

/** Parametres du flux, negocies dans la trame HELLO. */
data class StreamConfig(
    val version: Int = Protocol.VERSION,
    val videoMime: String,
    val width: Int,
    val height: Int,
    val frameRate: Int,
    val bitRate: Int,
    val sampleRate: Int,
    val channelCount: Int,
) {
    fun encode(): ByteArray = buildString {
        append(version).append('\n')
        append(videoMime).append('\n')
        append(width).append('\n')
        append(height).append('\n')
        append(frameRate).append('\n')
        append(bitRate).append('\n')
        append(sampleRate).append('\n')
        append(channelCount).append('\n')
    }.toByteArray(Charsets.UTF_8)

    companion object {
        fun decode(bytes: ByteArray, length: Int): StreamConfig {
            val parts = String(bytes, 0, length, Charsets.UTF_8).trim().split('\n')
            require(parts.size >= 8) { "HELLO malforme : ${parts.size} champs" }
            return StreamConfig(
                version = parts[0].trim().toInt(),
                videoMime = parts[1].trim(),
                width = parts[2].trim().toInt(),
                height = parts[3].trim().toInt(),
                frameRate = parts[4].trim().toInt(),
                bitRate = parts[5].trim().toInt(),
                sampleRate = parts[6].trim().toInt(),
                channelCount = parts[7].trim().toInt(),
            )
        }
    }
}
