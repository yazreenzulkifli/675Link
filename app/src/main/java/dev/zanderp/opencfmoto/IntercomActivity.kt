package dev.zanderp.opencfmoto

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity

/**
 * Intercom screen: remote control for [IntercomService], which keeps running with the screen off.
 * Name, session code, Start/Stop, rider list, hold-to-talk, open-mic latch, log.
 */
class IntercomActivity : AppCompatActivity(), IntercomManager.Listener {

    private lateinit var nameField: EditText
    private lateinit var codeField: EditText
    private lateinit var startBtn: Button
    private lateinit var status: TextView
    private lateinit var riders: TextView
    private lateinit var talkBtn: Button
    private lateinit var openMicBtn: Button
    private lateinit var wifiBox: android.widget.CheckBox
    private lateinit var windBox: android.widget.CheckBox
    private lateinit var roomBox: android.widget.CheckBox
    private lateinit var logView: TextView
    private lateinit var logScroll: android.widget.ScrollView

    private val svc get() = IntercomService.instance
    private val active get() = svc?.isRunning == true

    private val askPerms = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
        IntercomLog.log("PERMISSIONS result: $granted")
        // Notification permission is nice-to-have; everything else is required.
        val required = granted.filterKeys { it != Manifest.permission.POST_NOTIFICATIONS }
        if (required.values.all { it }) begin() else status.text = "Permissions needed (mic, Bluetooth, nearby)."
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "Intercom"
        val prefs = getSharedPreferences("intercom", Context.MODE_PRIVATE)
        val pad = (16 * resources.displayMetrics.density).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad * 2, pad, pad)
        }
        nameField = EditText(this).apply { hint = "Your name"; setText(prefs.getString("name", "")); setSingleLine() }
        codeField = EditText(this).apply { hint = "Session code (same for everyone)"; setText(prefs.getString("code", "")); setSingleLine() }
        startBtn = Button(this).apply { text = "Start"; setOnClickListener { if (active) end() else requestAndBegin() } }
        status = TextView(this).apply { text = "Not running"; setPadding(0, pad, 0, pad / 2) }
        riders = TextView(this).apply { text = "No riders connected"; textSize = 16f }
        openMicBtn = Button(this).apply {
            text = "Open mic: OFF"; isEnabled = false
            setOnClickListener { svc?.let { it.setOpenMic(!it.isOpenMic); refreshButtons() } }
        }
        talkBtn = Button(this).apply {
            text = "Hold to talk"; textSize = 20f; isEnabled = false
            setOnTouchListener { v, e ->
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> { svc?.setHoldTalking(true); text = "Talking…"; v.isPressed = true }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { svc?.setHoldTalking(false); text = "Hold to talk"; v.isPressed = false }
                }
                true
            }
        }
        logView = TextView(this).apply { textSize = 10f; typeface = android.graphics.Typeface.MONOSPACE; setTextIsSelectable(true) }
        logScroll = android.widget.ScrollView(this).apply { addView(logView) }
        wifiBox = android.widget.CheckBox(this).apply {
            text = "Wi-Fi boost (Auto: Bluetooth + Wi-Fi). Off = Bluetooth only"
            isChecked = prefs.getBoolean("wifi", false)
        }
        windBox = android.widget.CheckBox(this).apply {
            text = "Wind noise filter (untick if people can't hear you)"
            isChecked = prefs.getBoolean("wind", true)
            // Works live: takes effect immediately, even while the intercom is running.
            setOnCheckedChangeListener { _, on ->
                prefs.edit().putBoolean("wind", on).apply()
                svc?.windFilter = on
            }
        }
        roomBox = android.widget.CheckBox(this).apply {
            text = "Room test: up to 5 phones all linked (extra battery)"
            isChecked = prefs.getBoolean("room", false)
        }
        val clearBtn = Button(this).apply {
            text = "Clear log"
            setOnClickListener {
                IntercomLog.clear()
                logView.text = ""
                status.text = "Log cleared"
            }
        }
        val copyBtn = Button(this).apply {
            text = "Share log file"
            setOnClickListener { shareLogFile() }
        }
        IntercomLog.init(this)
        logView.text = IntercomLog.dump()

        root.addView(nameField); root.addView(codeField); root.addView(wifiBox); root.addView(windBox); root.addView(roomBox); root.addView(startBtn)
        root.addView(status); root.addView(riders, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(logScroll, LinearLayout.LayoutParams(-1, 0, 2f))
        root.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(copyBtn, LinearLayout.LayoutParams(0, -2, 1f))
            addView(clearBtn, LinearLayout.LayoutParams(0, -2, 1f))
        })
        root.addView(openMicBtn)
        root.addView(talkBtn, LinearLayout.LayoutParams(-1, pad * 8).apply { gravity = Gravity.BOTTOM })
        root.setOnApplyWindowInsetsListener { v, insets ->
            val bars = androidx.core.view.WindowInsetsCompat.toWindowInsetsCompat(insets, v)
                .getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            v.setPadding(pad, bars.top + pad, pad, bars.bottom + pad)
            insets
        }
        setContentView(root)
    }

    override fun onStart() {
        super.onStart()
        IntercomService.uiListener = this
        IntercomLog.onLine = { line ->
            runOnUiThread { logView.append(line + "\n"); logScroll.post { logScroll.fullScroll(android.view.View.FOCUS_DOWN) } }
        }
        logView.text = IntercomLog.dump()
        // Re-attach to a service that kept running while this screen was closed or the phone locked.
        svc?.let {
            status.text = it.status
            onRiders(it.riders)
        }
        refreshButtons()
    }

    override fun onStop() {
        IntercomService.uiListener = null
        IntercomLog.onLine = null
        super.onStop()
    }

    /** Shares the full session log as a .log file (Drive, Telegram, WhatsApp, email, …). */
    private fun shareLogFile() {
        try {
            val dir = java.io.File(cacheDir, "logs").apply { mkdirs() }
            val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US).format(java.util.Date())
            val dev = Build.MODEL.replace(Regex("[^A-Za-z0-9]+"), "_")
            val file = java.io.File(dir, "intercom-$dev-$stamp.log")
            val persisted = java.io.File(filesDir, "intercom.log")
            file.writeText(if (persisted.exists()) persisted.readText() else IntercomLog.dump())
            val uri = androidx.core.content.FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "675Link intercom log ($dev)")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            IntercomLog.log("SHARE log file ${file.name} (${file.length()} bytes)")
            startActivity(Intent.createChooser(send, "Share intercom log").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } catch (e: Exception) {
            status.text = "Share failed: $e"
        }
    }

    private fun refreshButtons() {
        val on = active
        startBtn.text = if (on) "Stop" else "Start"
        talkBtn.isEnabled = on
        openMicBtn.isEnabled = on
        openMicBtn.text = if (svc?.isOpenMic == true) "Open mic: ON (tap to mute)" else "Open mic: OFF"
    }

    private fun requestAndBegin() {
        val need = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 31) {
            need += listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_CONNECT)
        } else need += Manifest.permission.ACCESS_FINE_LOCATION
        if (Build.VERSION.SDK_INT >= 33) need += listOf(Manifest.permission.NEARBY_WIFI_DEVICES, Manifest.permission.POST_NOTIFICATIONS)
        val missing = need.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) begin() else askPerms.launch(missing.toTypedArray())
    }

    private fun begin() {
        val code = codeField.text.toString().trim()
        if (code.isEmpty()) { status.text = "Enter a session code first."; return }
        val name = nameField.text.toString()
        getSharedPreferences("intercom", Context.MODE_PRIVATE).edit()
            .putString("name", name).putString("code", code).apply()
        val wifi = wifiBox.isChecked
        getSharedPreferences("intercom", Context.MODE_PRIVATE).edit().putBoolean("wifi", wifi).apply()
        getSharedPreferences("intercom", Context.MODE_PRIVATE).edit().putBoolean("room", roomBox.isChecked).apply()
        IntercomService.start(this, code, name, wifi, windBox.isChecked, roomBox.isChecked)
        startBtn.text = "Stop"; talkBtn.isEnabled = true; openMicBtn.isEnabled = true
        status.text = "Starting…"
    }

    private fun end() {
        IntercomService.stop(this)
        startBtn.text = "Start"; talkBtn.isEnabled = false; openMicBtn.isEnabled = false
        openMicBtn.text = "Open mic: OFF"
    }

    override fun onRiders(names: List<String>) = runOnUiThread {
        riders.text = if (names.isEmpty()) "No riders connected" else "Connected:\n" + names.joinToString("\n") { "• $it" }
    }

    override fun onStatus(text: String) = runOnUiThread { status.text = text; refreshButtons() }

    override fun onTalking(names: Set<String>) = runOnUiThread {
        if (names.isNotEmpty()) status.text = "Talking: " + names.joinToString()
    }

    companion object {
        fun start(ctx: Context) = ctx.startActivity(Intent(ctx, IntercomActivity::class.java))
    }
}
