package de.dualsub.overlay

import android.util.LruCache
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * One subtitle at a time, with a cache for lines that recur.
 *
 * Azure Translator when files/azure_key exists (key on the first line, the
 * resource's region on the second), otherwise DeepL from files/deepl_key. Both
 * are put in the app's private storage over `adb shell run-as` by set-key.sh,
 * so a key never travels as a command-line argument.
 */
class Translator(private val filesDir: File) {

    private enum class Provider(val label: String) { AZURE("Azure"), DEEPL("DeepL") }

    private val azure: List<String>? = readLines(File(filesDir, "azure_key"))
        ?.takeIf { it.size >= 2 }
    private val deepl: String? = readLines(File(filesDir, "deepl_key"))?.first()
    private val provider = when {
        azure != null -> Provider.AZURE
        deepl != null -> Provider.DEEPL
        else -> null
    }
    private val cache = LruCache<String, String>(500)
    var charsSent = 0
        private set

    val ready get() = provider != null

    /** "Azure" or "DeepL", for log lines; "translator" when there is no key. */
    val name get() = provider?.label ?: "translator"

    fun cached(text: String, source: String): String? = cache.get("$source|$text")

    /**
     * [text] in [source] ("DE" or "EN") into the other language. Blocking;
     * call off the main thread. Returns null on failure.
     */
    fun translate(text: String, source: String): String? {
        cache.get("$source|$text")?.let { return it }
        val out = when (provider) {
            Provider.AZURE -> azure(text, source)
            Provider.DEEPL -> deepl(text, source)
            null -> null
        } ?: return null
        charsSent += text.length
        if (provider == Provider.AZURE) countAzure(text.length)
        cache.put("$source|$text", out)
        return out
    }

    private fun azure(text: String, source: String): String? {
        val (key, region) = azure!!
        val from = source.lowercase()
        val to = if (source == "EN") "de" else "en"
        val conn = URL("https://api.cognitive.microsofttranslator.com/translate" +
                "?api-version=3.0&from=$from&to=$to&textType=plain").openConnection() as HttpURLConnection
        val body = JSONArray().put(JSONObject().put("Text", text)).toString()
        return try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 4000
            conn.readTimeout = 6000
            conn.doOutput = true
            conn.setRequestProperty("Ocp-Apim-Subscription-Key", key)
            conn.setRequestProperty("Ocp-Apim-Subscription-Region", region)
            conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            conn.outputStream.use { it.write(body.toByteArray()) }
            if (conn.responseCode != 200) {
                val err = conn.errorStream?.use { it.bufferedReader().readText() }.orEmpty()
                val code = runCatching { JSONObject(err).getJSONObject("error").optInt("code") }
                    .getOrDefault(0)
                Diag.error("Azure refused (HTTP ${conn.responseCode}${explainAzure(conn.responseCode, code)})")
                return null
            }
            // Reading the body to the end (and not calling disconnect) lets the
            // connection go back to the keep-alive pool: no TLS handshake per line.
            val json = conn.inputStream.bufferedReader().use { it.readText() }
            JSONArray(json).getJSONObject(0).getJSONArray("translations")
                .getJSONObject(0).getString("text")
        } catch (e: Exception) {
            Diag.error("Azure unreachable", e)
            null
        }
    }

    private fun deepl(text: String, source: String): String? {
        val k = deepl!!
        val body = "text=" + URLEncoder.encode(text, "UTF-8") +
                "&source_lang=" + source + "&target_lang=" + Direction.targetFor(source) +
                "&preserve_formatting=1"
        val conn = URL("https://${deeplHost(k)}/v2/translate").openConnection() as HttpURLConnection
        return try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 4000
            conn.readTimeout = 6000
            conn.doOutput = true
            conn.setRequestProperty("Authorization", "DeepL-Auth-Key $k")
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            conn.outputStream.use { it.write(body.toByteArray()) }
            if (conn.responseCode != 200) {
                Diag.error("DeepL refused (HTTP ${conn.responseCode}${explainDeepl(conn.responseCode)})")
                conn.errorStream?.use { it.readBytes() }
                return null
            }
            val json = conn.inputStream.bufferedReader().use { it.readText() }
            JSONObject(json).getJSONArray("translations").getJSONObject(0).getString("text")
        } catch (e: Exception) {
            Diag.error("DeepL unreachable", e)
            null
        }
    }

    private fun explainAzure(http: Int, code: Int) = when {
        http == 401 -> ": key or region rejected"
        http == 403 || code in 403000..403999 -> ": free quota used up"
        http == 429 -> ": too many requests"
        else -> if (code != 0) ", code $code" else ""
    }

    private fun explainDeepl(code: Int) = when (code) {
        403 -> ": key rejected"
        429 -> ": too many requests"
        456 -> ": quota used up (monthly, or the key's own limit)"
        else -> ""
    }

    /**
     * Opens the connection early. With Azure, translates one short word so a
     * wrong key or region shows up before the first subtitle; Azure has no
     * usage endpoint. With DeepL, logs this month's usage.
     */
    fun warmUp() {
        when (provider) {
            Provider.AZURE -> awaitNetwork(AZURE_HOST)
            Provider.DEEPL -> awaitNetwork(deeplHost(deepl!!))
            null -> {}
        }
        when (provider) {
            Provider.AZURE -> {
                if (azure("ok", "EN") != null) {
                    countAzure(2)
                    Diag.info("Azure Translator ready (region ${azure!![1]})")
                }
            }
            Provider.DEEPL -> deeplUsage()
            null -> {}
        }
    }

    /**
     * Started after a reboot, the overlay can be up before the network and the
     * VPN are, and the first request would fail and turn the dot red. Waits up
     * to a minute for the host to resolve; after that, the normal error shows.
     */
    private fun awaitNetwork(host: String) {
        repeat(NETWORK_TRIES) { i ->
            try {
                java.net.InetAddress.getByName(host)
                if (i > 0) Diag.info("Network up after ${i * NETWORK_WAIT_MS / 1000} s")
                return
            } catch (_: Exception) {
                if (i == 0) Diag.info("Waiting for the network…")
                Thread.sleep(NETWORK_WAIT_MS)
            }
        }
    }

    private fun deeplUsage() {
        val k = deepl!!
        try {
            val conn = URL("https://${deeplHost(k)}/v2/usage").openConnection() as HttpURLConnection
            conn.connectTimeout = 4000
            conn.readTimeout = 6000
            conn.setRequestProperty("Authorization", "DeepL-Auth-Key $k")
            val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
            val used = json.optLong("character_count")
            val limit = json.optLong("character_limit")
            Diag.usage = "DeepL %,d of %,d this month".format(used, limit)
            Diag.info("DeepL: %,d of %,d characters used this month".format(used, limit))
        } catch (e: Exception) {
            Diag.error("DeepL unreachable at start", e)
        }
    }

    /**
     * Azure has no usage endpoint a key can read, so the characters sent are
     * counted here, per calendar month, in files/azure_chars ("2026-12 12345").
     * Only this TV's use is counted; the Azure portal's Metrics page has the
     * real figure.
     */
    private fun countAzure(chars: Int) = synchronized(AZURE_COUNT_LOCK) {
        val f = File(filesDir, "azure_chars")
        val month = java.text.SimpleDateFormat("yyyy-MM", java.util.Locale.ROOT).format(java.util.Date())
        val saved = runCatching { f.readText().trim().split(" ") }.getOrNull()
        val before = if (saved?.size == 2 && saved[0] == month) saved[1].toLongOrNull() ?: 0 else 0
        val total = before + chars
        runCatching { f.writeText("$month $total") }
        Diag.usage = "Azure ~%,d of %,d this month".format(total, AZURE_FREE_CHARS)
    }

    private companion object {
        val AZURE_COUNT_LOCK = Any()
        const val AZURE_FREE_CHARS = 2_000_000L
        const val AZURE_HOST = "api.cognitive.microsofttranslator.com"
        const val NETWORK_TRIES = 20
        const val NETWORK_WAIT_MS = 3000L
        fun deeplHost(k: String) = if (k.endsWith(":fx")) "api-free.deepl.com" else "api.deepl.com"

        fun readLines(f: File): List<String>? = f.takeIf { it.exists() }?.readLines()
            ?.map { it.trim() }?.filter { it.isNotEmpty() }?.takeIf { it.isNotEmpty() }
    }
}
