package com.example.didicalc

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityService.ScreenshotResult
import android.accessibilityservice.AccessibilityService.TakeScreenshotCallback
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions

object Bridge {
    // precio, km del viaje, km hasta el pasajero, cantidad de ofertas vistas
    @Volatile var onOffer: ((Double, Double, Double, Int) -> Unit)? = null
    @Volatile var onExpired: (() -> Unit)? = null
    @Volatile var onDebug: ((String) -> Unit)? = null
    @Volatile var overlayRectProvider: (() -> Rect?)? = null
    @Volatile var connected = false
}

class DidiAccessibilityService : AccessibilityService() {
    private data class Offer(val price: Double, val trip: Double, val pickup: Double)

    // Acepta "(9 min 2.1 km)", "3 min (202 m)", "10 min (1.5 km)" y "(910 m)"
    private val kmRe = Regex("""[(\[{]\s*(?:\d+\s*min\s+)?(\d+(?:[.,]\d+)?)\s*(km|m)\b""", RegexOption.IGNORE_CASE)
    private val priceRe = Regex("""\$\s*(\d+(?:[.,]\d+)*)""")
    private val recognizer by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }
    private var last = ""
    private var lastRun = 0L
    private var lastOcr = 0L
    private var ocrBusy = false
    private var misses = 0
    private var baseMsg = ""
    private var ocrMsg = "aún no"
    private var didiWindowId = -1
    private var windowFails = 0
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

        // Lee el texto de todas las ventanas y detecta si DiDi está en pantalla
        val texts = mutableListOf<String>()
        val parts = mutableListOf<String>()
        var hidden = 0
        var didiPresent = false
        didiWindowId = -1
        try {
            for (w in windows) {
                val r = w.root
                if (r == null) {
                    hidden++
                    continue
                }
                val wp = r.packageName?.toString() ?: "?"
                if (wp == packageName) continue
                if (wp.contains("didi", ignoreCase = true) || wp.contains("xiaojuke", ignoreCase = true)) {
                    didiPresent = true
                    if (didiWindowId == -1) didiWindowId = w.id
                }
                val sb = StringBuilder()
                collect(r, sb, 0)
                parts.add(wp + ":" + sb.length)
                if (sb.isNotEmpty()) texts.add(sb.toString())
            }
        } catch (ex: Exception) {
        }

        var offers: List<Offer> = emptyList()
        for (t in texts) {
            offers = parseAll(t)
            if (offers.isNotEmpty()) break
        }
        baseMsg = "Ventanas: " + parts.joinToString(", ") + " | ocultas: " + hidden +
            " | DiDi: " + (if (didiPresent) "sí" else "no") + " | ofertas en texto: " + offers.size
        pushDebug()

        if (offers.isNotEmpty()) {
            handleOffers(offers)
            return
        }
        if (texts.any { it.contains("venci", ignoreCase = true) }) {
            last = ""
            Bridge.onExpired?.invoke()
            return
        }
        if (didiPresent) {
            // DiDi no entrega el texto de la oferta: se lee la pantalla como imagen
            ocrFallback()
        } else {
            ocrMsg = "DiDi no está en pantalla"
            noOffer()
            pushDebug()
        }
    }

    private fun noOffer() {
        misses++
        if (misses >= 2 && last.isNotEmpty()) {
            last = ""
            Bridge.onExpired?.invoke()
        }
    }

    // Si hay varias ofertas, elige la que paga más por km recorrido (recogida + viaje)
    private fun handleOffers(offers: List<Offer>) {
        val best = offers.maxByOrNull { it.price / (it.trip + it.pickup) } ?: return
        misses = 0
        val key = "${best.price}|${best.trip}|${best.pickup}|${offers.size}"
        if (key == last) return
        last = key
        Bridge.onOffer?.invoke(best.price, best.trip, best.pickup, offers.size)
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
        val wid = didiWindowId
        if (Build.VERSION.SDK_INT >= 34 && wid != -1 && windowFails < 3) {
            // Captura solo la ventana de DiDi: así no se lee la propia burbuja
            takeScreenshotOfWindow(wid, mainExecutor, makeCallback(true))
        } else {
            takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, makeCallback(false))
        }
    }

    private fun makeCallback(windowMode: Boolean): TakeScreenshotCallback = object : TakeScreenshotCallback {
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
                    handleOcr(if (windowMode) t.text else filteredText(t))
                }
                .addOnFailureListener { ex ->
                    ocrBusy = false
                    ocrMsg = "error al leer: " + (ex.message ?: "").take(40)
                    pushDebug()
                }
        }

        override fun onFailure(errorCode: Int) {
            if (windowMode) {
                windowFails++
                takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, makeCallback(false))
                return
            }
            ocrBusy = false
            ocrMsg = "la captura falló, código " + errorCode
            pushDebug()
        }
    }

    private fun handleOcr(text: String) {
        val offers = parseAll(text)
        if (offers.isNotEmpty()) {
            handleOffers(offers)
            val b = offers.maxByOrNull { it.price / (it.trip + it.pickup) }
            ocrMsg = offers.size.toString() + " ofertas" + (if (b != null)
                ", mejor " + b.price + " | viaje " + b.trip + " km | recogida " + b.pickup + " km" else "")
        } else {
            noOffer()
            val snip = text.replace('\n', ' ').replace('(', ' ').replace('[', ' ').replace('{', ' ').take(60)
            ocrMsg = "sin oferta, " + text.length + " car.: " + snip
        }
        pushDebug()
    }

    // En captura de pantalla completa, quita lo que quede debajo de nuestra propia
    // burbuja o panel, para que la app nunca se lea a sí misma.
    private fun filteredText(t: Text): String {
        val mine = Bridge.overlayRectProvider?.invoke()
        val sb = StringBuilder()
        for (block in t.textBlocks) {
            for (line in block.lines) {
                val bb = line.boundingBox
                if (mine != null && bb != null) {
                    val inter = Rect()
                    if (inter.setIntersect(mine, bb)) {
                        val a = inter.width().toLong() * inter.height()
                        val la = bb.width().toLong() * bb.height()
                        if (la > 0 && a * 2 > la) continue
                    }
                }
                sb.append(line.text).append('\n')
            }
        }
        return sb.toString()
    }

    private fun toKm(v: String, unit: String): Double? {
        val n = v.replace(",", ".").toDoubleOrNull() ?: return null
        return if (unit.equals("m", ignoreCase = true)) n / 1000.0 else n
    }

    // El precio principal es el último "$" antes de las distancias, sin contar
    // "$X de tarifa base" ni "Aceptar por $X".
    private fun pickPrice(seg: String): Double? {
        var best: Double? = null
        for (m in priceRe.findAll(seg)) {
            val after = seg.substring(m.range.last + 1).trimStart().take(12).lowercase()
            if (after.startsWith("de tarifa") || after.startsWith("tarifa")) continue
            val before = seg.substring(0, m.range.first).trimEnd().takeLast(5).lowercase()
            if (before.endsWith("por")) continue
            val v = m.groupValues[1].replace(",", "").toDoubleOrNull()
            if (v != null) best = v
        }
        return best
    }

    // Lee todas las ofertas del texto: cada oferta tiene 2 distancias (recogida y viaje)
    private fun parseAll(text: String): List<Offer> {
        val kms = kmRe.findAll(text).toList()
        if (kms.isEmpty()) return emptyList()
        val groups = mutableListOf<List<MatchResult>>()
        if (kms.size == 1) {
            groups.add(listOf(kms[0]))
        } else {
            var i = 0
            while (i + 1 < kms.size) {
                groups.add(listOf(kms[i], kms[i + 1]))
                i += 2
            }
        }
        val offers = mutableListOf<Offer>()
        var prevEnd = 0
        for (gi in groups.indices) {
            val g = groups[gi]
            val lastKm = g.last()
            val seg = text.substring(prevEnd, g.first().range.first)
            val nextStart = if (gi + 1 < groups.size) groups[gi + 1].first().range.first else text.length
            val tail = text.substring(lastKm.range.last + 1, nextStart)
            prevEnd = lastKm.range.last + 1
            if (tail.contains("venci", ignoreCase = true)) continue
            val price = pickPrice(seg) ?: continue
            val trip = toKm(lastKm.groupValues[1], lastKm.groupValues[2]) ?: continue
            val pickup = if (g.size >= 2) toKm(g[0].groupValues[1], g[0].groupValues[2]) ?: 0.0 else 0.0
            if (trip + pickup <= 0.0) continue
            offers.add(Offer(price, trip, pickup))
        }
        return offers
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
