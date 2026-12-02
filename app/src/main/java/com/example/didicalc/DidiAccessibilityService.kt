package com.example.didicalc

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

object Bridge {
    @Volatile var onOffer: ((Double, Double, Double) -> Unit)? = null
    @Volatile var onExpired: (() -> Unit)? = null
}

class DidiAccessibilityService : AccessibilityService() {
    private val kmRe = Regex("""\(\s*\d+\s*min\s+(\d+(?:[.,]\d+)?)\s*km\s*\)""", RegexOption.IGNORE_CASE)
    private val btnRe = Regex("""Aceptar(\s+por\s+\$?\s*(\d+(?:[.,]\d+)*))?""", RegexOption.IGNORE_CASE)
    private val priceRe = Regex("""\$\s*(\d+(?:[.,]\d+)*)""")
    private var last = ""

    override fun onAccessibilityEvent(e: AccessibilityEvent?) {
        val pkg = e?.packageName?.toString() ?: return
        if (!pkg.contains("didi", ignoreCase = true)) return
        val root = rootInActiveWindow ?: return
        val sb = StringBuilder()
        collect(root, sb, 0)
        val text = sb.toString()

        if (text.contains("venci", ignoreCase = true)) {
            last = ""
            Bridge.onExpired?.invoke()
            return
        }
        val btn = btnRe.find(text) ?: return
        val before = text.substring(0, btn.range.first)
        val kms = kmRe.findAll(before).toList()
        if (kms.isEmpty()) return
        val firstKm = kms[maxOf(kms.size - 2, 0)]
        val price = btn.groups[2]?.value?.replace(",", "")?.toDoubleOrNull()
            ?: priceRe.findAll(before.substring(0, firstKm.range.first)).lastOrNull()
                ?.groupValues?.get(1)?.replace(",", "")?.toDoubleOrNull()
            ?: return
        val trip = kms.last().groupValues[1].replace(",", ".").toDoubleOrNull() ?: return
        val pickup = if (kms.size >= 2) kms[kms.size - 2].groupValues[1].replace(",", ".").toDoubleOrNull() ?: 0.0 else 0.0

        val key = "$price|$trip|$pickup"
        if (key == last) return
        last = key
        Bridge.onOffer?.invoke(price, trip, pickup)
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
