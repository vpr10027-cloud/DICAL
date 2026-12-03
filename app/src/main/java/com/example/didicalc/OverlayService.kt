package com.example.didicalc

import android.app.*
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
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
    private fun rect(c: Int) = GradientDrawable().apply { cornerRadius = dp(14).toFloat(); setColor(c) }

    override fun onBind(i: Intent?): IBinder? = null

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
        panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = rect(Color.WHITE)
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(dp(260), LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        listOf("precio" to "Precio del viaje", "km" to "Km del viaje", "rec" to "Km hasta el pasajero",
            "meta" to "Mi meta por km", "costo" to "Mi costo por km").forEach { (k, hint) ->
            val e = EditText(this).apply {
                this.hint = hint
                inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
                setTextColor(Color.BLACK); setHintTextColor(Color.GRAY)
                if (k == "meta") setText(prefs.getString(k, "20"))
                if (k == "costo") setText(prefs.getString(k, "6"))
                addTextChangedListener(object : TextWatcher {
                    override fun afterTextChanged(s: Editable?) {
                        if (k == "meta" || k == "costo") prefs.edit().putString(k, s.toString()).apply()
                        calc()
                    }
                    override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                    override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                })
            }
            fields[k] = e; panel.addView(e)
        }
        result = TextView(this).apply {
            textSize = 16f; setTextColor(Color.WHITE); setPadding(dp(10), dp(10), dp(10), dp(10))
            background = rect(Color.GRAY); text = "Escribe precio y km"
        }
        panel.addView(result)
        dbg = TextView(this).apply {
            textSize = 11f; setTextColor(Color.DKGRAY); setPadding(0, dp(6), 0, 0)
            text = if (Bridge.connected) "Lectura activa." else "Lectura NO activa: actívala en Accesibilidad."
        }
        panel.addView(dbg)

        root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; addView(bubble); addView(panel) }
        lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START; x = dp(8); y = dp(200) }

        var sx = 0f; var sy = 0f; var ox = 0; var oy = 0; var moved = false
        bubble.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { sx = e.rawX; sy = e.rawY; ox = lp.x; oy = lp.y; moved = false }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - sx; val dy = e.rawY - sy
                    if (Math.abs(dx) > dp(6) || Math.abs(dy) > dp(6)) moved = true
                    if (moved) { lp.x = ox + dx.toInt(); lp.y = oy + dy.toInt(); wm.updateViewLayout(root, lp) }
                }
                MotionEvent.ACTION_UP -> if (!moved) toggle()
            }
            true
        }
        wm.addView(root, lp)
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
        if (p <= 0 || km <= 0 || meta <= 0) { result.text = "Escribe precio y km"; bubble.text = "$"; bubble.background = oval(Color.parseColor("#1F5EFF")); return }
        val pkm = p / tot; val net = p - n("costo") * tot; val r = pkm / meta
        val (label, color) = when {
            r >= 1.1 -> "ACEPTA" to "#12805C"
            r >= 0.9 -> "DEPENDE" to "#B86E00"
            else -> "RECHÁZALO" to "#C32F3B"
        }
        result.text = "$label\n%.2f por km (%.1f km)\nTe queda %.2f\nPara tu meta pide %.0f".format(pkm, tot, net, meta * tot) +
            (if (offerCount > 1) "\nMejor de $offerCount ofertas" else "")
        result.background = rect(Color.parseColor(color))
        bubble.background = oval(Color.parseColor(color))
        bubble.text = when (label) { "ACEPTA" -> "SÍ"; "DEPENDE" -> "?"; else -> "NO" }
    }

    override fun onDestroy() {
        Bridge.onOffer = null
        Bridge.onExpired = null
        Bridge.onDebug = null
        if (::root.isInitialized) wm.removeView(root)
        super.onDestroy()
    }
}
