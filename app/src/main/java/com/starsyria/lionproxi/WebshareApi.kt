package com.starsyria.lionproxi

import android.content.Context
import androidx.work.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit

object WebshareApi {
    private const val BASE = "https://proxy.webshare.io/api/v2/proxy/list/"

    suspend fun fetchDirect(apiKey: String): List<ProxyProfile> = withContext(Dispatchers.IO) {
        require(apiKey.isNotBlank()) { "أدخل مفتاح Webshare API أولاً" }
        val out = mutableListOf<ProxyProfile>()
        var next: String? = "$BASE?mode=direct&page=1&page_size=100"
        var pages = 0

        while (next != null && pages < 100) {
            val target = next
            require(target.startsWith(BASE)) { "رابط صفحة Webshare غير متوقع" }
            pages++

            val c = (URL(target).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                instanceFollowRedirects = false
                connectTimeout = 15_000
                readTimeout = 20_000
                setRequestProperty("Authorization", "Token $apiKey")
                setRequestProperty("Accept", "application/json")
            }
            try {
                val code = c.responseCode
                if (code !in 200..299) {
                    val msg = when (code) {
                        401, 403 -> "مفتاح Webshare غير صالح أو لا يملك الصلاحية (HTTP $code)"
                        429 -> "حدّث القائمة لاحقًا؛ Webshare رفض الطلب مؤقتًا (HTTP 429)"
                        else -> "فشل Webshare API (HTTP $code)"
                    }
                    throw IllegalStateException(msg)
                }

                val page = JSONObject(c.inputStream.bufferedReader().use { it.readText() })
                val results = page.optJSONArray("results")
                    ?: throw IllegalStateException("استجابة Webshare غير مفهومة")
                for (i in 0 until results.length()) {
                    val item = results.optJSONObject(i) ?: continue
                    val host = item.optString("proxy_address", "")
                        .takeUnless { it.isBlank() || it == "null" } ?: continue
                    val port = item.optInt("port", 0).takeIf { it in 1..65535 } ?: continue
                    val id = item.optString("id", "$host-$port")
                    val country = item.optString("country_code", "")
                        .takeUnless { it.isBlank() || it == "null" }.orEmpty()
                    out += ProxyProfile(
                        id = "ws-$id",
                        name = "Webshare${if (country.isBlank()) "" else " · $country"} · $id",
                        host = host,
                        port = port,
                        username = item.optString("username", "").takeUnless { it == "null" }.orEmpty(),
                        password = item.optString("password", "").takeUnless { it == "null" }.orEmpty()
                    )
                }
                val value = page.opt("next")
                next = if (value == null || value == JSONObject.NULL || value.toString().isBlank())
                    null else value.toString()
            } finally {
                c.disconnect()
            }
        }

        if (next != null) throw IllegalStateException("القائمة كبيرة جدًا؛ أوقفنا الجلب بعد 100 صفحة")
        if (out.isEmpty()) throw IllegalStateException(
            "لم تُرجع Webshare قائمة Direct صالحة؛ قد تكون الخطة من نوع Backbone/Residential"
        )
        out.distinctBy { it.id }
    }
}

class WebshareSyncWorker(context: Context, params: WorkerParameters) :
    CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val key = Store.webshareApiKey()
        if (key.isBlank()) return Result.success()
        return try {
            val list = WebshareApi.fetchDirect(key)
            Store.mergeWebshareProfiles(list)
            Store.setWebshareLastSync(System.currentTimeMillis())
            Result.success()
        } catch (e: IllegalStateException) {
            if (e.message?.contains("429") == true || e.message?.contains("HTTP 5") == true)
                Result.retry() else Result.failure()
        } catch (_: Throwable) {
            Result.retry()
        }
    }

    companion object {
        private const val PERIODIC = "lion_webshare_periodic"
        private const val IMMEDIATE = "lion_webshare_immediate"

        fun configure(context: Context, enabled: Boolean = Store.webshareAutoSync()) {
            val wm = WorkManager.getInstance(context.applicationContext)
            if (!enabled || Store.webshareApiKey().isBlank()) {
                wm.cancelUniqueWork(PERIODIC)
                return
            }
            val request = PeriodicWorkRequestBuilder<WebshareSyncWorker>(12, TimeUnit.HOURS)
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build()
                )
                .build()
            wm.enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.KEEP, request)
        }

        fun syncNow(context: Context) {
            val request = OneTimeWorkRequestBuilder<WebshareSyncWorker>()
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build()
                )
                .build()
            WorkManager.getInstance(context.applicationContext)
                .enqueueUniqueWork(IMMEDIATE, ExistingWorkPolicy.REPLACE, request)
        }
    }
}
