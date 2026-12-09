package com.smuk.smuknet

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Color
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter

/**
 * QR pairing. The code is the standard Wi-Fi QR format (WIFI:T:WPA;S:…;P:…;;), so any
 * phone camera understands it too — SmukNet's scanner reads it and connects straight away.
 */
object Qr {
    private fun esc(s: String) = s.replace("\\", "\\\\").replace(";", "\\;").replace(",", "\\,")
        .replace(":", "\\:").replace("\"", "\\\"")

    fun wifiText(ssid: String, pass: String) = "WIFI:T:WPA;S:${esc(ssid)};P:${esc(pass)};;"

    fun bitmap(text: String, size: Int): Bitmap {
        val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, mapOf(EncodeHintType.MARGIN to 1))
        val w = m.width
        val h = m.height
        val px = IntArray(w * h)
        for (y in 0 until h) for (x in 0 until w) px[y * w + x] = if (m.get(x, y)) Color.BLACK else Color.WHITE
        return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
    }

    /** "WIFI:T:WPA;S:name;P:pass;;" → (name, pass) */
    fun parseWifi(raw: String?): Pair<String, String>? {
        if (raw == null || !raw.startsWith("WIFI:", ignoreCase = true)) return null
        val fields = HashMap<String, String>()
        var i = 5
        while (i < raw.length) {
            val colon = raw.indexOf(':', i)
            if (colon < 0) break
            val k = raw.substring(i, colon).uppercase()
            val v = StringBuilder()
            var j = colon + 1
            while (j < raw.length && raw[j] != ';') {
                if (raw[j] == '\\' && j + 1 < raw.length) j++
                v.append(raw[j])
                j++
            }
            fields[k] = v.toString()
            i = j + 1
            if (i < raw.length && raw[i] == ';') break // ";;" = end
        }
        val ssid = fields["S"] ?: return null
        return ssid to (fields["P"] ?: "")
    }

    /** Google's built-in scanner (no camera permission needed, comes with Google Play services). */
    fun scan(a: Activity, onWifi: (String, String) -> Unit, onError: (String) -> Unit) {
        try {
            val opts = GmsBarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).build()
            GmsBarcodeScanning.getClient(a, opts).startScan()
                .addOnSuccessListener { b ->
                    val w = parseWifi(b.rawValue)
                    if (w == null) onError("That's not a SmukNet / Wi-Fi QR code") else onWifi(w.first, w.second)
                }
                .addOnFailureListener { e -> onError("Scanner unavailable: ${e.message}") }
        } catch (e: Throwable) {
            onError("Scanner unavailable on this phone")
        }
    }
}
