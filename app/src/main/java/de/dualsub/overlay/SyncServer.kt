package de.dualsub.overlay

import android.content.Context
import android.os.Process
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Lets the phone fetch the transcripts (docs/vocab-design.md, part 2).
 *
 *   POST   /v1/start           {"name":"Tatort S12E3"}: start a session, ending any open one
 *   POST   /v1/end             end the open session: {"ended":"<id>","lines":n} or {"ended":null}
 *   GET    /v1/sessions        list, oldest first
 *   GET    /v1/sessions/<id>   one transcript, JSON lines
 *   DELETE /v1/sessions/<id>   the phone has it: delete it here (409 while open)
 *
 * Every request needs `Authorization: Bearer <code>`, the code shown on the
 * app's screen. A tiny HTTP/1.1 server, one request per connection: the phone
 * is the only client and asks for little.
 */
object SyncServer {

    const val PORT = 8723
    private const val CODE_LENGTH = 8
    // No 0/O, 1/I/L: the code is typed from the TV screen.
    private const val CODE_CHARS = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"
    private const val MAX_HEADER_BYTES = 8192
    private const val MAX_BODY_BYTES = 4096
    private const val TIMEOUT_MS = 10_000

    private var socket: ServerSocket? = null
    private var pool: ExecutorService? = null
    @Volatile private var expected: ByteArray = ByteArray(0)

    fun start(context: Context) = start(context.filesDir)

    @Synchronized
    internal fun start(filesDir: File) {
        if (socket != null) return
        expected = "Bearer ${code(filesDir)}".toByteArray()
        val ss = try {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(PORT))
            }
        } catch (e: Exception) {
            Diag.warn("Phone sync unavailable, port $PORT: ${e.message}")
            return
        }
        socket = ss
        val workers = Executors.newFixedThreadPool(2) { r ->
            Thread({ Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND); r.run() }, "sync")
        }
        pool = workers
        Thread({
            while (!ss.isClosed) {
                val s = try { ss.accept() } catch (_: SocketException) { break } catch (_: Exception) { continue }
                try { workers.execute { handle(s) } } catch (_: Exception) { s.close() }
            }
        }, "sync-accept").start()
    }

    @Synchronized
    fun stop() {
        try { socket?.close() } catch (_: Exception) {}
        socket = null
        pool?.shutdownNow()
        pool = null
    }

    /** The code the phone must send, made on first use and kept in files/sync_code. */
    fun code(context: Context): String = code(context.filesDir)

    private fun code(filesDir: File): String {
        val f = File(filesDir, "sync_code")
        f.takeIf { it.isFile }?.readText()?.trim()?.takeIf { it.length == CODE_LENGTH }?.let { return it }
        val rnd = SecureRandom()
        val c = String(CharArray(CODE_LENGTH) { CODE_CHARS[rnd.nextInt(CODE_CHARS.length)] })
        f.writeText(c)
        return c
    }

    /** Where the phone can reach this TV: its IPv4 addresses (Tailscale, LAN). */
    fun addresses(): List<String> = try {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .map { it.hostAddress ?: "" }
            .filter { it.isNotEmpty() }
            .sortedBy { if (it.startsWith("100.")) 0 else 1 }   // Tailscale first
    } catch (_: Exception) {
        emptyList()
    }

    private fun handle(s: Socket) {
        s.use {
            try {
                s.soTimeout = TIMEOUT_MS
                val input = BufferedInputStream(s.getInputStream())
                val out = s.getOutputStream()
                val request = readLine(input) ?: return
                val parts = request.split(" ")
                if (parts.size < 2) return respond(out, 400)
                val method = parts[0]
                val path = parts[1].substringBefore('?')
                var auth = ""
                var length = 0
                var headerBytes = 0
                while (true) {
                    val h = readLine(input) ?: return
                    if (h.isEmpty()) break
                    headerBytes += h.length
                    if (headerBytes > MAX_HEADER_BYTES) return respond(out, 431)
                    if (h.startsWith("authorization:", ignoreCase = true)) auth = h.substringAfter(':').trim()
                    if (h.startsWith("content-length:", ignoreCase = true))
                        length = h.substringAfter(':').trim().toIntOrNull() ?: return respond(out, 400)
                }
                if (!MessageDigest.isEqual(auth.toByteArray(), expected)) return respond(out, 401)
                if (length !in 0..MAX_BODY_BYTES) return respond(out, 413)
                val body = ByteArray(length)
                var got = 0
                while (got < length) {
                    val n = input.read(body, got, length - got)
                    if (n < 0) return respond(out, 400)
                    got += n
                }
                route(method, path, String(body, Charsets.UTF_8), out)
            } catch (_: Exception) {
                // The phone went away mid-request; nothing to clean up.
            }
        }
    }

    private fun route(method: String, path: String, body: String, out: OutputStream) {
        val session = path.removePrefix("/v1/sessions/").takeIf { it != path && it.isNotEmpty() }
        when {
            path == "/v1/sessions" -> {
                if (method != "GET") return respond(out, 405)
                json(out, JSONObject().put("sessions", JSONArray(Transcript.sessions())))
            }
            session != null && method == "GET" -> {
                val f = Transcript.file(session) ?: return respond(out, 404)
                respond(out, 200, "application/x-ndjson", f.readBytes())
            }
            session != null && method == "DELETE" -> when (Transcript.delete(session)) {
                Transcript.Deleted.OK -> {
                    Diag.info("Transcript $session handed to the phone")
                    respond(out, 204)
                }
                Transcript.Deleted.OPEN -> respond(out, 409)
                Transcript.Deleted.MISSING -> respond(out, 404)
            }
            session != null -> respond(out, 405)
            path == "/v1/start" -> {
                if (method != "POST") return respond(out, 405)
                val name = try {
                    if (body.isBlank()) null else JSONObject(body).optString("name").takeIf { it.isNotBlank() }
                } catch (_: Exception) {
                    return respond(out, 400)
                }
                val id = Transcript.start(name) ?: return respond(out, 500)
                json(out, JSONObject().put("id", id).put("name", name ?: JSONObject.NULL))
            }
            path == "/v1/end" -> {
                if (method != "POST") return respond(out, 405)
                val ended = Transcript.end("the phone asked")
                json(out, JSONObject()
                    .put("ended", ended?.id ?: JSONObject.NULL)
                    .put("lines", ended?.lines ?: 0))
            }
            else -> respond(out, 404)
        }
    }

    private fun json(out: OutputStream, o: JSONObject) =
        respond(out, 200, "application/json", o.toString().toByteArray())

    private fun respond(out: OutputStream, status: Int, type: String? = null, body: ByteArray = ByteArray(0)) {
        val reason = when (status) {
            200 -> "OK"; 204 -> "No Content"; 400 -> "Bad Request"; 401 -> "Unauthorized"
            404 -> "Not Found"; 405 -> "Method Not Allowed"; 409 -> "Conflict"; 413 -> "Content Too Large"
            431 -> "Request Header Fields Too Large"; 500 -> "Internal Server Error"; else -> "Error"
        }
        val head = StringBuilder("HTTP/1.1 $status $reason\r\n")
        if (type != null) head.append("Content-Type: $type; charset=utf-8\r\n")
        head.append("Content-Length: ${body.size}\r\nConnection: close\r\n\r\n")
        out.write(head.toString().toByteArray())
        out.write(body)
        out.flush()
    }

    /** One header line without its CRLF; null at end of stream or if absurdly long. */
    private fun readLine(input: InputStream): String? {
        val buf = StringBuilder()
        while (true) {
            val b = input.read()
            if (b == -1) return if (buf.isEmpty()) null else buf.toString()
            if (b == '\n'.code) return buf.toString().trimEnd('\r')
            buf.append(b.toChar())
            if (buf.length > MAX_HEADER_BYTES) return null
        }
    }
}
