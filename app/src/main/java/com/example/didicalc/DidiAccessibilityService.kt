package com.example.didicalc

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityService.ScreenshotResult
import android.accessibilityservice.AccessibilityService.TakeScreenshotCallback
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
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
    private var misses = 0
    private var baseMsg = ""
    private var ocrMsg = "aún no"
    private val handler = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            val pm = getSystemService(PowerManager::class.java)
            if (Bridge.connected && pm != null && pm.isInteractive) scan("reloj")
            handler.postDelayed(this, 1000)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        Bridge.connected = true
        handler.removeCallbacks(tick)
        handler.postDelayed(tick, 1000)
        Bridge.onDebug?.invoke("Lectura activa. Abre una oferta de DiDi.")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        Bridge.connected = false
        handler.removeCallbacks(tick)
        return super.onUnbind(intent)
    }

    private fun pushDebug() {
        Bridge.onDebug?.invoke(baseMsg + " | OCR: " + ocrMsg)
    }

    override fun onAccessibilityEvent(e: AccessibilityEvent?) {
        val pkg = e?.packageName?.toString() ?: return
        if (pkg == packageName) return
        scan(pkg)
    }

    private fun scan(pkg: String) {
        if (Bridge.onOffer == null) return
        val now = System.currentTimeMillis()
        if (now - lastRun < 300) return
        lastRun = now

        // Lee el texto de TODAS las ventanas (incluye la oferta emergente sobre otras apps)
        val texts = mutableListOf<String>()
        val parts = mutableListOf<String>()
        var hidden = 0
        try {
            for (w in windows) {
                val r = w.root
                if (r == null) {
                    hidden++
                    continue
                }
                val wp = r.packageName?.toString() ?: "?"
                if (wp == packageName) continue
                val sb = StringBuilder()
                collect(r, sb, 0)
                parts.add(wp + ":" + sb.length)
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
        val hasBtn = texts.any { btnRe.containsMatchIn(it) }
        val kmN = texts.sumOf { kmRe.findAll(it).count() }
        baseMsg = "Ventanas: " + parts.joinToString(", ") + " | ocultas: " + hidden +
            " | evento: " + pkg + " | botón: " + (if (hasBtn) "sí" else "no") + " | km: " + kmN
        pushDebug()

        if (found != null) {
            misses = 0
            emit(found)
            return
        }
        if (texts.any { it.contains("venci", ignoreCase = true) }) {
            last = ""
            Bridge.onExpired?.invoke()
            return
        }
        // DiDi no entrega el texto de la oferta: se lee la pantalla como imagen
        ocrFallback()
    }

    private fun emit(o: DoubleArray) {
        val key = "${o[0]}|${o[1]}|${o[2]}"
        if (key == last) return
        last = key
        Bridge.onOffer?.invoke(o[0], o[1], o[2])
    }

    private fun ocrFallback() {
        if (Build.VERSION.SDK_INT < 30) {
            ocrMsg = "requiere Android 11 o más"
            return
        }
        if (ocrBusy) return
        val now = System.currentTimeMillis()
        if (now - lastOcr < 1000) return
        lastOcr = now
        ocrBusy = true
        takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
            override fun onSuccess(result: ScreenshotResult) {
                val hb = result.hardwareBuffer
                val bmp = Bitmap.wrapHardwareBuffer(hb, result.colorSpace)?.copy(Bitmap.Config.ARGB_8888, false)
                hb.close()
                if (bmp == null) {
                    ocrBusy = false
                    ocrMsg = "no pude crear la imagen"
                    pushDebug()
                    return
                }
                recognizer.process(InputImage.fromBitmap(bmp, 0))
                    .addOnSuccessListener { t ->
                        ocrBusy = false
                        handleOcr(t.text)
                    }
                    .addOnFailureListener { ex ->
                        ocrBusy = false
                        ocrMsg = "error al leer: " + (ex.message ?: "").take(40)
                        pushDebug()
                    }
            }

            override fun onFailure(errorCode: Int) {
                ocrBusy = false
                ocrMsg = "la captura falló (código " + errorCode + ")"
                pushDebug()
            }
        })
    }

    private fun handleOcr(text: String) {
        val o = parse(text)
        if (o != null) {
            misses = 0
            emit(o)
            ocrMsg = "oferta leída: " + o[0] + " | viaje " + o[1] + " km | recogida " + o[2] + " km"
        } else {
            misses++
            if (misses >= 2 && last.isNotEmpty()) {
                last = ""
                Bridge.onExpired?.invoke()
            }
            ocrMsg = "sin oferta (" + text.length + " car.): " + text.replace('\n', ' ').take(60)
        }
        pushDebug()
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
