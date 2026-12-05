package com.felcast.common

import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream

/**
 * Canal bidirectionnel entre l emetteur et le receveur.
 *
 * Le reste du code ignore par ou passent les octets : seul le transport change
 * entre un socket TCP et un tuyau USB, tout le protocole est commun.
 */
interface Transport : Closeable {
    val input: InputStream
    val output: OutputStream

    /** Libelle affiche a l utilisateur, par exemple "Wi-Fi 192.168.1.50". */
    val description: String
}

/** Ports et messages de la decouverte automatique sur le reseau local. */
object Net {
    /** Datagrammes de decouverte : l emetteur crie, le receveur repond. */
    const val DISCOVERY_PORT = 47345

    /** Flux video et audio. */
    const val DATA_PORT = 47346

    const val PROBE = "FELCAST-PROBE-1"
    const val REPLY_PREFIX = "FELCAST-HERE-1:"

    /**
     * Volontairement petit.
     *
     * Un gros tampon noyau absorbe la congestion sans que l emetteur le voie :
     * le retard s accumule alors hors de portee du regulateur. Un tampon reduit
     * fait remonter la contre-pression tout de suite.
     */
    const val SOCKET_BUFFER = 256 * 1024

    const val DISCOVERY_TIMEOUT_MS = 4000
    const val CONNECT_TIMEOUT_MS = 5000
}
