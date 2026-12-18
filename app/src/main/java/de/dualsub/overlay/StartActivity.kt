package de.dualsub.overlay

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * The app's one screen: a remote-friendly on/off toggle, plus what the app has
 * been doing -- the recent events, newest first, and a status line -- so a
 * problem can be seen on the TV without a laptop and adb.
 *
 * Turning it on returns straight to whatever was playing. From adb:
 *   am start -n de.dualsub.overlay/.StartActivity --es action start|stop
 * With `appops set de.dualsub.overlay PROJECT_MEDIA allow` the screen-capture
 * consent dialog is skipped.
 */
class StartActivity : Activity() {

    private lateinit var status: TextView
    private lateinit var stats: TextView
    private lateinit var error: TextView
    private lateinit var sync: TextView
    private var syncWhere = ""
    private lateinit var events: TextView
    private lateinit var eventScroll: ScrollView
    private lateinit var toggle: Button
    private lateinit var direction: Button
    private lateinit var autostart: Button
    private val main = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() {
            refresh()
            main.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Diag.init(this)
        Direction.load(this)
        Transcript.init(this)
        when (intent.getStringExtra("action")) {
            "stop" -> { stop(); finish(); return }
            "bench" -> {
                startForegroundService(Intent(this, CaptureService::class.java)
                    .putExtra(CaptureService.EXTRA_BENCH, true)
                    .putExtra(CaptureService.EXTRA_OMP, intent.getIntExtra(CaptureService.EXTRA_OMP, 2))
                    .putExtra(CaptureService.EXTRA_ENGINES, intent.getIntExtra(CaptureService.EXTRA_ENGINES, 2)))
                finish(); return
            }
            "start" -> { if (!CaptureService.running) requestCapture() else finish(); return }
        }
        setContentView(layout())
        toggle.requestFocus()
        // Show which translator is in use (and DeepL's usage) even while the overlay is off.
        if (Diag.usage.isEmpty()) {
            Thread { Translator(filesDir).warmUp() }.start()
        }
    }

    override fun onResume() {
        super.onResume()
        visible = true
        val ip = SyncServer.addresses().firstOrNull()
        syncWhere = "${ip ?: "this TV"}:${SyncServer.PORT}  ·  code ${SyncServer.code(this)}"
        if (::status.isInitialized) main.post(ticker)
    }

    override fun onPause() {
        visible = false
        main.removeCallbacks(ticker)
        super.onPause()
    }

    private fun layout() = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        setBackgroundColor(Color.rgb(0x12, 0x12, 0x14))
        setPadding(dp(48), dp(40), dp(48), dp(32))

        // Left: name, state, the toggle.
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            addView(text("DualSub", 34f, Overlay.COLOUR))
            addView(text("English under any app's German subtitles", 13f, GREY).apply {
                setPadding(0, dp(4), 0, dp(28))
            })
            status = text("", 18f, GREY).apply { setPadding(0, 0, 0, dp(16)) }
            addView(status)
            toggle = Button(context).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                minWidth = dp(180)
                setOnClickListener { onToggle() }
            }
            addView(toggle)
            addView(text("Subtitles", 13f, GREY).apply { setPadding(0, dp(24), 0, dp(4)) })
            // Applies from the next line, no restart needed.
            direction = Button(context).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                minWidth = dp(180)
                isAllCaps = false
                setOnClickListener {
                    Direction.next(context)
                    Diag.info("Subtitles: ${Direction.label()}")
                    refresh()
                }
            }
            addView(direction)
            addView(text("Start after reboot", 13f, GREY).apply { setPadding(0, dp(24), 0, dp(4)) })
            autostart = Button(context).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                minWidth = dp(180)
                isAllCaps = false
                setOnClickListener {
                    Autostart.toggle(context)
                    Diag.info("Start after reboot: ${Autostart.label(context)}")
                    refresh()
                }
            }
            addView(autostart)
            // A shortcut, not the setting itself: on Android 11 setProcessLimit
            // also reads DeviceConfig as the caller, and READ_DEVICE_CONFIG is
            // signature|preinstalled, so a sideloaded app can't set the limit.
            addView(text("TV slow? Background process limit", 13f, GREY).apply { setPadding(0, dp(24), 0, dp(4)) })
            addView(Button(context).apply {
                text = "Developer options"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                minWidth = dp(180)
                isAllCaps = false
                setOnClickListener {
                    try {
                        startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
                    } catch (e: android.content.ActivityNotFoundException) {
                        Diag.warn("Developer options are not available on this TV")
                    }
                }
            })
        }, LinearLayout.LayoutParams(dp(300), LinearLayout.LayoutParams.MATCH_PARENT))

        // Right: status line, last error, recent events.
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(32), 0, 0, 0)
            stats = text("", 13f, LIGHT).apply { setPadding(0, 0, 0, dp(6)) }
            addView(stats)
            error = text("", 13f, RED).apply { setPadding(0, 0, 0, dp(6)) }
            addView(error)
            sync = text("", 13f, GREY).apply { setPadding(0, 0, 0, dp(6)) }
            addView(sync)
            addView(text("Recent events, newest first  ·  press → to scroll", 11f, GREY).apply {
                setPadding(0, dp(6), 0, dp(4))
            })
            events = text("", 11f, LIGHT).apply {
                typeface = Typeface.MONOSPACE
                setLineSpacing(0f, 1.1f)
                setPadding(dp(6), dp(4), dp(6), dp(4))
            }
            eventScroll = ScrollView(context).apply {
                addView(events)
                // Reached with the remote's right key; up/down scroll a few
                // lines at a time, left goes back to the buttons.
                isFocusable = true
                isVerticalScrollBarEnabled = true
                setOnFocusChangeListener { _, has ->
                    setBackgroundColor(if (has) FOCUSED else Color.TRANSPARENT)
                    if (!has) { scrollTo(0, 0); refresh() }
                }
                setOnKeyListener { _, code, ev ->
                    val step = events.lineHeight * SCROLL_LINES
                    when (code) {
                        KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                            if (ev.action == KeyEvent.ACTION_DOWN)
                                smoothScrollBy(0, if (code == KeyEvent.KEYCODE_DPAD_UP) -step else step)
                            true
                        }
                        KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_PAGE_DOWN -> {
                            if (ev.action == KeyEvent.ACTION_DOWN)
                                pageScroll(if (code == KeyEvent.KEYCODE_PAGE_UP) android.view.View.FOCUS_UP else android.view.View.FOCUS_DOWN)
                            true
                        }
                        else -> false
                    }
                }
            }
            addView(eventScroll, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f))
    }

    private fun refresh() {
        val on = CaptureService.running
        status.text = if (on) "● Active" else "Off"
        status.setTextColor(if (on) Overlay.COLOUR else GREY)
        toggle.text = if (on) "Turn off" else "Turn on"
        direction.text = Direction.label()
        autostart.text = Autostart.label(this)

        val parts = ArrayList<String>()
        if (on || Diag.translated > 0) {
            parts += "${Diag.translated} ${if (Diag.translated == 1) "line" else "lines"} translated"
            Diag.medianDelayMs()?.let { parts += "typical delay %.1f s".format(it / 1000.0) }
            if (Diag.skipped > 0) parts += "${Diag.skipped} unclear ${if (Diag.skipped == 1) "read" else "reads"} skipped"
        }
        if (Diag.usage.isNotEmpty()) parts += Diag.usage
        stats.text = parts.joinToString("  ·  ")
        val waiting = Transcript.waiting()
        sync.text = (Transcript.current()?.let { "Recording: $it\n" } ?: "") +
                "Phone sync: $syncWhere" +
                (if (on) "" else "  (while on)") +
                (if (waiting > 0) "  ·  $waiting ${if (waiting == 1) "session" else "sessions"} waiting" else "")
        error.text = Diag.lastError.let { if (it.isEmpty()) "" else "Last error: $it" }
        // Hold the list still while it is being read: new lines go on top and
        // would push what's on screen down.
        if (eventScroll.hasFocus() && eventScroll.scrollY > 0) return
        events.text = Diag.recent(EVENT_LINES).joinToString("\n")
            .ifEmpty { "Nothing yet. Turn it on and play something with German subtitles." }
    }

    private fun onToggle() {
        if (CaptureService.running) {
            stop()
            // The service finishes tearing down on its own thread.
            main.postDelayed({ refresh() }, 400)
        } else {
            requestCapture()
        }
    }

    private fun stop() = stopService(Intent(this, CaptureService::class.java))

    private fun requestCapture() {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        @Suppress("DEPRECATION")
        startActivityForResult(mpm.createScreenCaptureIntent(), REQUEST)
    }

    @Deprecated("Activity result API is overkill for one request")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST && resultCode == RESULT_OK && data != null) {
            val service = Intent(this, CaptureService::class.java)
                .putExtra(CaptureService.EXTRA_RESULT_CODE, resultCode)
                .putExtra(CaptureService.EXTRA_DATA, data)
            intent.extras?.let { extras ->
                if (extras.containsKey(CaptureService.EXTRA_SCALE))
                    service.putExtra(CaptureService.EXTRA_SCALE, extras.getFloat(CaptureService.EXTRA_SCALE))
                if (extras.containsKey(CaptureService.EXTRA_OMP))
                    service.putExtra(CaptureService.EXTRA_OMP, extras.getInt(CaptureService.EXTRA_OMP))
                if (extras.containsKey(CaptureService.EXTRA_ENGINES))
                    service.putExtra(CaptureService.EXTRA_ENGINES, extras.getInt(CaptureService.EXTRA_ENGINES))
                if (extras.containsKey(CaptureService.EXTRA_NICE))
                    service.putExtra(CaptureService.EXTRA_NICE, extras.getInt(CaptureService.EXTRA_NICE))
            }
            startForegroundService(service)
            finish()        // back to whatever was playing
        } else {
            Diag.warn("Screen capture refused")
            if (::status.isInitialized) refresh() else finish()
        }
    }

    private fun text(s: String, sp: Float, colour: Int) = TextView(this).apply {
        text = s
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        setTextColor(colour)
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    companion object {
        /** This screen is up: nothing to translate, and its own text is not a subtitle. */
        @Volatile var visible = false
            private set
        private const val REQUEST = 1
        /** All Diag keeps; the list scrolls. */
        private const val EVENT_LINES = 300
        private const val SCROLL_LINES = 5
        private val FOCUSED = Color.rgb(0x22, 0x22, 0x28)
        private val GREY = Color.rgb(0x9A, 0x9A, 0xA0)
        private val LIGHT = Color.rgb(0xD8, 0xD8, 0xDC)
        private val RED = Color.rgb(0xFF, 0x8A, 0x80)
    }
}
