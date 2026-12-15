package com.starsyria.lionproxi

import org.json.JSONObject
import java.util.UUID

data class ProxyProfile(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val host: String,
    val port: Int,
    val username: String = "",
    val password: String = "",
    val expiry: Long = 0L, // end of the subscription (epoch millis), 0 = unknown
    val fails: Int = 0, // consecutive failed tests (individual OR group) — reset by the first success
    val lastMs: Long = 0L, // latency of the last test (-1 = failed, 0 = never tested)
    val lastTest: Long = 0L, // epoch millis of the last test (0 = never tested)
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("name", name).put("host", host).put("port", port)
        .put("username", username).put("password", password).put("expiry", expiry)
        .put("fails", fails).put("lastMs", lastMs).put("lastTest", lastTest)

    /** هل جُرِّب هذا البروكسي سابقاً؟ */
    val tested: Boolean get() = lastTest > 0L

    companion object {
        fun fromJson(o: JSONObject) = ProxyProfile(
            id = o.getString("id"),
            name = o.getString("name"),
            host = o.getString("host"),
            port = o.getInt("port"),
            username = o.optString("username", ""),
            password = o.optString("password", ""),
            expiry = o.optLong("expiry", 0L),
            fails = o.optInt("fails", 0),
            lastMs = o.optLong("lastMs", 0L),
            lastTest = o.optLong("lastTest", 0L),
        )
    }
}

enum class SplitMode { ALL, ONLY, EXCEPT }
enum class DnsMode { PROXY, CUSTOM }

data class AppSettings(
    val splitMode: SplitMode = SplitMode.ALL,
    val splitApps: Set<String> = emptySet(),
    val dnsMode: DnsMode = DnsMode.PROXY,
    val customDns: String = "1.1.1.1",
    val mtu: Int = 1500,
    val ipv6: Boolean = false,
    val udpRelay: Boolean = true,
    val relayPort: Int = 8080,
    val killSwitch: Boolean = true,
    val autoReconnect: Boolean = true,
    val failover: Boolean = true,
    val appLock: Boolean = false,
    val secureScreen: Boolean = true,
    val advanced: Boolean = false,
    val advTransparent: Boolean = false,
    val advGuard: Boolean = true,
    val advIpv6Off: Boolean = false,
    // ---- الانتقاء والحذف التلقائي (Lion Proxi) ----
    val autoPick: Boolean = true, // 🎯 فحص الكل واختيار الأسرع العامل عند كل اتصال
    val autoPurge: Boolean = true, // 🧹 المفتاح الرئيسي للحذف التلقائي
    val purgeExpired: Boolean = true, // حذف ما انتهت صلاحيته الزمنية
    val purgeFailed: Boolean = true, // حذف من فشل failLimit اختبارات متتالية
    val failLimit: Int = 3, // حد الإخفاقات المتتالية قبل الحذف (2–10)
) {
    val failLimitSafe: Int get() = failLimit.coerceIn(2, 10)
}

/** Days left until [expiry]: null = unknown, negative = expired. */
fun daysLeft(expiry: Long): Long? =
    if (expiry <= 0) null else Math.floorDiv(expiry - System.currentTimeMillis(), 86_400_000L)

fun expiryText(expiry: Long): String? = daysLeft(expiry)?.let {
    when {
        it < 0 -> "الاشتراك منتهي"
        it == 0L -> "ينتهي اليوم"
        else -> "متبقي $it يوم"
    }
}

fun parseExpiry(text: String): Long? = try {
    java.time.LocalDate.parse(text.trim()).plusDays(1).atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
} catch (e: Exception) {
    null
}

fun formatExpiry(expiry: Long): String =
    if (expiry <= 0) "" else java.time.Instant.ofEpochMilli(expiry - 1).atZone(java.time.ZoneId.systemDefault()).toLocalDate().toString()
