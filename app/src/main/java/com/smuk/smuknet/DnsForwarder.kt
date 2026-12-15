package com.smuk.smuknet

import android.net.Network
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/** Plain DNS on the phone's Wi-Fi Direct address; answers come from mobile data. */
class DnsForwarder(
    private val bindAddr: InetAddress,
    private val port: Int,
    private val net: () -> Network?,
) {
    private var sock: DatagramSocket? = null
    private val pool = Executors.newCachedThreadPool()
    private val upstream = listOf(InetAddress.getByName("1.1.1.1"), InetAddress.getByName("8.8.8.8"))

    fun start() {
        val s = DatagramSocket(null as java.net.SocketAddress?)
        s.reuseAddress = true
        s.bind(InetSocketAddress(bindAddr, port))
        sock = s
        thread(name = "dns", isDaemon = true) {
            val buf = ByteArray(4096)
            while (true) {
                val p = DatagramPacket(buf, buf.size)
                try {
                    s.receive(p)
                } catch (e: IOException) {
                    break
                }
                val q = p.data.copyOfRange(p.offset, p.offset + p.length)
                val from = p.socketAddress
                pool.execute {
                    val r = query(q)
                    if (r != null) try {
                        s.send(DatagramPacket(r, r.size, from))
                    } catch (_: IOException) {
                    }
                }
            }
        }
    }

    fun query(q: ByteArray): ByteArray? {
        AdBlock.answer(q)?.let { return it }
        for (server in upstream) {
            try {
                DatagramSocket().use { u ->
                    net()?.bindSocket(u)
                    u.soTimeout = 3000
                    u.send(DatagramPacket(q, q.size, server, 53))
                    val buf = ByteArray(4096)
                    val p = DatagramPacket(buf, buf.size)
                    u.receive(p)
                    return buf.copyOf(p.length)
                }
            } catch (_: Exception) {
            }
        }
        return null
    }

    fun stop() {
        sock?.close()
        pool.shutdownNow()
    }
}
