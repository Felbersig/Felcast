package com.felcast.common

import android.util.Log
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

private const val TAG = "FelcastNet"

/** Transport adosse a un socket TCP. */
class SocketTransport(private val socket: Socket) : Transport {

    override val input: InputStream = BufferedInputStream(socket.getInputStream(), 256 * 1024)
    override val output: OutputStream = BufferedOutputStream(socket.getOutputStream(), 512 * 1024)
    override val description: String = "Wi-Fi ${socket.inetAddress.hostAddress}"

    override fun close() {
        runCatching { socket.shutdownInput() }
        runCatching { socket.shutdownOutput() }
        runCatching { socket.close() }
    }
}

/**
 * Cote projecteur : annonce sa presence en UDP et attend une connexion TCP.
 *
 * La decouverte evite d avoir a saisir une adresse IP sur une telecommande.
 */
class NetworkServer(private val label: String) : Closeable {

    private var serverSocket: ServerSocket? = null
    private var discovery: DatagramSocket? = null
    private var responder: Thread? = null

    @Volatile
    private var running = false

    fun start() {
        serverSocket = ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(Net.DATA_PORT))
        }
        running = true
        responder = thread(name = "felcast-discovery") { respondToProbes() }
        Log.i(TAG, "receveur en ecoute sur le port ${Net.DATA_PORT}")
    }

    /** Bloque jusqu a ce qu un emetteur se connecte. */
    fun accept(): Transport {
        val server = serverSocket ?: throw IllegalStateException("serveur non demarre")
        val s = server.accept()
        s.tcpNoDelay = true
        runCatching { s.receiveBufferSize = Net.SOCKET_BUFFER }
        Log.i(TAG, "emetteur connecte depuis ${s.inetAddress.hostAddress}")
        return SocketTransport(s)
    }

    private fun respondToProbes() {
        try {
            val sock = DatagramSocket(null).apply {
                reuseAddress = true
                bind(InetSocketAddress(Net.DISCOVERY_PORT))
            }
            discovery = sock
            val buf = ByteArray(256)
            while (running) {
                val packet = DatagramPacket(buf, buf.size)
                sock.receive(packet)
                val msg = String(packet.data, 0, packet.length, Charsets.UTF_8).trim()
                if (msg != Net.PROBE) continue
                val reply = (Net.REPLY_PREFIX + label).toByteArray(Charsets.UTF_8)
                sock.send(DatagramPacket(reply, reply.size, packet.address, packet.port))
                Log.i(TAG, "sonde recue de ${packet.address.hostAddress}, reponse envoyee")
            }
        } catch (t: Throwable) {
            if (running) Log.w(TAG, "service de decouverte interrompu", t)
        }
    }

    override fun close() {
        running = false
        runCatching { discovery?.close() }
        runCatching { serverSocket?.close() }
        responder = null
        discovery = null
        serverSocket = null
    }
}

/** Receveur repere sur le reseau local. */
data class DiscoveredReceiver(val address: InetAddress, val label: String)

/** Cote telephone : trouve le projecteur puis ouvre le flux. */
object NetworkClient {

    /**
     * Diffuse une sonde et renvoie le premier receveur qui repond.
     *
     * On arrose l adresse de diffusion limitee et celle du sous-reseau : selon
     * les routeurs et les points d acces, l une des deux seulement passe.
     */
    fun discover(timeoutMs: Int = Net.DISCOVERY_TIMEOUT_MS): DiscoveredReceiver? {
        DatagramSocket().use { sock ->
            sock.broadcast = true
            sock.soTimeout = 500

            val probe = Net.PROBE.toByteArray(Charsets.UTF_8)
            val targets = broadcastTargets()
            val deadline = System.currentTimeMillis() + timeoutMs

            while (System.currentTimeMillis() < deadline) {
                for (target in targets) {
                    runCatching {
                        sock.send(DatagramPacket(probe, probe.size, target, Net.DISCOVERY_PORT))
                    }
                }
                val buf = ByteArray(256)
                val packet = DatagramPacket(buf, buf.size)
                try {
                    sock.receive(packet)
                    val msg = String(packet.data, 0, packet.length, Charsets.UTF_8).trim()
                    if (msg.startsWith(Net.REPLY_PREFIX)) {
                        val label = msg.removePrefix(Net.REPLY_PREFIX)
                        Log.i(TAG, "receveur trouve : $label sur ${packet.address.hostAddress}")
                        return DiscoveredReceiver(packet.address, label)
                    }
                } catch (_: java.net.SocketTimeoutException) {
                    // On repart pour un tour de diffusion.
                }
            }
        }
        Log.w(TAG, "aucun receveur trouve")
        return null
    }

    fun connect(host: InetAddress): Transport {
        val s = Socket()
        s.connect(InetSocketAddress(host, Net.DATA_PORT), Net.CONNECT_TIMEOUT_MS)
        s.tcpNoDelay = true
        runCatching { s.sendBufferSize = Net.SOCKET_BUFFER }
        Log.i(TAG, "connecte a ${host.hostAddress}:${Net.DATA_PORT}")
        return SocketTransport(s)
    }

    fun connect(host: String): Transport = connect(InetAddress.getByName(host))

    private fun broadcastTargets(): List<InetAddress> {
        val list = mutableListOf<InetAddress>()
        runCatching { list.add(InetAddress.getByName("255.255.255.255")) }
        runCatching {
            java.net.NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { it.interfaceAddresses }
                .mapNotNull { it.broadcast }
                .forEach { list.add(it) }
        }
        return list.distinct()
    }
}
