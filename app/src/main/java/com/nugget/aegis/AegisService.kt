package com.nugget.aegis

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/**
 * The enforcer. Watches which app is in the foreground, keeps per-app usage for the day,
 * polls the backend for config + commands, and when an app is over budget / blocked /
 * in a locked window it bounces to the home screen and shows a "Blocked by Aegis" overlay.
 */
class AegisService : AccessibilityService() {

    // ---- config held in memory (refreshed by poll) ----
    private var defaultBudget: Int? = null          // seconds, null = unlimited
    private var pollInterval = 15                    // seconds
    private var lockedNow = false
    private data class AppCfg(val blocked: Boolean, val alwaysAllow: Boolean, val budget: Int?)
    private var apps: Map<String, AppCfg> = emptyMap()
    private data class Sched(val days: Set<Int>, val start: Int, val end: Int, val mode: String)
    private var schedules: List<Sched> = emptyList()
    private var globalGrant = 0
    private var perPkgGrant: Map<String, Int> = emptyMap()
    private var appLabels: MutableMap<String, String> = mutableMapOf()

    // ---- runtime state ----
    private val usage = HashMap<String, Int>()       // pkg -> seconds today
    private var usageDay = today()
    private var fgPkg: String? = null
    private var lastTick = System.currentTimeMillis()
    private var lastPoll = 0L
    private var whitelist = setOf<String>()

    private val main = Handler(Looper.getMainLooper())
    private var overlay: View? = null
    private var overlayPkg: String? = null

    private val dayFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)

    override fun onServiceConnected() {
        super.onServiceConnected()
        buildWhitelist()
        loadUsage()
        loadConfigCache()
        lastPoll = 0L
        main.post(ticker)
    }

    // ---- foreground detection ----
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = event.packageName?.toString() ?: return
        if (pkg == packageName) { hideOverlay(); return }
        // ignore pure dialogs/keyboards that report no new launchable app
        accumulate()
        fgPkg = pkg
        if (pkg in whitelist) { hideOverlay(); return }
        enforce(pkg)
    }

    override fun onInterrupt() {}

    // ---- the 5s loop: accumulate usage, re-check, poll periodically ----
    private val ticker = object : Runnable {
        override fun run() {
            try {
                rolloverIfNewDay()
                accumulate()
                fgPkg?.let { if (it !in whitelist) enforce(it) }
                saveUsage()
                val now = System.currentTimeMillis()
                if (now - lastPoll >= pollInterval * 1000L) {
                    lastPoll = now
                    Thread { syncOnce() }.start()
                }
            } catch (_: Exception) {}
            main.postDelayed(this, 5000)
        }
    }

    private fun accumulate() {
        val now = System.currentTimeMillis()
        val delta = ((now - lastTick) / 1000L).toInt()
        lastTick = now
        val p = fgPkg ?: return
        if (p in whitelist || delta <= 0 || delta > 120) return
        usage[p] = (usage[p] ?: 0) + delta
    }

    // ---- decide + act ----
    private fun enforce(pkg: String) {
        val reason = decide(pkg)
        if (reason != null) {
            main.post {
                showOverlay(pkg, reason)
                performGlobalAction(GLOBAL_ACTION_HOME)
            }
        } else {
            main.post { if (overlayPkg == pkg) hideOverlay() }
        }
    }

    /** returns null = allowed, otherwise a human reason for the block */
    private fun decide(pkg: String): String? {
        if (pkg in whitelist) return null
        val cfg = apps[pkg]
        if (cfg?.alwaysAllow == true) return null
        if (cfg?.blocked == true) return "This app is blocked"
        if (lockedNow) return "Everything is locked right now"
        if (scheduleActive()) return "It's downtime right now"
        val budget = cfg?.budget ?: defaultBudget ?: return null   // no limit
        val used = usage[pkg] ?: 0
        val allowed = budget + globalGrant + (perPkgGrant[pkg] ?: 0)
        return if (used >= allowed) "Time's up for today" else null
    }

    private fun scheduleActive(): Boolean {
        if (schedules.isEmpty()) return false
        val cal = Calendar.getInstance()
        val dow = (cal.get(Calendar.DAY_OF_WEEK) - 1)            // 0=Sun..6=Sat
        val prevDow = (dow + 6) % 7
        val mins = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        for (s in schedules) {
            if (s.start < s.end) {
                if (dow in s.days && mins >= s.start && mins < s.end) return true
            } else { // overnight window, e.g. 21:00 -> 07:00
                if (dow in s.days && mins >= s.start) return true
                if (prevDow in s.days && mins < s.end) return true
            }
        }
        return false
    }

    // ---- overlay ----
    private fun showOverlay(pkg: String, reason: String) {
        if (!Settings.canDrawOverlays(this)) return
        if (overlay != null && overlayPkg == pkg) {
            (overlay as? LinearLayout)?.let { }
            return
        }
        hideOverlay()
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#0b1221"))
            setPadding(60, 60, 60, 60)
        }
        root.addView(TextView(this).apply {
            text = "\uD83D\uDEE1\uFE0F"
            textSize = 56f
            gravity = Gravity.CENTER
        })
        root.addView(TextView(this).apply {
            text = "Blocked by Aegis"
            setTextColor(Color.WHITE)
            textSize = 26f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(0, 30, 0, 10)
        })
        root.addView(TextView(this).apply {
            text = reason
            setTextColor(Color.parseColor("#8fa2c6"))
            textSize = 17f
            gravity = Gravity.CENTER
        })
        val label = appLabels[pkg] ?: pkg
        root.addView(Button(this).apply {
            text = "Ask for more time"
            setPadding(0, 20, 0, 20)
            setOnClickListener {
                val token = prefs().getString("deviceToken", null)
                if (token == null) { toast("Not set up yet"); return@setOnClickListener }
                Thread {
                    Net.requestTime(token, pkg, label, 15)
                    main.post { toast("Asked for 15 more minutes") }
                }.start()
                it.isEnabled = false
            }
        })
        root.addView(Button(this).apply {
            text = "OK"
            setOnClickListener { hideOverlay() }
        })

        val type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            android.graphics.PixelFormat.OPAQUE
        )
        try {
            wm.addView(root, lp)
            overlay = root
            overlayPkg = pkg
        } catch (_: Exception) {}
    }

    private fun hideOverlay() {
        val o = overlay ?: return
        try { (getSystemService(Context.WINDOW_SERVICE) as WindowManager).removeView(o) } catch (_: Exception) {}
        overlay = null
        overlayPkg = null
    }

    // ---- networking: poll config + report usage ----
    private fun syncOnce() {
        val token = prefs().getString("deviceToken", null) ?: return
        val r = Net.poll(token)
        if (r.optInt("_status", -1) == 200 && r.optBoolean("paired", false)) {
            applyConfig(r)
        }
        // report usage
        val items = JSONArray()
        for ((p, secs) in usage) {
            items.put(JSONObject().put("package_name", p)
                .put("app_label", appLabels[p] ?: p).put("used_seconds", secs))
        }
        val consumed = JSONArray()
        r.optJSONArray("commands")?.let { arr ->
            for (i in 0 until arr.length()) consumed.put(arr.getJSONObject(i).optString("id"))
        }
        Net.report(token, today(), items, consumed)
    }

    private fun applyConfig(r: JSONObject) {
        val s = r.optJSONObject("settings") ?: JSONObject()
        pollInterval = s.optInt("poll_interval", 15).coerceAtLeast(5)
        lockedNow = s.optBoolean("locked_now", false)
        defaultBudget = if (s.isNull("default_daily_budget")) null else s.optInt("default_daily_budget")

        val a = HashMap<String, AppCfg>()
        r.optJSONArray("apps")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val pkg = o.optString("package_name")
                val bud = if (o.isNull("daily_budget")) null else o.optInt("daily_budget")
                a[pkg] = AppCfg(o.optBoolean("blocked"), o.optBoolean("always_allow"), bud)
                if (!o.isNull("app_label")) appLabels[pkg] = o.optString("app_label")
            }
        }
        apps = a

        val sch = ArrayList<Sched>()
        r.optJSONArray("schedules")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                if (!o.optBoolean("enabled", true)) continue
                val days = HashSet<Int>()
                o.optJSONArray("days")?.let { d -> for (j in 0 until d.length()) days.add(d.getInt(j)) }
                sch.add(Sched(days, toMins(o.optString("start_time")), toMins(o.optString("end_time")), o.optString("mode", "lock_all")))
            }
        }
        schedules = sch

        var g = 0; val pg = HashMap<String, Int>()
        r.optJSONArray("grants")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val extra = o.optInt("extra_seconds")
                if (o.isNull("package_name")) g += extra
                else pg[o.optString("package_name")] = (pg[o.optString("package_name")] ?: 0) + extra
            }
        }
        globalGrant = g; perPkgGrant = pg

        // seed local usage from server (take the higher of the two)
        r.optJSONArray("usage")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val p = o.optString("package_name")
                val serverSecs = o.optInt("used_seconds")
                usage[p] = maxOf(usage[p] ?: 0, serverSecs)
            }
        }
        saveConfigCache(r)
        // re-check current app immediately against fresh config
        fgPkg?.let { if (it !in whitelist) enforce(it) }
    }

    // ---- persistence (survive service restarts within a day) ----
    private fun prefs() = getSharedPreferences("aegis", Context.MODE_PRIVATE)

    private fun saveUsage() {
        val o = JSONObject()
        for ((p, s) in usage) o.put(p, s)
        prefs().edit().putString("usageDay", usageDay).putString("usageJson", o.toString()).apply()
    }

    private fun loadUsage() {
        usageDay = prefs().getString("usageDay", today()) ?: today()
        if (usageDay != today()) { usageDay = today(); return }
        val str = prefs().getString("usageJson", null) ?: return
        try {
            val o = JSONObject(str)
            for (k in o.keys()) usage[k] = o.getInt(k)
        } catch (_: Exception) {}
    }

    private fun saveConfigCache(r: JSONObject) {
        prefs().edit().putString("configJson", r.toString()).apply()
    }

    private fun loadConfigCache() {
        val str = prefs().getString("configJson", null) ?: return
        try { applyConfig(JSONObject(str)) } catch (_: Exception) {}
    }

    private fun rolloverIfNewDay() {
        val t = today()
        if (t != usageDay) {
            usageDay = t
            usage.clear()
            globalGrant = 0
            perPkgGrant = emptyMap()
            saveUsage()
        }
    }

    // ---- helpers ----
    private fun today(): String = dayFmt.format(System.currentTimeMillis())

    private fun toMins(hhmm: String): Int {
        val parts = hhmm.split(":")
        return try { parts[0].toInt() * 60 + parts[1].toInt() } catch (_: Exception) { 0 }
    }

    private fun buildWhitelist() {
        val set = HashSet<String>()
        set.add(packageName)
        set.add("com.android.systemui")
        set.add("android")
        // every home-screen launcher
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        packageManager.queryIntentActivities(intent, 0).forEach {
            set.add(it.activityInfo.packageName)
        }
        whitelist = set
    }

    private fun toast(m: String) = Toast.makeText(this, m, Toast.LENGTH_SHORT).show()
}
