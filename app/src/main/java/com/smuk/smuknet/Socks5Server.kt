package com.smuk.smuknet

import android.net.Network
import android.os.Process
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.ConnectException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class Stats {
    val down = AtomicLong()
    val up = AtomicLong()
    val conns = AtomicInteger()
    @Volatile var lastActivity = 0L
    fun touch() {
        lastActivity = System.currentTimeMillis()
    }
}

/**
 * SOCKS5 server with CONNECT (TCP) and UDP ASSOCIATE (UDP — what games need).
 * Every outgoing socket is bound to the phone's mobile-data network, so the
 * traffic leaves from this app like normal phone traffic.
 */
/** One device using the connection (by its IP on the SmukNet Wi-Fi). */
class ClientInfo(val ip: String) {
    val bytes = AtomicLong()
    val conns = AtomicInteger()
    @Volatile var lastSeen = System.currentTimeMillis()
    val sockets: MutableSet<Socket> = ConcurrentHashMap.newKeySet()
}

/** Devices seen this session + the ones that were kicked (they get no internet until unblocked). */
class Clients {
    val map = ConcurrentHashMap<String, ClientInfo>()
    val blocked: MutableSet<String> = ConcurrentHashMap.newKeySet()

    fun of(ip: String): ClientInfo = map.computeIfAbsent(ip) { ClientInfo(it) }

    fun kick(ip: String) {
        blocked += ip
        map[ip]?.sockets?.forEach { try { it.close() } catch (_: Exception) {} }
    }

    fun unblock(ip: String) {
        blocked -= ip
    }

    /** Close every open connection (the internet side closes with it). Used when sharing stops. */
    fun closeAll() {
        map.values.forEach { ci -> ci.sockets.forEach { try { it.close() } catch (_: Exception) {} } }
    }

    fun clear() {
        map.clear()
        blocked.clear()
    }
}

class Socks5Server(
    private val bindAddr: InetAddress,
    private val port: Int,
    private val net: () -> Network?,
    private val stats: Stats,
    private val clients: Clients,
) {
    private var server: ServerSocket? = null
    @Volatile private var running = false
    private val dnsCache = ConcurrentHashMap<String, Pair<Long, InetAddress>>()

    fun start() {
        val s = ServerSocket()
        s.reuseAddress = true
        s.bind(InetSocketAddress(bindAddr, port), 256)
        server = s
        running = true
        thread(name = "socks-accept", isDaemon = true) {
            while (running) {
                val c = try {
                    s.accept()
                } catch (e: IOException) {
                    break
                }
                val ip = c.inetAddress?.hostAddress ?: ""
                if (ip in clients.blocked) { // kicked device: no internet
                    try { c.close() } catch (_: IOException) {}
                    continue
                }
                thread(isDaemon = true) { handle(c, clients.of(ip)) }
            }
        }
    }

    fun stop() {
        running = false
        try {
            server?.close()
        } catch (_: IOException) {
        }
    }

    private fun resolve(name: String): InetAddress {
        if (AdBlock.isBlocked(name)) throw IOException("ad blocked")
        val now = System.currentTimeMillis()
        dnsCache[name]?.let { if (it.first > now) return it.second }
        val n = net()
        val a = if (n != null) n.getAllByName(name).first() else InetAddress.getByName(name)
        if (dnsCache.size > 2000) dnsCache.clear()
        dnsCache[name] = Pair(now + 120_000, a)
        return a
    }

    private fun readAddr(inp: DataInputStream): InetAddress = when (inp.readUnsignedByte()) {
        1 -> InetAddress.getByAddress(ByteArray(4).also { inp.readFully(it) })
        4 -> InetAddress.getByAddress(ByteArray(16).also { inp.readFully(it) })
        3 -> {
            val b = ByteArray(inp.readUnsignedByte())
            inp.readFully(b)
            resolve(String(b))
        }
        else -> throw IOException("bad address type")
    }

    private fun reply(out: OutputStream, rep: Int, bound: InetSocketAddress?) {
        val a = (bound?.address as? Inet4Address)?.address ?: byteArrayOf(0, 0, 0, 0)
        val p = bound?.port ?: 0
        out.write(byteArrayOf(5, rep.toByte(), 0, 1) + a + byteArrayOf((p shr 8).toByte(), p.toByte()))
        out.flush()
    }

    private fun handle(c: Socket, ci: ClientInfo) {
        stats.conns.incrementAndGet()
        ci.conns.incrementAndGet()
        ci.sockets += c
        ci.lastSeen = System.currentTimeMillis()
        try {
            c.tcpNoDelay = true
            c.soTimeout = 30_000
            val inp = DataInputStream(BufferedInputStream(c.getInputStream(), 65536))
            val out = c.getOutputStream()
            if (inp.readUnsignedByte() != 5) return
            val nMethods = inp.readUnsignedByte()
            inp.readFully(ByteArray(nMethods))
            out.write(byteArrayOf(5, 0))
            out.flush()
            if (inp.readUnsignedByte() != 5) return
            val cmd = inp.readUnsignedByte()
            inp.readUnsignedByte()
            val host = readAddr(inp)
            val dport = inp.readUnsignedShort()
            when (cmd) {
                1 -> connect(c, inp, out, host, dport, ci)
                3 -> udpAssociate(c, inp, out, ci)
                else -> reply(out, 7, null)
            }
        } catch (_: Exception) {
        } finally {
            stats.conns.decrementAndGet()
            ci.conns.decrementAndGet()
            ci.sockets -= c
            try {
                c.close()
            } catch (_: IOException) {
            }
        }
    }

    private fun pump(i: InputStream, o: OutputStream, counter: AtomicLong, ci: ClientInfo): Boolean {
        val buf = ByteArray(65536)
        return try {
            while (true) {
                val n = i.read(buf)
                if (n < 0) break
                o.write(buf, 0, n)
                counter.addAndGet(n.toLong())
                ci.bytes.addAndGet(n.toLong())
                ci.lastSeen = System.currentTimeMillis()
                stats.touch()
            }
            true
        } catch (_: IOException) {
            false
        }
    }

    private fun connect(c: Socket, inp: InputStream, out: OutputStream, host: InetAddress, port: Int, ci: ClientInfo) {
        if (AdBlock.blocksPort(port)) { // encrypted DNS would skip the ad blocker
            reply(out, 2, null)
            return
        }
        val r = Socket()
        try {
            net()?.bindSocket(r)
            r.tcpNoDelay = true
            r.connect(InetSocketAddress(host, port), 15_000)
        } catch (e: Exception) {
            reply(out, if (e is ConnectException) 5 else 4, null)
            try {
                r.close()
            } catch (_: IOException) {
            }
            return
        }
        reply(out, 0, r.localSocketAddress as? InetSocketAddress)
        c.soTimeout = 0
        stats.touch()
        val back = thread(isDaemon = true) {
            if (pump(r.getInputStream(), out, stats.down, ci)) {
                try { c.shutdownOutput() } catch (_: Exception) {}
            } else {
                try { c.close() } catch (_: Exception) {}
                try { r.close() } catch (_: Exception) {}
            }
        }
        if (pump(inp, r.getOutputStream(), stats.up, ci)) {
            try { r.shutdownOutput() } catch (_: Exception) {}
        } else {
            try { r.close() } catch (_: Exception) {}
        }
        back.join()
        try { r.close() } catch (_: Exception) {}
    }

    /** UDP relay threads run at the same priority Android gives audio, so they're never kept waiting. */
    private fun urgent() {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        } catch (_: Throwable) {
        }
    }

    private fun udpAssociate(c: Socket, inp: InputStream, out: OutputStream, ci: ClientInfo) {
        val local = c.localAddress
        val relay = DatagramSocket(InetSocketAddress(local, 0))
        // Game packets ride Wi-Fi's "voice" queue (DSCP EF → WMM AC_VO): they skip ahead
        // of downloads instead of waiting behind them.
        try { relay.trafficClass = 0xB8 } catch (_: Exception) {}
        try { relay.receiveBufferSize = 1 shl 20; relay.sendBufferSize = 1 shl 20 } catch (_: Exception) {}
        val ext = DatagramSocket()
        try { ext.receiveBufferSize = 1 shl 20; ext.sendBufferSize = 1 shl 20 } catch (_: Exception) {}
        try {
            net()?.bindSocket(ext)
        } catch (_: Exception) {
        }
        reply(out, 0, InetSocketAddress(local, relay.localPort))
        c.soTimeout = 0
        val clientRef = AtomicReference<SocketAddress?>()
        val peerHost = c.inetAddress

        // laptop -> internet
        val t1 = thread(isDaemon = true) {
            urgent()
            val buf = ByteArray(65535)
            val pkt = DatagramPacket(buf, buf.size)
            try {
                while (true) {
                    pkt.setData(buf)
                    relay.receive(pkt)
                    if (pkt.address != peerHost) continue
                    clientRef.set(pkt.socketAddress)
                    val d = pkt.data
                    var off = pkt.offset
                    val end = off + pkt.length
                    if (pkt.length < 10 || d[off + 2].toInt() != 0) continue // fragments not supported
                    off += 3
                    val dst: InetAddress = when (d[off].toInt()) {
                        1 -> {
                            val a = InetAddress.getByAddress(d.copyOfRange(off + 1, off + 5))
                            off += 5
                            a
                        }
                        4 -> {
                            val a = InetAddress.getByAddress(d.copyOfRange(off + 1, off + 17))
                            off += 17
                            a
                        }
                        3 -> {
                            val l = d[off + 1].toInt() and 0xff
                            val name = String(d, off + 2, l)
                            off += 2 + l
                            try { resolve(name) } catch (_: Exception) { continue }
                        }
                        else -> continue
                    }
                    if (end - off < 2) continue
                    val port = ((d[off].toInt() and 0xff) shl 8) or (d[off + 1].toInt() and 0xff)
                    off += 2
                    if (port == 53) {
                        val blockedAnswer = AdBlock.answer(d, off, end - off)
                        if (blockedAnswer != null) { // ad domain: answer "no such domain" ourselves
                            val hdr = (if (dst is Inet4Address) byteArrayOf(0, 0, 0, 1) else byteArrayOf(0, 0, 0, 4)) +
                                dst.address + byteArrayOf(0, 53)
                            try { relay.send(DatagramPacket(hdr + blockedAnswer, hdr.size + blockedAnswer.size, pkt.socketAddress)) } catch (_: IOException) {}
                            continue
                        }
                    } else if (AdBlock.blocksPort(port)) continue
                    try {
                        ext.send(DatagramPacket(d, off, end - off, dst, port))
                    } catch (e: IOException) {
                        if (ext.isClosed) break
                        continue
                    }
                    stats.up.addAndGet((end - off).toLong())
                    ci.bytes.addAndGet((end - off).toLong())
                    ci.lastSeen = System.currentTimeMillis()
                    stats.touch()
                }
            } catch (_: IOException) {
            }
        }

        // internet -> laptop
        val t2 = thread(isDaemon = true) {
            urgent()
            val head = 22
            val buf = ByteArray(65535 + head)
            val pkt = DatagramPacket(buf, head, 65535)
            try {
                while (true) {
                    pkt.setData(buf, head, 65535)
                    ext.receive(pkt)
                    val cl = clientRef.get() ?: continue
                    val a = pkt.address
                    val n = pkt.length
                    val hdr = if (a is Inet4Address) byteArrayOf(0, 0, 0, 1) + a.address
                    else byteArrayOf(0, 0, 0, 4) + a.address
                    val hl = hdr.size + 2
                    val start = head - hl
                    System.arraycopy(hdr, 0, buf, start, hdr.size)
                    buf[start + hdr.size] = (pkt.port shr 8).toByte()
                    buf[start + hdr.size + 1] = pkt.port.toByte()
                    relay.send(DatagramPacket(buf, start, hl + n, cl))
                    stats.down.addAndGet(n.toLong())
                    ci.bytes.addAndGet(n.toLong())
                    ci.lastSeen = System.currentTimeMillis()
                    stats.touch()
                }
            } catch (_: IOException) {
            }
        }

        // the association lives as long as the TCP control connection
        try {
            while (inp.read() >= 0) { /* ignore */ }
        } catch (_: IOException) {
        }
        relay.close()
        ext.close()
        t1.join(1000)
        t2.join(1000)
    }
}
