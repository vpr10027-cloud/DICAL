package com.example.didicalc

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityService.ScreenshotResult
import android.accessibilityservice.AccessibilityService.TakeScreenshotCallback
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions

object Bridge {
    @Volatile var onOffer: ((Double, Double, Double) -> Unit)? = null
    @Volatile var onExpired: (() -> Unit)? = null
    @Volatile var onDebug: ((String) -> Unit)? = null
    @Volatile var connected = false
}

class DidiAccessibilityService : AccessibilityService() {
    // Acepta "(9 min 2.1 km)", "3 min (202 m)" y "(910 m)"
    private val kmRe = Regex("""[(\[]\s*(?:\d+\s*min\s+)?(\d+(?:[.,]\d+)?)\s*(km|m)\s*[)\]]""", RegexOption.IGNORE_CASE)
    private val btnRe = Regex("""Aceptar(\s+por\s+[^\d\s]?\s*(\d+(?:[.,]\d+)*))?""", RegexOption.IGNORE_CASE)
    private val priceRe = Regex("""\$\s*(\d+(?:[.,]\d+)*)""")
    private val recognizer by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }
    private var last = ""
    private var lastRun = 0L
    private var lastOcr = 0L
    private var ocrBusy = false

    override fun onServiceConnected() {
        super.onServiceConnected()
        Bridge.connected = true
        Bridge.onDebug?.invoke("Lectura activa. Abre una oferta de DiDi.")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        Bridge.connected = false
        return super.onUnbind(intent)
    }

    override fun onAccessibilityEvent(e: AccessibilityEvent?) {
        val pkg = e?.packageName?.toString() ?: return
        if (pkg == packageName) return
        val now = System.currentTimeMillis()
        if (now - lastRun < 600) return
        lastRun = now

        // Lee el texto de TODAS las ventanas (incluye la oferta emergente sobre otras apps)
        val texts = mutableListOf<String>()
        try {
            for (w in windows) {
                val r = w.root ?: continue
                if (r.packageName?.toString() == packageName) continue
                val sb = StringBuilder()
                collect(r, sb, 0)
                if (sb.isNotEmpty()) texts.add(sb.toString())
            }
        } catch (ex: Exception) {
        }
        if (texts.isEmpty()) {
            val r = rootInActiveWindow
            if (r != null && r.packageName?.toString() != packageName) {
                val sb = StringBuilder()
                collect(r, sb, 0)
                if (sb.isNotEmpty()) texts.add(sb.toString())
            }
        }

        var found: DoubleArray? = null
        for (t in texts) {
            found = parse(t)
            if (found != null) break
        }
        val chars = texts.sumOf { it.length }
        val hasBtn = texts.any { btnRe.containsMatchIn(it) }
        val kmN = texts.sumOf { kmRe.findAll(it).count() }
        Bridge.onDebug?.invoke("App: $pkg | texto: $chars | Aceptar: ${if (hasBtn) "sí" else "no"} | km: $kmN")

        if (found != null) {
            emit(found)
            return
        }
        if (texts.any { it.contains("venci", ignoreCase = true) }) {
            last = ""
            Bridge.onExpired?.invoke()
        }
        // Si DiDi casi no entrega texto (o el botón sale sin datos), se lee la pantalla como imagen
        if (isDidi(pkg) && (chars < 40 || hasBtn)) ocrFallback()
    }

    private fun isDidi(pkg: String) =
        pkg.contains("didi", ignoreCase = true) || pkg.contains("xiaojuke", ignoreCase = true)

    private fun emit(o: DoubleArray) {
        val key = "${o[0]}|${o[1]}|${o[2]}"
        if (key == last) return
        last = key
        Bridge.onOffer?.invoke(o[0], o[1], o[2])
    }

    private fun ocrFallback() {
        if (Build.VERSION.SDK_INT < 30 || ocrBusy) return
        val now = System.currentTimeMillis()
        if (now - lastOcr < 2500) return
        lastOcr = now
        ocrBusy = true
        takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
            override fun onSuccess(result: ScreenshotResult) {
                val hb = result.hardwareBuffer
                val bmp = Bitmap.wrapHardwareBuffer(hb, result.colorSpace)?.copy(Bitmap.Config.ARGB_8888, false)
                hb.close()
                if (bmp == null) {
                    ocrBusy = false
                    return
                }
                recognizer.process(InputImage.fromBitmap(bmp, 0))
                    .addOnSuccessListener { t ->
                        ocrBusy = false
                        handleOcr(t.text)
                    }
                    .addOnFailureListener {
                        ocrBusy = false
                    }
            }

            override fun onFailure(errorCode: Int) {
                ocrBusy = false
            }
        })
    }

    private fun handleOcr(text: String) {
        val o = parse(text)
        if (o != null) {
            emit(o)
            Bridge.onDebug?.invoke("OCR: oferta leída")
        } else {
            Bridge.onDebug?.invoke("OCR leyó ${text.length} caracteres, sin oferta")
        }
    }

    private fun toKm(v: String, unit: String): Double? {
        val n = v.replace(",", ".").toDoubleOrNull() ?: return null
        return if (unit.equals("m", ignoreCase = true)) n / 1000.0 else n
    }

    // Devuelve [precio, km del viaje, km hasta el pasajero]
    private fun parse(text: String): DoubleArray? {
        val btn = btnRe.find(text) ?: return null
        val before = text.substring(0, btn.range.first)
        var kms = kmRe.findAll(before).toList()
        var scope = before
        if (kms.isEmpty()) {
            scope = text
            kms = kmRe.findAll(text).toList().take(2)
            if (kms.isEmpty()) return null
        }
        val firstKm = kms[maxOf(kms.size - 2, 0)]
        val price = btn.groups[2]?.value?.replace(",", "")?.toDoubleOrNull()
            ?: priceRe.findAll(scope.substring(0, firstKm.range.first)).lastOrNull()
                ?.groupValues?.get(1)?.replace(",", "")?.toDoubleOrNull()
            ?: priceRe.find(text)?.groupValues?.get(1)?.replace(",", "")?.toDoubleOrNull()
            ?: return null
        val tripKm = kms.last()
        val trip = toKm(tripKm.groupValues[1], tripKm.groupValues[2]) ?: return null
        val pickup = if (kms.size >= 2) {
            val p = kms[kms.size - 2]
            toKm(p.groupValues[1], p.groupValues[2]) ?: 0.0
        } else 0.0
        return doubleArrayOf(price, trip, pickup)
    }

    private fun collect(n: AccessibilityNodeInfo?, sb: StringBuilder, depth: Int) {
        if (n == null || depth > 40) return
        val t = n.text
        if (!t.isNullOrEmpty()) sb.append(t).append('\n')
        else {
            val d = n.contentDescription
            if (!d.isNullOrEmpty()) sb.append(d).append('\n')
        }
        for (i in 0 until n.childCount) collect(n.getChild(i), sb, depth + 1)
    }

    override fun onInterrupt() {}
}
