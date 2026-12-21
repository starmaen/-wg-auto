package com.star.wgauto

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

/**
 * تبويب ARTEX 🎯: خدمة اختبار الاختراق المستقلة التي تعمل على سيرفرك الخاص.
 * التطبيق عميل تحكّم خفيف: تسجيل دخول، حالة المحرّك والأصول، قائمة المهام مع
 * إيقاف/استئناف، إنشاء مهمة جديدة، وعرض النتائج — عبر API الرسمي على منفذ 8787
 * (أو خلف وكيل HTTPS). السيرفر نفسه لا يعمل داخل الهاتف (يحتاج Docker وPostgreSQL).
 */
@Composable
fun ArtexTab(app: WgApp) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()

    var baseUrl by remember { mutableStateOf(app.store.prefGet("artexUrl") ?: "") }
    var user by remember { mutableStateOf(app.store.prefGet("artexUser") ?: "artex") }
    var password by remember { mutableStateOf("") }
    var setupToken by remember { mutableStateOf("") }
    var token by remember { mutableStateOf(app.store.prefGet("artexToken") ?: "") }
    var initialized by remember { mutableStateOf<Boolean?>(null) }
    var showSetup by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var msg by remember { mutableStateOf("") }
    var msgErr by remember { mutableStateOf(false) }

    var overview by remember { mutableStateOf<ArtexClient.Overview?>(null) }
    var tasks by remember { mutableStateOf<List<ArtexClient.Task>>(emptyList()) }
    var findings by remember { mutableStateOf<List<ArtexClient.Finding>>(emptyList()) }
    var selTask by remember { mutableStateOf("") }

    var showNew by remember { mutableStateOf(false) }
    var newName by remember { mutableStateOf("") }
    var newDesc by remember { mutableStateOf("") }
    var newGoal by remember { mutableStateOf("") }
    var newTimeout by remember { mutableStateOf("") }

    fun toast(m: String) = Toast.makeText(ctx, m, Toast.LENGTH_SHORT).show()
    fun report(m: String, err: Boolean) { msg = m; msgErr = err }

    fun logout(notice: String = "") {
        token = ""
        app.store.prefPut("artexToken", null)
        overview = null; tasks = emptyList(); findings = emptyList(); selTask = ""
        if (notice.isNotEmpty()) report(notice, true)
    }

    suspend fun doRefresh() {
        val b = ArtexClient.normalizeBase(baseUrl)
        val t = token
        if (b.isEmpty() || t.isEmpty()) return
        val s = ArtexClient.stats(b, t)
        if (s.code == 401) { logout("انتهت الجلسة — سجّل الدخول من جديد"); return }
        if (s.ok) overview = ArtexClient.parseOverview(s) else report(s.error, true)
        val tr = ArtexClient.tasks(b, t)
        if (tr.code == 401) { logout("انتهت الجلسة — سجّل الدخول من جديد"); return }
        if (tr.ok) tasks = ArtexClient.parseTasks(tr) ?: emptyList() else report(tr.error, true)
        val fr = ArtexClient.findings(b, t, selTask)
        if (fr.ok) findings = ArtexClient.parseFindings(fr) ?: emptyList()
        else if (fr.code != 401) report(fr.error, true)
    }

    fun refresh() {
        if (busy) return
        busy = true
        scope.launch {
            doRefresh()
            busy = false
        }
    }

    LaunchedEffect(Unit) {
        if (token.isNotEmpty() && ArtexClient.normalizeBase(baseUrl).isNotEmpty()) {
            busy = true
            doRefresh()
            busy = false
        }
    }

    fun doAuth() {
        if (busy) return
        val b = ArtexClient.normalizeBase(baseUrl)
        if (b.isEmpty()) { report("أدخل رابط سيرفر ARTEX أولاً (مثل http://192.168.1.10:8787)", true); return }
        if (password.isEmpty()) { report("أدخل كلمة السر", true); return }
        busy = true; report("", false)
        scope.launch {
            app.store.prefPut("artexUrl", b)
            app.store.prefPut("artexUser", user.trim().ifEmpty { "artex" })
            baseUrl = b
            val st = ArtexClient.initialized(b)
            if (!st.ok) { report(st.error, true); busy = false; return@launch }
            val initd = ArtexClient.parseInitialized(st)
            initialized = initd
            if (!initd) {
                showSetup = true
                report("المثيل جديد: أدخل رمز الإعداد من سجل الحاوية، ثم اختر كلمة سر (12 حرفاً فأكثر)", false)
                busy = false
                return@launch
            }
            showSetup = false
            val r = ArtexClient.login(b, user, password)
            val t = ArtexClient.parseToken(r)
            if (t == null) {
                report(if (r.code == 401) "اسم المستخدم أو كلمة السر غير صحيحة" else r.error, true)
                busy = false
                return@launch
            }
            token = t
            app.store.prefPut("artexToken", t)
            password = ""
            report("تم تسجيل الدخول", false)
            doRefresh()
            busy = false
        }
    }

    fun doSetup() {
        if (busy) return
        val b = ArtexClient.normalizeBase(baseUrl)
        if (setupToken.isBlank()) { report("أدخل رمز الإعداد (Setup token) من سجل الحاوية", true); return }
        if (password.length < 12) { report("كلمة السر يجب أن تكون 12 حرفاً فأكثر", true); return }
        busy = true; report("", false)
        scope.launch {
            val r = ArtexClient.init(b, setupToken, password)
            val t = ArtexClient.parseToken(r)
            if (t == null) { report(r.error.ifBlank { "تعذّر الإعداد" }, true); busy = false; return@launch }
            token = t
            app.store.prefPut("artexToken", t)
            initialized = true; showSetup = false; setupToken = ""; password = ""
            report("تم الإعداد وتسجيل الدخول", false)
            doRefresh()
            busy = false
        }
    }

    fun doCreateTask() {
        if (busy) return
        if (newDesc.isBlank() || newGoal.isBlank()) { report("أدخل وصف المهمة والهدف", true); return }
        val t = newTimeout.trim().toIntOrNull()?.coerceAtLeast(0) ?: 0
        busy = true; report("", false)
        scope.launch {
            val b = ArtexClient.normalizeBase(baseUrl)
            val r = ArtexClient.createTask(b, token, newName, newDesc, newGoal, t)
            if (r.ok) {
                newName = ""; newDesc = ""; newGoal = ""; newTimeout = ""; showNew = false
                report("أُنشئت المهمة — قد يحتاج التشغيل الأول إلى موافقة من لوحة ARTEX", false)
                doRefresh()
            } else if (r.code == 401) logout("انتهت الجلسة — سجّل الدخول من جديد")
            else report(r.error, true)
            busy = false
        }
    }

    fun doControl(id: String, action: String) {
        if (busy) return
        busy = true
        scope.launch {
            val b = ArtexClient.normalizeBase(baseUrl)
            val r = ArtexClient.control(b, token, id, action)
            if (r.ok) {
                toast(if (action == "pause") "أُوقف التنفيذ مؤقتاً" else "استُئنف التنفيذ")
                doRefresh()
            } else if (r.code == 401) logout("انتهت الجلسة — سجّل الدخول من جديد")
            else report(r.error, true)
            busy = false
        }
    }

    Column(
        Modifier.fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("🎯 ARTEX — اختبار الاختراق المستقل", style = MaterialTheme.typography.titleLarge)
        Text(
            "ARTEX نظام اختبار اختراق بالذكاء الاصطناعي يعمل على سيرفرك الخاص (Docker + PostgreSQL) ويعرض لوحة على المنفذ 8787. " +
                "هذا التبويب عميل تحكّم: يتصل بسيرفرك، يعرض حالة المحرّك والأصول، يدير المهام، ويعرض النتائج. " +
                "لا يعمل سيرفر ARTEX داخل الهاتف؛ شغّله على جهاز أو VPS ثم ضع رابطه هنا.",
            style = MaterialTheme.typography.bodyMedium
        )

        // ---------- بطاقة السيرفر ----------
        ElevatedCard(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("السيرفر", fontWeight = FontWeight.Bold)
                OutlinedTextField(
                    value = baseUrl, onValueChange = { baseUrl = it },
                    label = { Text("رابط ARTEX (مثال: http://192.168.1.10:8787)") },
                    singleLine = true, modifier = Modifier.fillMaxWidth()
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = {
                            if (busy) return@OutlinedButton
                            val b = ArtexClient.normalizeBase(baseUrl)
                            if (b.isEmpty()) { report("أدخل رابط السيرفر أولاً", true); return@OutlinedButton }
                            busy = true; report("جارٍ فحص السيرفر…", false)
                            scope.launch {
                                val st = ArtexClient.initialized(b)
                                if (!st.ok) report(st.error, true)
                                else {
                                    val initd = ArtexClient.parseInitialized(st)
                                    initialized = initd
                                    if (initd) report("السيرفر جاهز ومُهيّأ — سجّل الدخول", false)
                                    else { showSetup = true; report("المثيل جديد: عيّن كلمة السر أولاً برمز الإعداد من سجل الحاوية", false) }
                                }
                                busy = false
                            }
                        },
                        modifier = Modifier.weight(1f)
                    ) { Text("فحص السيرفر") }
                    if (token.isNotEmpty()) {
                        OutlinedButton(onClick = { logout() }, modifier = Modifier.weight(1f)) { Text("خروج") }
                    }
                }
                if (token.isNotEmpty()) {
                    Text("الحالة: متصل ✅", fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
                }
            }
        }

        if (msg.isNotEmpty()) {
            Text(
                msg, fontSize = 12.sp,
                color = if (msgErr) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
            )
        }

        // ---------- أول إعداد للمثيل ----------
        if (showSetup && token.isEmpty()) {
            ElevatedCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("إعداد أول مرة", fontWeight = FontWeight.Bold)
                    Text(
                        "رمز الإعداد يُطبع مرة واحدة في سجل الحاوية. على السيرفر نفّذ: " +
                            "docker compose logs artex | grep \"Setup token\"",
                        fontSize = 12.sp
                    )
                    OutlinedTextField(
                        value = setupToken, onValueChange = { setupToken = it.trim() },
                        label = { Text("رمز الإعداد (Setup token)") },
                        singleLine = true, modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = password, onValueChange = { password = it },
                        label = { Text("كلمة سر جديدة (12 حرفاً فأكثر)") },
                        singleLine = true, visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth()
                    )
                    Button(onClick = { doSetup() }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                        Text(if (busy) "جارٍ الإعداد…" else "تعيين كلمة السر والدخول")
                    }
                }
            }
        }

        // ---------- تسجيل الدخول ----------
        if (token.isEmpty() && !showSetup) {
            ElevatedCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("تسجيل الدخول", fontWeight = FontWeight.Bold)
                    OutlinedTextField(
                        value = user, onValueChange = { user = it },
                        label = { Text("اسم المستخدم") },
                        singleLine = true, modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = password, onValueChange = { password = it },
                        label = { Text("كلمة السر") },
                        singleLine = true, visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth()
                    )
                    Button(onClick = { doAuth() }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                        Text(if (busy) "جارٍ الاتصال…" else "اتصال")
                    }
                    if (initialized == false) {
                        OutlinedButton(onClick = { showSetup = true }, modifier = Modifier.fillMaxWidth()) {
                            Text("المثيل جديد؟ إعداد أول مرة")
                        }
                    }
                    Text(
                        "يُحفظ الرابط واسم المستخدم ورمز الجلسة على جهازك فقط. كلمة السر لا تُحفظ.",
                        fontSize = 11.sp, fontWeight = FontWeight.Light
                    )
                }
            }
        }

        // ---------- لوحة المتابعة ----------
        if (token.isNotEmpty()) {
            // الحالة العامة
            ElevatedCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("لوحة المتابعة", fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                        OutlinedButton(onClick = { refresh() }, enabled = !busy) {
                            Text(if (busy) "…" else "تحديث")
                        }
                    }
                    val ov = overview
                    if (ov == null) {
                        Text(if (busy) "جارٍ القراءة…" else "لا توجد بيانات بعد", fontSize = 12.sp)
                    } else {
                        Text("المحرّك: ${engineText(ov.engineMode)}", fontSize = 13.sp)
                        Text(
                            "نموذج الذكاء: ${if (ov.llmConfigured) "مُهيّأ ✅" else "غير مُهيّأ ❌ (اضبطه من لوحة ARTEX)"}",
                            fontSize = 13.sp
                        )
                        Text("الأصول المكتشفة: ${ov.assets} • حركة HTTP المسجّلة: ${ov.traffic}", fontSize = 13.sp)
                        Text("المهام: ${tasks.size} • النتائج: ${findings.size}", fontSize = 13.sp)
                    }
                }
            }

            // إنشاء مهمة
            ElevatedCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("المهام", fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                        OutlinedButton(onClick = { showNew = !showNew }) {
                            Text(if (showNew) "إلغاء" else "＋ مهمة جديدة")
                        }
                    }
                    if (showNew) {
                        Text(
                            "اكتب وصفاً وهدفاً واضحين. ARTEX يخطّط ثم ينفّذ بأدوات حقيقية ضمن النطاق والموافقات والحدود.",
                            fontSize = 12.sp
                        )
                        OutlinedTextField(
                            value = newName, onValueChange = { newName = it },
                            label = { Text("اسم المهمة (اختياري)") },
                            singleLine = true, modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = newDesc, onValueChange = { newDesc = it },
                            label = { Text("الوصف — ما تريد اختباره") },
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = newGoal, onValueChange = { newGoal = it },
                            label = { Text("الهدف — ما تريد إثباته أو الوصول إليه") },
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = newTimeout, onValueChange = { newTimeout = it.filter { c -> c.isDigit() } },
                            label = { Text("مهلة بالثواني (اتركه فارغاً للافتراضي)") },
                            singleLine = true, modifier = Modifier.fillMaxWidth()
                        )
                        Button(onClick = { doCreateTask() }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                            Text(if (busy) "جارٍ الإنشاء…" else "إنشاء المهمة")
                        }
                        HorizontalDivider()
                    }
                    if (tasks.isEmpty()) {
                        Text(
                            if (busy) "جارٍ تحميل المهام…" else "لا توجد مهام بعد — أنشئ مهمة جديدة.",
                            fontSize = 12.sp
                        )
                    }
                    tasks.forEach { t ->
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            val selected = selTask == t.id
                            Text(
                                "${statusIcon(t)} ${t.title}" + if (selected) "  ← المعروضة نتائجها" else "",
                                fontWeight = FontWeight.Bold, fontSize = 14.sp
                            )
                            if (t.goal.isNotBlank()) Text("الهدف: ${t.goal}", fontSize = 12.sp)
                            Text(
                                "الحالة: ${statusText(t)} • العاملون الآن: ${t.inFlight} • " +
                                    "الأهداف: ${t.goalsMet}/${t.goalsTotal} • النتائج: ${t.findings} " +
                                    "(حرجة ${t.critical}، عالية ${t.high}، متوسطة ${t.medium}، منخفضة ${t.low})",
                                fontSize = 12.sp
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (t.paused) {
                                    OutlinedButton(onClick = { doControl(t.id, "resume") }, enabled = !busy) { Text("استئناف") }
                                } else if (t.status == "running" || t.status == "queued" || t.status == "created") {
                                    OutlinedButton(onClick = { doControl(t.id, "pause") }, enabled = !busy) { Text("إيقاف مؤقت") }
                                }
                                OutlinedButton(
                                    onClick = {
                                        selTask = if (selected) "" else t.id
                                        refresh()
                                    },
                                    enabled = !busy
                                ) { Text(if (selected) "عرض كل النتائج" else "نتائج المهمة") }
                            }
                            HorizontalDivider()
                        }
                    }
                }
            }

            // النتائج
            ElevatedCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        if (selTask.isEmpty()) "النتائج (كل المهام)" else "النتائج — المهمة #$selTask",
                        fontWeight = FontWeight.Bold
                    )
                    if (findings.isEmpty()) {
                        Text(if (busy) "جارٍ التحميل…" else "لا توجد نتائج مسجّلة بعد.", fontSize = 12.sp)
                    }
                    findings.forEach { f ->
                        val color = when (f.severity.lowercase()) {
                            "critical", "high" -> MaterialTheme.colorScheme.error
                            "medium" -> MaterialTheme.colorScheme.tertiary
                            else -> MaterialTheme.colorScheme.primary
                        }
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                "[${severityText(f.severity)}] ${f.name}",
                                fontWeight = FontWeight.Bold, fontSize = 13.sp, color = color
                            )
                            if (f.vulnClass.isNotBlank()) Text("النوع: ${f.vulnClass}", fontSize = 11.sp)
                            if (f.summary.isNotBlank()) Text(f.summary, fontSize = 12.sp)
                            Text("الحالة: ${findingStatusText(f.status)}", fontSize = 11.sp)
                            HorizontalDivider()
                        }
                    }
                    Text(
                        "أحدث 50 نتيجة. التفاصيل الكاملة والأدلة (طلب/استجابة HTTP) تظهر في لوحة ARTEX.",
                        fontSize = 11.sp, fontWeight = FontWeight.Light
                    )
                }
            }
        }

        // ---------- دليل سريع ----------
        ElevatedCard(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("تشغيل سيرفر ARTEX (على حاسوب أو VPS)", fontWeight = FontWeight.Bold)
                Text(
                    "git clone https://github.com/BaaRai/ARTEX.git && cd ARTEX\n" +
                        "cp .env.example .env   # اضبط POSTGRES_PASSWORD و ARTEX_RUNNER_TOKEN\n" +
                        "docker compose up -d\n" +
                        "docker compose logs artex | grep \"Setup token\"",
                    fontSize = 11.sp
                )
                Text(
                    "ثم افتح الرابط هنا. للوصول من خارج الشبكة استخدم نطاق HTTPS خلف وكيل عكسي (nginx/Caddy) وضع رابطه. " +
                        "للاتصال عبر الشبكة المحلية بـ http فعّل خيار \"السماح بـ HTTP غير المشفّر\" في التطبيق.",
                    fontSize = 11.sp, fontWeight = FontWeight.Light
                )
            }
        }
    }
}

private fun engineText(mode: String): String = when (mode.lowercase()) {
    "running" -> "يعمل 🟢"
    "paused" -> "متوقف مؤقتاً 🟡"
    "idle" -> "خامل ⚪"
    "" -> "غير معروف"
    else -> mode
}

private fun statusIcon(t: ArtexClient.Task): String = when {
    t.paused -> "⏸️"
    t.status == "running" -> "🟢"
    t.status == "queued" -> "🕒"
    t.status == "done" -> "✅"
    t.status == "failed" -> "❌"
    else -> "⚪"
}

private fun statusText(t: ArtexClient.Task): String = when {
    t.paused -> "موقوف مؤقتاً"
    t.status == "running" -> "يعمل"
    t.status == "queued" -> "في الطابور"
    t.status == "done" -> "منتهية"
    t.status == "failed" -> "فشلت"
    t.status == "created" -> "جديدة"
    else -> t.status.ifEmpty { "غير معروفة" }
}

private fun severityText(s: String): String = when (s.lowercase()) {
    "critical" -> "حرجة"
    "high" -> "عالية"
    "medium" -> "متوسطة"
    "low" -> "منخفضة"
    "" -> "غير محددة"
    else -> s
}

private fun findingStatusText(s: String): String = when (s.lowercase()) {
    "pending" -> "بانتظار المراجعة"
    "in_progress" -> "قيد المعالجة"
    "confirmed" -> "مؤكدة"
    "resolved" -> "محلولة"
    "fixed" -> "مُصلحة"
    "false_positive" -> "إنذار كاذب"
    "ignored" -> "متجاهلة"
    "duplicate" -> "مكررة"
    "risk_accepted" -> "خطر مقبول"
    "" -> "غير محددة"
    else -> s
}
