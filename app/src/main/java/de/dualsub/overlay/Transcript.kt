package de.dualsub.overlay

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Every translated line, written down for the phone's vocabulary app
 * (docs/vocab-design.md).
 *
 * One JSON-lines file per session in files/transcripts/. The phone owns
 * sessions: it starts one with a name ("Tatort S12E3") and ends it when you
 * want the recap. Lines that come while none is open go into an automatic
 * session, so a forgotten "start" loses nothing.
 *
 * A session also ends by itself: a named one after [NAMED_GAP_MS] without a
 * line; an automatic one after [GAP_MS], or when a line comes from another
 * app. Any session ends when the overlay stops. The phone fetches ended
 * sessions through [SyncServer] and then deletes them.
 *
 * File format: a named session's first line is a header,
 * {"start":<ms>,"name":"..."}; every other line is one subtitle,
 * {"at":<ms>,"app":"...","src":"DE","de":"...","en":"..."}.
 *
 * Writes happen on one background thread of their own, never on the OCR or
 * translation threads.
 */
object Transcript {

    private const val GAP_MS = 15 * 60_000L
    private const val NAMED_GAP_MS = 3 * 3600_000L
    private const val MAX_BYTES = 20L * 1024 * 1024
    const val MAX_NAME = 100
    /** How far back to look for the app in front, the first time. */
    private const val APP_LOOKBACK_MS = 24 * 3600_000L
    private val ID = Regex("""\d{8}-\d{6}(-\d+)?""")

    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "transcript") }
    private var dir: File? = null
    private var usage: UsageStatsManager? = null
    private var ownPackage = ""
    /** Replaced in tests, to jump past the gaps. */
    internal var clock: () -> Long = System::currentTimeMillis

    // Guarded by this.
    private var openId: String? = null
    private var named = false           // started by the phone
    private var openName: String? = null
    private var openApp: String? = null
    private var openLines = 0
    private var lastAt = 0L
    // The app in front, as of the usage events read up to [appSeenUntil].
    private var app: String? = null
    private var appSeenUntil = 0L

    fun init(context: Context) = init(File(context.filesDir, "transcripts"),
        context.getSystemService(UsageStatsManager::class.java), context.packageName)

    @Synchronized
    internal fun init(folder: File, usage: UsageStatsManager?, ownPackage: String) {
        if (dir != null) return
        dir = folder.apply { mkdirs() }
        this.usage = usage
        this.ownPackage = ownPackage
    }

    /**
     * A new line went up. [source] is the language on screen ("DE" or "EN"),
     * [text] what was read, [translation] what was shown under it.
     */
    fun record(source: String, text: String, translation: String) {
        val at = clock()
        val (de, en) = if (source == "EN") translation to text else text to translation
        io.execute {
            try {
                append(at, source, de, en)
            } catch (e: Exception) {
                Diag.warn("Could not write the transcript: ${e.javaClass.simpleName} ${e.message ?: ""}")
            }
        }
    }

    class Ended(val id: String, val lines: Int)

    /**
     * Start a session called [name] (blank: unnamed), ending any open one.
     * Returns the new session's id.
     */
    fun start(name: String?): String? = onIo {
        val d = dir ?: return@onIo null
        close("a new session started")
        open(d, clock(), name?.trim()?.take(MAX_NAME)?.ifEmpty { null }, byPhone = true)
        openId
    }

    /** End the open session, after any lines still being written. */
    fun end(why: String): Ended? = onIo { close(why) }

    /** Wait for lines still being written. */
    internal fun flush() { onIo {} }

    private fun <T> onIo(block: () -> T): T? = try {
        io.submit<T> { synchronized(this) { block() } }.get()
    } catch (e: Exception) {
        null
    }

    /** "Tatort S12E3 · 213 lines", or null when no session is open. For the TV screen. */
    @Synchronized
    fun current(): String? {
        closeIfQuiet(clock())
        if (openId == null) return null
        val what = openName ?: if (named) "unnamed" else "automatic"
        return "$what  ·  $openLines ${if (openLines == 1) "line" else "lines"}"
    }

    /** Sessions on disk, oldest first. The open one has `open` true. */
    @Synchronized
    fun sessions(): List<JSONObject> {
        val d = dir ?: return emptyList()
        closeIfQuiet(clock())
        return files(d).map { f ->
            val id = f.nameWithoutExtension
            val rows = f.readLines().filter { it.isNotBlank() }.map { JSONObject(it) }
            val header = rows.firstOrNull()?.takeIf { it.has("start") }
            val lines = rows.filter { it.has("de") }
            JSONObject().apply {
                put("id", id)
                put("open", id == openId)
                put("named", header != null)
                header?.optString("name")?.takeIf { it.isNotEmpty() }?.let { put("name", it) }
                put("lines", lines.size)
                put("bytes", f.length())
                (header?.optLong("start") ?: lines.firstOrNull()?.optLong("at"))?.let { put("first", it) }
                lines.lastOrNull()?.let { put("last", it.optLong("at")) }
            }
        }
    }

    /** The file of session [id], or null if there is none. */
    @Synchronized
    fun file(id: String): File? {
        val d = dir ?: return null
        if (!ID.matches(id)) return null
        return File(d, "$id.jsonl").takeIf { it.isFile }
    }

    enum class Deleted { OK, MISSING, OPEN }

    /** The phone has stored session [id]: delete it here. */
    @Synchronized
    fun delete(id: String): Deleted {
        closeIfQuiet(clock())
        val f = file(id) ?: return Deleted.MISSING
        if (id == openId) return Deleted.OPEN
        return if (f.delete()) Deleted.OK else Deleted.MISSING
    }

    /** Ended sessions still waiting for the phone. */
    @Synchronized
    fun waiting(): Int {
        val d = dir ?: return 0
        closeIfQuiet(clock())
        return files(d).count { it.nameWithoutExtension != openId }
    }

    @Synchronized
    private fun append(at: Long, source: String, de: String, en: String) {
        val d = dir ?: return
        val app = foregroundApp(at)
        closeIfQuiet(at)
        // A named session is whatever the phone said it is, apps and all.
        if (openId != null && !named && app != null && openApp != null && app != openApp) {
            close("now watching $app")
        }
        if (openId == null) open(d, at, null, byPhone = false)
        if (openApp == null) openApp = app
        lastAt = at
        openLines++
        val line = JSONObject().apply {
            put("at", at)
            app?.let { put("app", it) }
            put("src", source)
            put("de", de)
            put("en", en)
        }
        File(d, "$openId.jsonl").appendText(line.toString() + "\n")
    }

    private fun open(d: File, at: Long, name: String?, byPhone: Boolean) {
        val id = newId(d, at)
        openId = id
        named = byPhone
        openName = name
        openApp = null
        openLines = 0
        lastAt = at
        trim(d)
        if (byPhone) {
            val header = JSONObject().put("start", at)
            name?.let { header.put("name", it) }
            File(d, "$id.jsonl").writeText(header.toString() + "\n")
        }
        Diag.info("Transcript $id started" + (name?.let { ": $it" } ?: if (byPhone) "" else " (automatic)"))
    }

    private fun close(why: String): Ended? {
        val id = openId ?: return null
        val lines = openLines
        openId = null
        // Started and ended with nothing watched: nothing to keep.
        if (lines == 0) dir?.let { File(it, "$id.jsonl").delete() }
        Diag.info("Transcript $id ended after $lines ${if (lines == 1) "line" else "lines"}: $why")
        return Ended(id, lines)
    }

    private fun closeIfQuiet(now: Long) {
        if (openId == null) return
        val gap = if (named) NAMED_GAP_MS else GAP_MS
        if (now - lastAt > gap) close("${gap / 60_000} min without subtitles")
    }

    /**
     * The app in front, from the usage events since the last look. Null when
     * the TV doesn't let DualSub see them (needs
     * `appops set de.dualsub.overlay GET_USAGE_STATS allow`).
     */
    private fun foregroundApp(now: Long): String? {
        val um = usage ?: return null
        val from = if (appSeenUntil == 0L) now - APP_LOOKBACK_MS else appSeenUntil
        try {
            val events = um.queryEvents(from, now)
            val e = UsageEvents.Event()
            while (events.hasNextEvent()) {
                events.getNextEvent(e)
                if (e.eventType == UsageEvents.Event.ACTIVITY_RESUMED && e.packageName != ownPackage) {
                    app = e.packageName
                }
            }
            appSeenUntil = now
        } catch (_: Exception) {
        }
        return app
    }

    private fun files(d: File): List<File> =
        (d.listFiles { f -> f.isFile && f.name.endsWith(".jsonl") } ?: emptyArray())
            .filter { ID.matches(it.nameWithoutExtension) }
            .sortedBy { it.name }

    private fun newId(d: File, at: Long): String {
        val base = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(Date(at))
        var id = base
        var n = 2
        while (File(d, "$id.jsonl").exists()) id = "$base-${n++}"
        return id
    }

    /** Drop the oldest ended sessions past [MAX_BYTES]: a phone that never syncs can't fill the TV. */
    private fun trim(d: File) {
        val all = files(d).filter { it.nameWithoutExtension != openId }.toMutableList()
        var total = files(d).sumOf { it.length() }
        while (total > MAX_BYTES && all.isNotEmpty()) {
            val f = all.removeAt(0)
            total -= f.length()
            if (f.delete()) Diag.warn("Transcript ${f.nameWithoutExtension} dropped: the phone hasn't fetched it and the TV keeps at most ${MAX_BYTES / 1024 / 1024} MB")
        }
    }
}
