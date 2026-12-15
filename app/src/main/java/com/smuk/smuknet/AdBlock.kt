package com.smuk.smuknet

import android.content.Context
import android.net.Network
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * Ad blocker for everything shared through SmukNet: ad/tracker domains get "no such domain"
 * instead of an address, so the ad never downloads (saves data too). Works on DNS, so it
 * can't strip ads served from the same domain as the content (YouTube, Twitch, etc).
 */
object AdBlock {
    /** HaGeZi Multi PRO: ~230k ad/tracker domains from sources all over the world, not just English sites. */
    private const val LIST_ID = "hagezi-pro"
    private val LIST_URLS = listOf(
        "https://raw.githubusercontent.com/hagezi/dns-blocklists/main/wildcard/pro-onlydomains.txt",
        "https://cdn.jsdelivr.net/gh/hagezi/dns-blocklists@latest/wildcard/pro-onlydomains.txt",
    )
    private const val FILE = "adblock.txt"
    private const val WEEK = 7L * 24 * 3600 * 1000

    /** Browsers' own encrypted DNS would skip the blocker; blocking these makes them fall back. */
    private val ENCRYPTED_DNS = setOf(
        "use-application-dns.net", // Firefox: "don't turn on DNS-over-HTTPS here"
        "cloudflare-dns.com", "dns.google", "dns.quad9.net", "doh.opendns.com",
        "dns.nextdns.io", "doh.cleanbrowsing.org", "dns.adguard-dns.com",
    )

    @Volatile private var domains: Set<String> = emptySet()
    @Volatile var updating = false
        private set
    @Volatile var lastError = ""
        private set
    /** Blocked lookups since sharing started. */
    val blocked = AtomicLong()

    fun enabled(c: Context) = TetherService.prefs(c).getBoolean("adblock", false)
    fun count() = domains.size
    fun listAge(c: Context): Long {
        val f = File(c.filesDir, FILE)
        return if (f.exists()) System.currentTimeMillis() - f.lastModified() else -1
    }

    @Volatile private var on = false

    /** Load the saved list; download it (over mobile data) if missing or a week old. */
    fun start(c: Context, net: () -> Network?) {
        on = enabled(c)
        blocked.set(0)
        if (!on) return
        val app = c.applicationContext
        thread(name = "adblock-load", isDaemon = true) {
            if (domains.isEmpty()) load(app)
            val age = listAge(app)
            val oldList = TetherService.prefs(app).getString("adblock_list", "") != LIST_ID
            if (age < 0 || age > WEEK || oldList) {
                // mobile data may take a moment to come up
                for (i in 0 until 10) { if (net() != null) break; Thread.sleep(1000) }
                update(app, net())
            }
        }
    }

    fun setEnabled(c: Context, v: Boolean, net: Network?) {
        TetherService.prefs(c).edit().putBoolean("adblock", v).apply()
        on = v
        if (v && domains.isEmpty()) {
            val app = c.applicationContext
            thread(name = "adblock-load", isDaemon = true) {
                load(app)
                if (domains.isEmpty()) update(app, net)
            }
        }
    }

    private fun load(c: Context) {
        val f = File(c.filesDir, FILE)
        if (!f.exists()) return
        val set = HashSet<String>(200_000)
        f.forEachLine { l -> if (l.isNotBlank()) set += l }
        domains = set
    }

    /** Download a fresh list. net = mobile data network (null = whatever the phone has). */
    fun update(c: Context, net: Network?): Boolean {
        if (updating) return false
        updating = true
        lastError = ""
        try {
            var set: HashSet<String>? = null
            for (u in LIST_URLS) {
                set = try { download(u, net) } catch (e: Exception) { lastError = e.message ?: "download failed"; null }
                if (set != null && set.size >= 1000) break
            }
            if (set == null || set.size < 1000) throw IllegalStateException(lastError.ifEmpty { "list looked broken" })
            lastError = ""
            val tmp = File(c.filesDir, "$FILE.tmp")
            tmp.bufferedWriter().use { w -> set.forEach { w.write(it); w.write("\n") } }
            tmp.renameTo(File(c.filesDir, FILE))
            domains = set
            TetherService.prefs(c).edit().putString("adblock_list", LIST_ID).apply()
            return true
        } catch (e: Exception) {
            lastError = e.message ?: "download failed"
            return false
        } finally {
            updating = false
        }
    }

    private fun download(u: String, net: Network?): HashSet<String> {
        val url = URL(u)
        val conn = (net?.openConnection(url) ?: url.openConnection()) as HttpURLConnection
        conn.connectTimeout = 15_000
        conn.readTimeout = 30_000
        val set = HashSet<String>(300_000)
        try {
            conn.inputStream.bufferedReader().useLines { lines ->
                for (raw in lines) {
                    // "ads.example.com" (also accepts hosts-file lines "0.0.0.0 ads.example.com")
                    var d = raw.substringBefore('#').trim().lowercase()
                    if (d.startsWith("0.0.0.0 ") || d.startsWith("127.0.0.1 ")) d = d.substringAfter(' ').trim()
                    d = d.removePrefix("*.")
                    if (d.isEmpty() || ' ' in d || '.' !in d) continue
                    set += d
                }
            }
        } finally {
            conn.disconnect()
        }
        return set
    }

    /** True if this name (or a parent domain of it) is an ad/tracker domain. */
    fun isBlocked(name: String): Boolean {
        if (!on) return false
        var n = name.trimEnd('.').lowercase()
        val list = domains
        while (true) {
            if (n in list || n in ENCRYPTED_DNS) {
                blocked.incrementAndGet()
                return true
            }
            val dot = n.indexOf('.')
            if (dot < 0) return false
            n = n.substring(dot + 1)
        }
    }

    /** Encrypted DNS port: blocked while the ad blocker is on so phones fall back to plain DNS. */
    fun blocksPort(port: Int) = on && port == 853

    /**
     * If this DNS query asks for a blocked name, the "no such domain" answer to send back
     * instead of forwarding it; otherwise null.
     */
    fun answer(q: ByteArray, off: Int = 0, len: Int = q.size - off): ByteArray? {
        if (!on || len < 17) return null
        var i = off + 12
        val end = off + len
        val sb = StringBuilder()
        while (i < end) {
            val l = q[i].toInt() and 0xff
            if (l == 0) break
            if (l and 0xC0 != 0 || i + 1 + l > end) return null
            if (sb.isNotEmpty()) sb.append('.')
            for (k in 1..l) sb.append((q[i + k].toInt() and 0xff).toChar())
            i += 1 + l
        }
        val qEnd = i + 5 // zero byte + type + class
        if (qEnd > end || sb.isEmpty()) return null
        if (!isBlocked(sb.toString())) return null
        val r = ByteArray(qEnd - off)
        System.arraycopy(q, off, r, 0, r.size)
        r[2] = (0x80 or (q[off + 2].toInt() and 0x01)).toByte() // response, keep "recursion desired"
        r[3] = 0x83.toByte() // recursion available, NXDOMAIN
        r[4] = 0; r[5] = 1   // 1 question
        for (k in 6..11) r[k] = 0
        return r
    }
}
