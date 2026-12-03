package com.example.didicalc

import android.app.*
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.IBinder
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

class OverlayService : Service() {
    private lateinit var wm: WindowManager
    private lateinit var root: LinearLayout
    private lateinit var lp: WindowManager.LayoutParams
    private lateinit var bubble: TextView
    private lateinit var panel: LinearLayout
    private lateinit var result: TextView
    private lateinit var dbg: TextView
    private val fields = mutableMapOf<String, EditText>()
    private var offerCount = 1

    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
    private fun oval(c: Int) = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(c) }
    private fun rect(c: Int) = GradientDrawable().apply { cornerRadius = dp(12).toFloat(); setColor(c) }

    override fun onBind(i: Intent?): IBinder? = null

    private fun field(prefs: SharedPreferences, k: String, hintText: String, def: String?): EditText {
        val e = EditText(this).apply {
            hint = hintText
            textSize = 14f
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setTextColor(Color.BLACK)
            setHintTextColor(Color.GRAY)
            setSingleLine(true)
            setPadding(dp(4), dp(6), dp(4), dp(6))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(dp(2), 0, dp(2), 0)
            }
            if (def != null) setText(prefs.getString(k, def))
            addTextChangedListener(object : TextWatcher {
                override fun afterTextChanged(s: Editable?) {
                    if (k == "meta" || k == "costo") prefs.edit().putString(k, s.toString()).apply()
                    calc()
                }
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            })
        }
        fields[k] = e
        return e
    }

    private fun row(vararg es: EditText): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        es.forEach { addView(it) }
    }

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("didi", "Calculadora", NotificationManager.IMPORTANCE_LOW))
        startForeground(1, Notification.Builder(this, "didi")
            .setSmallIcon(android.R.drawable.ic_menu_my_calendar)
            .setContentTitle("Calculadora DiDi activa").build())

        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val prefs = getSharedPreferences("didi", MODE_PRIVATE)

        bubble = TextView(this).apply {
            text = "$"; textSize = 22f; setTextColor(Color.WHITE); gravity = Gravity.CENTER
            background = oval(Color.parseColor("#1F5EFF"))
            layoutParams = LinearLayout.LayoutParams(dp(56), dp(56))
        }

        // Panel compacto: resultado arriba y los datos en filas horizontales
        panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(8), dp(8), dp(8))
            background = rect(Color.WHITE)
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(dp(320), LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        result = TextView(this).apply {
            textSize = 15f; setTextColor(Color.WHITE)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = rect(Color.GRAY); text = "Escribe precio y km"
        }
        panel.addView(result)
        panel.addView(row(
            field(prefs, "precio", "Precio", null),
            field(prefs, "km", "Km viaje", null),
            field(prefs, "rec", "Km recog.", null)))
        panel.addView(row(
            field(prefs, "meta", "Meta por km", "20"),
            field(prefs, "costo", "Costo por km", "6")))
        dbg = TextView(this).apply {
            textSize = 10f; setTextColor(Color.DKGRAY); setPadding(0, dp(4), 0, 0)
            text = if (Bridge.connected) "Lectura activa." else "Lectura NO activa: actívala en Accesibilidad."
            visibility = View.GONE
        }
        panel.addView(dbg)

        root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; addView(bubble); addView(panel) }
        lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START; x = dp(8); y = dp(200) }

        var sx = 0f; var sy = 0f; var ox = 0; var oy = 0; var moved = false; var downAt = 0L
        bubble.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { sx = e.rawX; sy = e.rawY; ox = lp.x; oy = lp.y; moved = false; downAt = System.currentTimeMillis() }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - sx; val dy = e.rawY - sy
                    if (Math.abs(dx) > dp(6) || Math.abs(dy) > dp(6)) moved = true
                    if (moved) { lp.x = ox + dx.toInt(); lp.y = oy + dy.toInt(); wm.updateViewLayout(root, lp) }
                }
                MotionEvent.ACTION_UP -> if (!moved) {
                    if (System.currentTimeMillis() - downAt > 600) {
                        // Mantener presionada la burbuja muestra u oculta la línea de diagnóstico
                        dbg.visibility = if (dbg.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                    } else toggle()
                }
            }
            true
        }
        wm.addView(root, lp)
        Bridge.overlayRectProvider = {
            val loc = IntArray(2)
            root.getLocationOnScreen(loc)
            Rect(loc[0], loc[1], loc[0] + root.width, loc[1] + root.height)
        }
        Bridge.onOffer = { p: Double, km: Double, rec: Double, n: Int ->
            offerCount = n
            fields["precio"]?.setText(p.toString())
            fields["km"]?.setText(km.toString())
            fields["rec"]?.setText(rec.toString())
        }
        Bridge.onDebug = { m: String -> dbg.text = m }
        Bridge.onExpired = {
            offerCount = 1
            fields["precio"]?.setText("")
            fields["km"]?.setText("")
            fields["rec"]?.setText("")
        }
        calc()
    }

    private fun toggle() {
        val open = panel.visibility != View.VISIBLE
        panel.visibility = if (open) View.VISIBLE else View.GONE
        lp.flags = if (open) WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL else WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        wm.updateViewLayout(root, lp)
    }

    private fun n(k: String) = fields[k]?.text.toString().toDoubleOrNull() ?: 0.0

    private fun calc() {
        val p = n("precio"); val km = n("km"); val tot = km + n("rec"); val meta = n("meta")
        if (p <= 0 || km <= 0 || meta <= 0) {
            result.text = "Escribe precio y km"
            bubble.text = "$"
            bubble.background = oval(Color.parseColor("#1F5EFF"))
            return
        }
        val pkm = p / tot; val net = p - n("costo") * tot; val r = pkm / meta
        val (label, color) = when {
            r >= 1.1 -> "ACEPTA" to "#12805C"
            r >= 0.9 -> "DEPENDE" to "#B86E00"
            else -> "RECHÁZALO" to "#C32F3B"
        }
        // Sin paréntesis ni "km" entre paréntesis, para que la lectura por imagen no confunda este texto con una oferta
        result.text = "$label   %.2f por km\nTe queda %.2f  |  Pide mínimo %.0f  |  %.1f km total".format(pkm, net, meta * tot, tot) +
            (if (offerCount > 1) "\nMejor de $offerCount ofertas" else "")
        result.background = rect(Color.parseColor(color))
        bubble.background = oval(Color.parseColor(color))
        bubble.text = when (label) { "ACEPTA" -> "SÍ"; "DEPENDE" -> "?"; else -> "NO" }
    }

    override fun onDestroy() {
        Bridge.onOffer = null
        Bridge.onExpired = null
        Bridge.onDebug = null
        Bridge.overlayRectProvider = null
        if (::root.isInitialized) wm.removeView(root)
        super.onDestroy()
    }
}
