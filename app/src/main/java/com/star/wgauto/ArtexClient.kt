package com.star.wgauto

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * عميل خدمة ARTEX (نظام اختبار اختراق مستقل يعمل على سيرفرك الخاص).
 * يتصل بـ API الخاص بـ ARTEX على منفذ 8787 (أو خلف وكيل HTTPS) ويستخدم
 * رمز جلسة JWT يُحفظ في جهازك. لا مكتبات خارجية — HttpURLConnection فقط.
 *
 * المسارات المستخدمة (من مستودع BaaRai/ARTEX):
 *   GET  /api/auth/status                  هل عُيّنت كلمة السر؟
 *   POST /api/auth/init                    أول إعداد (رمز الإعداد + كلمة سر)
 *   POST /api/auth/login                   {"username","password"} ← {"token"}
 *   GET  /api/stats                        حالة المحرّك والأصول
 *   GET  /api/tasks                        قائمة المهام
 *   POST /api/tasks                        إنشاء مهمة {name, description, goal, timeout_seconds}
 *   POST /api/tasks/{id}/control           {"action":"pause"|"resume"}
 *   GET  /api/exploration/findings         النتائج (limit/page، وtask_id اختياري)
 */
object ArtexClient {
    data class Res(val ok: Boolean, val code: Int = 0, val body: String = "", val error: String = "")

    data class Task(
        val id: String,
        val name: String,
        val description: String,
        val goal: String,
        val status: String,
        val paused: Boolean,
        val queued: Boolean,
        val inFlight: Int,
        val goalsMet: Int,
        val goalsTotal: Int,
        val critical: Int,
        val high: Int,
        val medium: Int,
        val low: Int
    ) {
        val title: String get() = name.ifBlank { description.ifBlank { "#$id" } }
        val findings: Int get() = critical + high + medium + low
    }

    data class Finding(
        val id: String,
        val name: String,
        val severity: String,
        val status: String,
        val vulnClass: String,
        val summary: String
    )

    data class Overview(
        val engineMode: String,
        val llmConfigured: Boolean,
        val assets: Int,
        val traffic: Long
    )

    /** ينظّف الرابط: يضيف http:// إن غاب، ويحذف /api أو / في النهاية. */
    fun normalizeBase(raw: String): String {
        var b = raw.trim().trimEnd('/')
        if (b.isEmpty()) return ""
        if (!b.startsWith("http://", true) && !b.startsWith("https://", true)) b = "http://$b"
        b = b.trimEnd('/')
        if (b.endsWith("/api")) b = b.removeSuffix("/api").trimEnd('/')
        return b
    }

    private suspend fun call(
        method: String,
        url: String,
        token: String? = null,
        body: JSONObject? = null,
        timeoutMs: Int = 15000
    ): Res = withContext(Dispatchers.IO) {
        try {
            val c = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = timeoutMs
                readTimeout = timeoutMs * 4
                requestMethod = method
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", "WG-Auto-ARTEX/1.0")
                if (!token.isNullOrEmpty()) setRequestProperty("Authorization", "Bearer $token")
                if (body != null) {
                    setRequestProperty("Content-Type", "application/json")
                    doOutput = true
                }
            }
            if (body != null) c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = c.responseCode
            val raw = ((if (code in 200..299) c.inputStream else c.errorStream)
                ?.bufferedReader()?.use { it.readText() } ?: "")
            c.disconnect()
            if (code in 200..299) return@withContext Res(true, code, raw)
            val msg = try {
                JSONObject(raw).optString("error", "").ifBlank { raw.take(200) }
            } catch (e: Exception) { raw.take(200) }
            Res(false, code, raw, msg.ifBlank { "خطأ HTTP $code" })
        } catch (e: Exception) {
            Res(false, 0, "", "تعذّر الاتصال بالسيرفر: ${(e.message ?: "").take(120)}")
        }
    }

    /** هل المثيل جاهز؟ يعيد initialized أو خطأ. */
    suspend fun initialized(base: String): Res = call("GET", "$base/api/auth/status")

    fun parseInitialized(res: Res): Boolean =
        res.ok && try { JSONObject(res.body).optBoolean("initialized", false) } catch (e: Exception) { false }

    /** أول إعداد للمثيل: رمز الإعداد يظهر في سجل الحاوية (Setup token) + كلمة سر (12 حرفاً فأكثر). */
    suspend fun init(base: String, setupToken: String, password: String): Res =
        call("POST", "$base/api/auth/init", null, JSONObject()
            .put("setup_token", setupToken.trim())
            .put("password", password))

    suspend fun login(base: String, username: String, password: String): Res =
        call("POST", "$base/api/auth/login", null, JSONObject()
            .put("username", username.trim().ifEmpty { "artex" })
            .put("password", password))

    fun parseToken(res: Res): String? =
        if (!res.ok) null else try { JSONObject(res.body).optString("token", "").takeIf { it.isNotEmpty() } } catch (e: Exception) { null }

    suspend fun stats(base: String, token: String): Res = call("GET", "$base/api/stats", token)

    fun parseOverview(res: Res): Overview? {
        if (!res.ok) return null
        return try {
            val o = JSONObject(res.body)
            Overview(
                engineMode = o.optString("engine_mode", "idle"),
                llmConfigured = o.optBoolean("llm_configured", false),
                assets = o.optInt("assets", 0),
                traffic = o.optLong("traffic", 0L)
            )
        } catch (e: Exception) { null }
    }

    suspend fun tasks(base: String, token: String): Res = call("GET", "$base/api/tasks", token)

    fun parseTasks(res: Res): List<Task>? {
        if (!res.ok) return null
        return try {
            val arr = JSONObject(res.body).optJSONArray("tasks") ?: JSONArray()
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                val f = o.optJSONObject("findings") ?: JSONObject()
                Task(
                    id = o.optString("id", ""),
                    name = o.optString("name", ""),
                    description = o.optString("description", ""),
                    goal = o.optString("goal", ""),
                    status = o.optString("status", ""),
                    paused = o.optBoolean("paused", false),
                    queued = o.optBoolean("queued", false),
                    inFlight = o.optInt("in_flight", 0),
                    goalsMet = o.optInt("goals_met", 0),
                    goalsTotal = o.optInt("goals_total", 0),
                    critical = f.optInt("critical", 0),
                    high = f.optInt("high", 0),
                    medium = f.optInt("medium", 0),
                    low = f.optInt("low", 0)
                )
            }
        } catch (e: Exception) { null }
    }

    suspend fun createTask(
        base: String, token: String,
        name: String, description: String, goal: String, timeoutSeconds: Int = 0
    ): Res {
        val body = JSONObject()
            .put("description", description.trim())
            .put("goal", goal.trim())
            .put("timeout_seconds", timeoutSeconds)
        if (name.isNotBlank()) body.put("name", name.trim())
        return call("POST", "$base/api/tasks", token, body, timeoutMs = 25000)
    }

    suspend fun control(base: String, token: String, taskId: String, action: String): Res =
        call("POST", "$base/api/tasks/${URLEncoder.encode(taskId, "UTF-8")}/control", token,
            JSONObject().put("action", action))

    /**
     * النتائج. taskId فارغ = كل النتائج (الجدول المستقل)؛ وإلا نتائج تلك المهمة فقط.
     * نقطة النهاية ترجع كائناً {items,total,...} عند تمرير limit، ومصفوفة عند تمرير task.
     * لذلك نطلب من الجدول المستقل دائماً ونرشّح بـ task_id — شكل رد واحد دائماً.
     */
    suspend fun findings(base: String, token: String, taskId: String = "", limit: Int = 50): Res {
        val q = StringBuilder("limit=$limit&page=1")
        if (taskId.isNotBlank()) q.append("&task_id=").append(URLEncoder.encode(taskId, "UTF-8"))
        return call("GET", "$base/api/exploration/findings?$q", token)
    }

    fun parseFindings(res: Res): List<Finding>? {
        if (!res.ok) return null
        return try {
            val raw = res.body.trim()
            val arr = if (raw.startsWith("[")) JSONArray(raw)
            else JSONObject(raw).optJSONArray("items") ?: JSONArray()
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                Finding(
                    id = o.optString("finding_id", "").ifBlank { o.optString("id", "") },
                    name = o.optString("name", "").ifBlank { o.optString("vulnclass", "نتيجة") },
                    severity = o.optString("severity", ""),
                    status = o.optString("status", ""),
                    vulnClass = o.optString("vulnclass", ""),
                    summary = o.optString("summary", "")
                )
            }
        } catch (e: Exception) { null }
    }
}
