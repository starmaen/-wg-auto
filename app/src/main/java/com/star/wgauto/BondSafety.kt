package com.star.wgauto

import java.net.URI

/** لا تُرسل بيانات اعتماد المُرحّل عبر WebSocket غير مشفّر أو URL يحوي معلومات دخول. */
internal fun secureRelayUrl(raw: String): String {
    val input = raw.trim()
    if (input.isEmpty()) return ""
    val address = when {
        input.startsWith("https://", ignoreCase = true) -> "wss://" + input.substring(8)
        input.startsWith("wss://", ignoreCase = true) -> "wss://" + input.substring(6)
        input.contains("://") -> return ""
        else -> "wss://$input"
    }
    return try {
        val uri = URI(address)
        if (uri.host.isNullOrBlank() || uri.userInfo != null || uri.fragment != null || uri.query != null ||
            uri.port !in -1..65535 || uri.port == 0) return ""
        val base = address.trimEnd('/')
        if (uri.path.isNullOrEmpty() || uri.path == "/") "$base/m" else base
    } catch (e: Exception) {
        ""
    }
}

/** A destination must be unambiguous and match both the original and REDIRECT reply tuples. */
internal fun resolveConntrack(dump: String, ip: String, sourcePort: Int, proxyPort: Int): Pair<String, Int>? {
    if (dump.isEmpty() || sourcePort !in 1..65535 || proxyPort !in 1..65535) return null
    val strict = Regex("src=${Regex.escape(ip)} dst=(\\S+) sport=$sourcePort dport=(\\d+) .*sport=$proxyPort dport=$sourcePort(?:\\s|$)")
    val matches = mutableSetOf<Pair<String, Int>>()
    for (line in dump.lineSequence()) {
        if (!line.contains(" tcp ") || line.contains(" TIME_WAIT ") || line.contains(" CLOSE ")) continue
        val m = strict.find(line) ?: continue
        val host = m.groupValues[1]
        val port = m.groupValues[2].toIntOrNull() ?: continue
        if (!host.startsWith("127.") && port != proxyPort && port in 1..65535) matches.add(host to port)
    }
    return matches.singleOrNull()
}
