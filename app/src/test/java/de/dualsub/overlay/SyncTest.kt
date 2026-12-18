package de.dualsub.overlay

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files

/**
 * Transcripts and the phone's sync endpoint, end to end over a real socket.
 * Both are app-wide singletons, so this is one scenario in order.
 */
class SyncTest {

    private var now = 1_766_085_000_000L

    private fun call(method: String, path: String, code: String?, body: String? = null): Pair<Int, String> {
        val c = URL("http://127.0.0.1:${SyncServer.PORT}$path").openConnection() as HttpURLConnection
        c.requestMethod = method
        if (code != null) c.setRequestProperty("Authorization", "Bearer $code")
        if (body != null) {
            c.doOutput = true
            c.outputStream.use { it.write(body.toByteArray()) }
        }
        val status = c.responseCode
        val body = (if (status < 400) c.inputStream else c.errorStream)?.bufferedReader()?.readText() ?: ""
        c.disconnect()
        return status to body
    }

    private fun sessions(code: String) =
        JSONObject(call("GET", "/v1/sessions", code).second).getJSONArray("sessions")

    @Test
    fun sessionsFlowFromTvToPhone() {
        val files = Files.createTempDirectory("dualsub").toFile()
        Transcript.clock = { now }
        Transcript.init(File(files, "transcripts"), null, "de.dualsub.overlay")
        SyncServer.start(files)
        try {
            val code = File(files, "sync_code").readText()
            assertEquals(8, code.length)

            // No code, wrong code: nothing.
            assertEquals(401, call("GET", "/v1/sessions", null).first)
            assertEquals(401, call("GET", "/v1/sessions", "WRONGONE").first)

            // Two lines, one each way, make one open session.
            Transcript.record("DE", "Ich habe dem Mann geholfen.", "I helped the man.")
            now += 4_000
            Transcript.record("EN", "Where were you?", "Wo warst du?")
            Transcript.flush()
            var list = sessions(code)
            assertEquals(1, list.length())
            val first = list.getJSONObject(0)
            val id = first.getString("id")
            assertTrue(first.getBoolean("open"))
            assertEquals(2, first.getInt("lines"))
            assertEquals(4_000, first.getLong("last") - first.getLong("first"))

            // German stays German whichever way it was translated.
            val lines = call("GET", "/v1/sessions/$id", code).second.trim().lines().map { JSONObject(it) }
            assertEquals("Ich habe dem Mann geholfen.", lines[0].getString("de"))
            assertEquals("Wo warst du?", lines[1].getString("de"))
            assertEquals("Where were you?", lines[1].getString("en"))
            assertEquals("EN", lines[1].getString("src"))

            // Not deleted while it is still being written.
            assertEquals(409, call("DELETE", "/v1/sessions/$id", code).first)

            // 16 quiet minutes end it; then the phone can take it.
            now += 16 * 60_000
            assertFalse(sessions(code).getJSONObject(0).getBoolean("open"))
            assertEquals(204, call("DELETE", "/v1/sessions/$id", code).first)
            assertEquals(404, call("GET", "/v1/sessions/$id", code).first)
            assertEquals(0, sessions(code).length())

            // A line with no session open starts an automatic one; starting a
            // named session ends it.
            now += 1_000
            Transcript.record("DE", "Tschüss.", "Bye.")
            Transcript.flush()
            val auto = sessions(code).getJSONObject(0)
            assertTrue(auto.getBoolean("open"))
            assertFalse(auto.getBoolean("named"))
            now += 1_000
            val (status, started) = call("POST", "/v1/start", code, """{"name":"Tatort S12E3"}""")
            assertEquals(200, status)
            val named = JSONObject(started).getString("id")
            assertEquals("Tatort S12E3", JSONObject(started).getString("name"))
            list = sessions(code)
            assertEquals(2, list.length())
            assertFalse(list.getJSONObject(0).getBoolean("open"))

            // A named session survives a long pause...
            now += 1_000
            Transcript.record("DE", "Wer war das?", "Who was that?")
            now += 40 * 60_000
            Transcript.record("DE", "Keine Ahnung.", "No idea.")
            Transcript.flush()
            val n = sessions(code).getJSONObject(1)
            assertEquals(named, n.getString("id"))
            assertEquals("Tatort S12E3", n.getString("name"))
            assertTrue(n.getBoolean("open"))
            assertEquals(2, n.getInt("lines"))

            // ...and ends when the phone says so.
            val ended = JSONObject(call("POST", "/v1/end", code).second)
            assertEquals(named, ended.getString("ended"))
            assertEquals(2, ended.getInt("lines"))
            val closed = named
            assertNotNull(Transcript.file(closed))
            val header = JSONObject(call("GET", "/v1/sessions/$closed", code).second.lines()[0])
            assertEquals("Tatort S12E3", header.getString("name"))
            assertEquals("null", JSONObject(call("POST", "/v1/end", code).second).get("ended").toString())

            // Started and ended with nothing watched: nothing kept.
            val empty = JSONObject(call("POST", "/v1/start", code, "").second).getString("id")
            assertEquals(0, JSONObject(call("POST", "/v1/end", code).second).getInt("lines"))
            assertEquals(404, call("GET", "/v1/sessions/$empty", code).first)

            // A named session nobody ends stops after 3 quiet hours.
            call("POST", "/v1/start", code, """{"name":"Forgotten"}""")
            now += 1_000
            Transcript.record("DE", "Hallo.", "Hello.")
            Transcript.flush()
            now += 2 * 3600_000
            assertTrue(sessions(code).let { it.getJSONObject(it.length() - 1) }.getBoolean("open"))
            now += 3600_000 + 1
            assertFalse(sessions(code).let { it.getJSONObject(it.length() - 1) }.getBoolean("open"))

            assertEquals(400, call("POST", "/v1/start", code, "not json").first)

            // Only session files can be fetched.
            assertEquals(404, call("GET", "/v1/sessions/..%2Fsync_code", code).first)
            assertEquals(404, call("GET", "/v1/sessions/../sync_code", code).first)
            assertEquals(405, call("PUT", "/v1/sessions/$closed", code).first)
        } finally {
            SyncServer.stop()
        }
    }
}
