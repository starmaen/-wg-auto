package com.starsyria.lionproxi

import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

object ProxyImport {
    private const val MAX_BYTES = 2 * 1024 * 1024

    fun parse(text: String, source: String = "Imported"): List<ProxyProfile> {
        val raw = text.removePrefix("\uFEFF").trim()
        if (raw.isEmpty()) return emptyList()

        if (raw.startsWith("{") || raw.startsWith("[")) {
            val json = parseJson(raw, source)
            if (!json.isNullOrEmpty()) return json
        }

        return raw.lineSequence().mapIndexedNotNull { index, row ->
            val line = row.trim().trim('"', '\'', '[', ']', '(', ')')
            if (line.isBlank() || line.startsWith("#") ||
                line.startsWith("//") || line.startsWith(";")) null
            else parseLine(line, "$source ${index + 1}")
        }.distinctBy { "${it.host}:${it.port}:${it.username}" }.toList()
    }

    private fun parseJson(raw: String, source: String): List<ProxyProfile>? =
        runCatching {
            val array = if (raw.startsWith("[")) JSONArray(raw) else {
                val obj = JSONObject(raw)
                when {
                    obj.has("results") -> obj.getJSONArray("results")
                    obj.has("proxies") -> obj.getJSONArray("proxies")
                    else -> JSONArray().put(obj)
                }
            }
            (0 until array.length()).mapNotNull { i ->
                val obj = array.optJSONObject(i) ?: return@mapNotNull null
                val host = sequenceOf("proxy_address", "host", "ip", "address", "server")
                    .map { obj.optString(it, "") }
                    .firstOrNull { it.isNotBlank() && it != "null" }
                    ?: return@mapNotNull null
                val port = obj.optInt("port", 0).takeIf { it in 1..65535 }
                    ?: return@mapNotNull null
                make(
                    host, port,
                    obj.optString("username", ""),
                    obj.optString("password", ""),
                    "$source ${i + 1}"
                )
            }
        }.getOrNull()

    private fun parseLine(input: String, name: String): ProxyProfile? {
        if (input.any { it.isWhitespace() }) {
            val parts = input.trim().split(Regex("\\s+"), limit = 3)
            if (parts.size == 2 && parts[0].count { it == ':' } == 1 && ':' in parts[1]) {
                return parseLine(
                    "${parts[0]}:${parts[1].substringBefore(':')}:${parts[1].substringAfter(':')}",
                    name
                )
            }
            if (parts.size == 3 && parts[0].count { it == ':' } == 1) {
                return parseLine("${parts[0]}:${parts[1]}:${parts[2]}", name)
            }
        }

        if (input.contains("://")) {
            val uri = runCatching { Uri.parse(input) }.getOrNull() ?: return null
            if (uri.scheme?.lowercase() !in setOf("socks5", "socks5h", "socks")) return null
            val host = uri.host?.takeIf { it.isNotBlank() } ?: return null
            val port = uri.port.takeIf { it in 1..65535 } ?: return null
            val info = uri.userInfo.orEmpty()
            return make(
                host, port,
                Uri.decode(info.substringBefore(':')).takeUnless { info.isEmpty() }.orEmpty(),
                Uri.decode(info.substringAfter(':', "")),
                name
            )
        }

        if ('@' in input) {
            val auth = input.substringBeforeLast('@').split(':', limit = 2)
            val address = input.substringAfterLast('@').split(':')
            if (auth.size == 2 && address.size == 2) {
                val port = address[1].toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
                return make(address[0], port, auth[0], auth[1], name)
            }
        }

        val parts = if (input.contains(',')) input.split(',').map { it.trim() }
                    else input.split(':')
        if (parts.size != 2 && parts.size != 4) return null
        val port = parts[1].toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
        return make(
            parts[0].trim('"', '\''),
            port,
            if (parts.size == 4) parts[2] else "",
            if (parts.size == 4) parts[3] else "",
            name
        )
    }

    private fun make(host: String, port: Int, user: String, pass: String, name: String): ProxyProfile? {
        val cleanHost = host.trim().trim('[', ']')
        if (cleanHost.isBlank() || cleanHost.any { it.isWhitespace() }) return null
        val id = "import-" + UUID.nameUUIDFromBytes(
            "$cleanHost:$port:$user".toByteArray()
        )
        return ProxyProfile(
            id = id, name = name, host = cleanHost, port = port,
            username = user, password = pass
        )
    }

    suspend fun fetchHttpsFeed(feed: String): List<ProxyProfile> = withContext(Dispatchers.IO) {
        val uri = Uri.parse(feed.trim())
        require(uri.scheme.equals("https", true) && !uri.host.isNullOrBlank() && uri.userInfo == null) {
            "أدخل رابط HTTPS مباشرًا لقائمة عامة، دون كلمة مرور أو مفتاح داخل الرابط"
        }

        val connection = (URL(feed.trim()).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            instanceFollowRedirects = false
            connectTimeout = 15_000
            readTimeout = 20_000
            setRequestProperty("Accept", "text/plain, text/csv, application/json, */*")
            setRequestProperty("User-Agent", "WGAuto-LionProxi/1.0")
        }
        try {
            val code = connection.responseCode
            if (code !in 200..299) throw IllegalStateException("تعذر جلب المصدر (HTTP $code)")
            val output = java.io.ByteArrayOutputStream()
            connection.inputStream.use { input ->
                val buffer = ByteArray(8192)
                var total = 0
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    if (total > MAX_BYTES) throw IllegalStateException("ملف المصدر أكبر من 2MB")
                    output.write(buffer, 0, count)
                }
            }
            val proxies = parse(output.toByteArray().toString(Charsets.UTF_8), uri.host ?: "Feed")
            if (proxies.isEmpty()) throw IllegalStateException("لم أجد قائمة SOCKS5 مفهومة في المصدر")
            proxies
        } finally {
            connection.disconnect()
        }
    }
}
