package com.nugget.aegis

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONObject

class MainActivity : Activity() {

    private val main = Handler(Looper.getMainLooper())
    private lateinit var codeView: TextView
    private lateinit var statusView: TextView
    private lateinit var accBtn: Button
    private lateinit var ovBtn: Button

    private fun prefs() = getSharedPreferences("aegis", Context.MODE_PRIVATE)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val scroll = ScrollView(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0b1221"))
            setPadding(60, 90, 60, 90)
        }
        scroll.addView(root)

        root.addView(TextView(this).apply {
            text = "\uD83D\uDEE1\uFE0F  AEGIS"
            setTextColor(Color.WHITE)
            textSize = 30f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
        })
        root.addView(TextView(this).apply {
            text = "This phone is managed by Aegis."
            setTextColor(Color.parseColor("#8fa2c6"))
            textSize = 15f
            gravity = Gravity.CENTER
            setPadding(0, 10, 0, 40)
        })

        root.addView(TextView(this).apply {
            text = "YOUR PAIRING CODE"
            setTextColor(Color.parseColor("#8fa2c6"))
            textSize = 13f
            gravity = Gravity.CENTER
        })
        codeView = TextView(this).apply {
            text = "……"
            setTextColor(Color.parseColor("#7aa7ff"))
            textSize = 48f
            letterSpacing = 0.2f
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER
            setPadding(0, 10, 0, 10)
        }
        root.addView(codeView)
        root.addView(TextView(this).apply {
            text = "On the parent dashboard, log in and enter this code to link this phone."
            setTextColor(Color.parseColor("#8fa2c6"))
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 40)
        })

        root.addView(Button(this).apply {
            text = "\uD83C\uDF10 Open browser"
            setOnClickListener { startActivity(Intent(this@MainActivity, BrowserActivity::class.java)) }
        })

        root.addView(sectionLabel("PERMISSIONS NEEDED"))
        accBtn = Button(this).apply {
            text = "Turn on blocking (Accessibility)"
            setOnClickListener { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        }
        root.addView(accBtn)
        ovBtn = Button(this).apply {
            text = "Allow display over other apps"
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")))
            }
        }
        root.addView(ovBtn)

        statusView = TextView(this).apply {
            setTextColor(Color.parseColor("#8fa2c6"))
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(0, 30, 0, 0)
        }
        root.addView(statusView)

        setContentView(scroll)
        ensureRegistered()
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
        checkPaired()
    }

    private fun sectionLabel(t: String) = TextView(this).apply {
        text = t
        setTextColor(Color.parseColor("#8fa2c6"))
        textSize = 13f
        setPadding(0, 10, 0, 10)
    }

    private fun ensureRegistered() {
        val existing = prefs().getString("pairCode", null)
        if (existing != null) { codeView.text = existing; return }
        val token = prefs().getString("deviceToken", null)
        if (token != null) return
        Thread {
            val r = Net.register(Build.MANUFACTURER + " " + Build.MODEL)
            if (r.optInt("_status", -1) == 200) {
                prefs().edit()
                    .putString("deviceToken", r.optString("device_token"))
                    .putString("deviceId", r.optString("device_id"))
                    .putString("pairCode", r.optString("pair_code"))
                    .apply()
                main.post { codeView.text = r.optString("pair_code") }
            } else {
                main.post { codeView.text = "offline"; statusView.text = "Couldn't reach the server. Check internet and reopen." }
            }
        }.start()
    }

    private fun checkPaired() {
        val token = prefs().getString("deviceToken", null) ?: return
        Thread {
            val r = Net.poll(token)
            if (r.optInt("_status", -1) == 200 && r.optBoolean("paired", false)) {
                main.post {
                    codeView.text = "Linked \u2713"
                    codeView.setTextColor(Color.parseColor("#39d98a"))
                    codeView.textSize = 32f
                }
            }
        }.start()
    }

    private fun refreshStatus() {
        val acc = isAccessibilityOn()
        val ov = Settings.canDrawOverlays(this)
        accBtn.text = if (acc) "\u2713 Blocking is on" else "Turn on blocking (Accessibility)"
        ovBtn.text = if (ov) "\u2713 Overlay allowed" else "Allow display over other apps"
        statusView.text = when {
            acc && ov -> "All set \u2713  Aegis is active."
            else -> "Grant both permissions above to activate."
        }
    }

    private fun isAccessibilityOn(): Boolean {
        val expected = "$packageName/$packageName.AegisService"
        val enabled = Settings.Secure.getString(contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
        val splitter = TextUtils.SimpleStringSplitter(':')
        splitter.setString(enabled)
        for (s in splitter) if (s.equals(expected, ignoreCase = true)) return true
        return false
    }
}
