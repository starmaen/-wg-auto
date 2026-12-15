package com.starsyria.lionproxi

import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun ProfilesScreen(modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val profiles by Store.profiles.collectAsState()
    val activeId by Store.activeId.collectAsState()
    val settings by Store.settings.collectAsState()
    val latency by VpnState.latency.collectAsState()
    val running by ProxyHealth.running.collectAsState()
    val progress by ProxyHealth.progress.collectAsState()
    var editing by remember { mutableStateOf<ProxyProfile?>(null) }
    var adding by remember { mutableStateOf(false) }
    var askExportPass by remember { mutableStateOf(false) }
    var exportPass by remember { mutableStateOf<String?>(null) }
    var importUri by remember { mutableStateOf<Uri?>(null) }
    var selectMode by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<Set<String>>(emptySet()) }
    var pending by remember { mutableStateOf<DeleteRequest?>(null) }
    var status by remember { mutableStateOf<String?>(null) }
    val failLimit = settings.failLimitSafe

    // حذف أي بروكسي اختفى من التحديد (حُذف أو استُورد من جديد)
    LaunchedEffect(profiles) {
        val ids = profiles.map { it.id }.toSet()
        if (!ids.containsAll(selected)) selected = selected.intersect(ids)
        if (profiles.isEmpty() && selectMode) { selectMode = false; selected = emptySet() }
    }

    fun groupTest() {
        if (profiles.isEmpty() || running) return
        scope.launch {
            status = "جارٍ فحص ${profiles.size} بروكسي على التوازي…"
            Toast.makeText(ctx, "جارٍ فحص كل البروكسيات…", Toast.LENGTH_SHORT).show()
            val r = ProxyHealth.testAll(profiles)
            status = r.summary
            Toast.makeText(ctx, r.summary, Toast.LENGTH_LONG).show()
        }
    }

    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val pass = exportPass
        exportPass = null
        if (uri != null && pass != null) {
            try {
                val enc = Backup.encrypt(Backup.toJson(Store.profiles.value), pass.toCharArray())
                ctx.contentResolver.openOutputStream(uri)?.use { it.write(enc.toByteArray()) }
                Toast.makeText(ctx, "تم التصدير (مشفّر)", Toast.LENGTH_LONG).show()
            } catch (e: Exception) {
                Toast.makeText(ctx, "فشل التصدير: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }
    }
    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            try {
                val text = withContext(Dispatchers.IO) {
                    ctx.contentResolver.openInputStream(uri)!!.use {
                        it.readBytes().toString(Charsets.UTF_8)
                    }
                }
                if (text.trim().startsWith("LIONPX1:")) {
                    importUri = uri
                } else {
                    val found = withContext(Dispatchers.Default) {
                        ProxyImport.parse(text, "Downloaded")
                    }
                    if (found.isEmpty()) {
                        Toast.makeText(ctx, "لم أجد بروكسيات SOCKS5 مفهومة في الملف", Toast.LENGTH_LONG).show()
                    } else {
                        Store.mergeImportedProfiles(found)
                        Toast.makeText(ctx, "تم استيراد ${found.size} بروكسي", Toast.LENGTH_LONG).show()
                    }
                }
            } catch (e: Exception) {
                Toast.makeText(ctx, e.message ?: "تعذرت قراءة الملف", Toast.LENGTH_LONG).show()
            }
        }
    }

    Box(modifier.fillMaxSize()) {
        if (profiles.isEmpty()) {
            Text(
                "لا توجد ملفات بروكسي.\nاضغط + لإدخال بيانات اشتراكك (SOCKS5).",
                Modifier.align(Alignment.Center).padding(24.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        LazyColumn(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item { AutoHygieneCard() }
            item { WebshareCard() }
            item { ProxySourcesCard() }

            // ---------------- شريط الأدوات
            item {
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                    Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            TextButton(enabled = profiles.isNotEmpty() && !running, onClick = { groupTest() }) {
                                Text(if (running) "جارٍ الفحص…" else "فحص الكل")
                            }
                            TextButton(
                                enabled = !running,
                                onClick = {
                                    if (selectMode) {
                                        selectMode = false
                                        selected = emptySet()
                                    } else {
                                        selectMode = true
                                    }
                                },
                            ) { Text(if (selectMode) "إنهاء التحديد" else "تحديد متعدد") }
                            TextButton(enabled = profiles.isNotEmpty(), onClick = { askExportPass = true }) { Text("تصدير") }
                            TextButton(enabled = !running, onClick = { importLauncher.launch(arrayOf("*/*")) }) { Text("استيراد") }
                        }
                        if (running) {
                            val total = progress.second.coerceAtLeast(1)
                            LinearProgressIndicator(
                                progress = { progress.first.toFloat() / total },
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                            )
                            Text(
                                "فُحص ${progress.first} من ${progress.second}",
                                Modifier.padding(8.dp), fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        status?.let {
                            Text(it, Modifier.padding(horizontal = 12.dp, vertical = 4.dp), fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
                        }
                    }
                }
            }

            // ---------------- شريط الحذف الجماعي اليدوي
            if (selectMode) {
                item {
                    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
                        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("محدد: ${selected.size} من ${profiles.size}", Modifier.weight(1f), fontWeight = FontWeight.SemiBold)
                                TextButton(onClick = { selected = profiles.map { it.id }.toSet() }) { Text("الكل") }
                                TextButton(onClick = { selected = emptySet() }) { Text("لا شيء") }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                Button(
                                    enabled = selected.isNotEmpty(),
                                    colors = ButtonDefaults.buttonColors(containerColor = Red),
                                    onClick = { pending = DeleteRequest(selected, "البروكسيات المحددة") },
                                ) { Text("حذف المحدد (${selected.size})") }
                                TextButton(
                                    enabled = profiles.isNotEmpty(),
                                    onClick = { pending = DeleteRequest(profiles.map { it.id }.toSet(), "كل البروكسيات") },
                                ) { Text("حذف الكل (${profiles.size})") }
                            }
                            Text(
                                "التحديد المتعدد يحذف ما تختاره فقط — مفرد أو عدة عناصر أو الكل، مع تأكيد قبل التنفيذ.",
                                fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }

            items(profiles, key = { it.id }) { p ->
                ProfileRow(
                    p = p,
                    active = p.id == activeId,
                    selectMode = selectMode,
                    checked = p.id in selected,
                    failLimit = failLimit,
                    latency = latency[p.id],
                    onToggleSelect = {
                        selected = if (p.id in selected) selected - p.id else selected + p.id
                    },
                    onActivate = { Store.setActive(p.id) },
                    onTest = {
                        if (running) {
                            Toast.makeText(ctx, "انتظر انتهاء الفحص الحالي", Toast.LENGTH_SHORT).show()
                        } else {
                            Toast.makeText(ctx, "جارٍ الفحص…", Toast.LENGTH_SHORT).show()
                            scope.launch {
                                val r = ProxyHealth.testOne(p)
                                Toast.makeText(ctx, r.message, Toast.LENGTH_LONG).show()
                            }
                        }
                    },
                    onEdit = { editing = p },
                    onDelete = { pending = DeleteRequest(setOf(p.id), "البروكسي «${p.name}»") },
                )
            }
            item { Box(Modifier.padding(40.dp)) }
        }
        FloatingActionButton(onClick = { adding = true }, modifier = Modifier.align(Alignment.BottomStart).padding(20.dp)) {
            Icon(Icons.Default.Add, contentDescription = "إضافة")
        }
    }

    // ---------------- تأكيد الحذف (مفرد / متعدد / شامل)
    pending?.let { req ->
        BulkDeleteDialog(
            count = req.ids.size,
            label = req.label,
            onDismiss = { pending = null },
            onConfirm = {
                val n = Store.deleteProfiles(req.ids)
                selected = selected - req.ids
                pending = null
                status = "حُذف $n بروكسي"
                Toast.makeText(ctx, "حُذف $n بروكسي", Toast.LENGTH_LONG).show()
            },
        )
    }

    if (askExportPass) {
        PasswordDialog("كلمة مرور لحماية النسخة", { askExportPass = false }) { pw ->
            exportPass = pw
            askExportPass = false
            exportLauncher.launch("lionproxi-backup.lpx")
        }
    }
    importUri?.let { uri ->
        PasswordDialog("كلمة مرور النسخة", { importUri = null }) { pw ->
            importUri = null
            try {
                val text = ctx.contentResolver.openInputStream(uri)!!.use { it.readBytes().toString(Charsets.UTF_8) }
                val list = Backup.fromJson(Backup.decrypt(text, pw.toCharArray()))
                list.forEach { Store.saveProfile(it) }
                Toast.makeText(ctx, "تم استيراد ${list.size} بروكسي", Toast.LENGTH_LONG).show()
            } catch (e: Exception) {
                Toast.makeText(ctx, e.message ?: "فشل الاستيراد", Toast.LENGTH_LONG).show()
            }
        }
    }

    if (adding || editing != null) {
        ProfileDialog(
            initial = editing,
            onDismiss = { adding = false; editing = null },
            onSave = { Store.saveProfile(it); adding = false; editing = null },
        )
    }
}

/** طلب حذف بعد التأكيد: مجموعة معرّفات + وصف يُعرض في الحوار. */
private data class DeleteRequest(val ids: Set<String>, val label: String)

@Composable
private fun ProfileRow(
    p: ProxyProfile,
    active: Boolean,
    selectMode: Boolean,
    checked: Boolean,
    failLimit: Int,
    latency: Long?,
    onToggleSelect: () -> Unit,
    onActivate: () -> Unit,
    onTest: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    val container = if (checked) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceVariant
    Card(colors = CardDefaults.cardColors(containerColor = container)) {
        Column(
            Modifier
                .fillMaxWidth()
                .clickable { if (selectMode) onToggleSelect() else onActivate() }
                .padding(12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (selectMode) {
                    Checkbox(checked = checked, onCheckedChange = { onToggleSelect() })
                } else {
                    RadioButton(selected = active, onClick = onActivate)
                }
                Column(Modifier.weight(1f)) {
                    Text(p.name, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                    Text(
                        "${p.host}:${p.port}" + if (p.username.isNotEmpty()) "  •  مصادقة" else "",
                        color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp,
                    )
                    HealthLine(p = p, failLimit = failLimit, latency = latency)
                    expiryText(p.expiry)?.let { t ->
                        val d = daysLeft(p.expiry) ?: 99
                        Text(t, fontSize = 12.sp, color = if (d <= 3) Red else MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = onTest) { Text("فحص") }
                TextButton(onClick = onEdit) { Text("تعديل") }
                TextButton(onClick = onDelete) { Text("حذف") }
            }
        }
    }
}

@Composable
private fun HealthLine(p: ProxyProfile, failLimit: Int, latency: Long?) {
    val ms = latency ?: p.lastMs
    val failsText = if (p.fails > 0) "  •  إخفاقات ${p.fails}/$failLimit" else ""
    when {
        !p.tested && latency == null ->
            Text("لم يُفحص بعد", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        ms > 0 ->
            Text(
                "آخر فحص: ${ms}ms$failsText",
                fontSize = 12.sp,
                color = if (p.fails > 0) Red else Green,
            )
        else ->
            Text("آخر فحص: فشل$failsText", fontSize = 12.sp, color = if (p.fails >= failLimit) Red else MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun ProfileDialog(initial: ProxyProfile?, onDismiss: () -> Unit, onSave: (ProxyProfile) -> Unit) {
    var name by remember { mutableStateOf(initial?.name ?: "") }
    var host by remember { mutableStateOf(initial?.host ?: "") }
    var port by remember { mutableStateOf(initial?.port?.toString() ?: "") }
    var user by remember { mutableStateOf(initial?.username ?: "") }
    var pass by remember { mutableStateOf(initial?.password ?: "") }
    var expiry by remember { mutableStateOf(formatExpiry(initial?.expiry ?: 0L)) }
    var show by remember { mutableStateOf(false) }
    var link by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }

    fun parseLink(text: String) {
        try {
            val u = Uri.parse(text.trim())
            if (u.host.isNullOrEmpty() || u.port <= 0) { error = "الرابط غير صالح. الصيغة: socks5://user:pass@host:port"; return }
            host = u.host ?: ""
            port = u.port.toString()
            val ui = u.userInfo
            if (ui != null) {
                user = Uri.decode(ui.substringBefore(':'))
                pass = Uri.decode(ui.substringAfter(':', ""))
            }
            if (name.isBlank()) name = host
            error = null
        } catch (e: Exception) {
            error = "الرابط غير صالح"
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial == null) "إضافة بروكسي" else "تعديل البروكسي") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    link, { link = it; if (it.contains("://")) parseLink(it) },
                    label = { Text("لصق رابط سريع (اختياري) socks5://user:pass@host:port") },
                    singleLine = true, modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(name, { name = it }, label = { Text("الاسم") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(host, { host = it.trim() }, label = { Text("الخادم (Host / IP)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(
                    port, { port = it.filter(Char::isDigit) }, label = { Text("المنفذ") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(user, { user = it }, label = { Text("اسم المستخدم") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(
                    pass, { pass = it }, label = { Text("كلمة المرور") }, singleLine = true,
                    visualTransformation = if (show) VisualTransformation.None else PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    expiry, { expiry = it.trim() }, label = { Text("انتهاء الاشتراك YYYY-MM-DD (اختياري)") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                TextButton(onClick = { show = !show }) { Text(if (show) "إخفاء كلمة المرور" else "إظهار كلمة المرور") }
                Text("النوع المدعوم: SOCKS5 (مع أو بدون مصادقة).", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (initial != null && initial.fails > 0) {
                    Text("عدّاد الإخفاقات الحالي: ${initial.fails} — يُصفَّر تلقائياً عند أول نجاح.", fontSize = 12.sp, color = Red)
                }
                if (error != null) Text(error!!, color = Red, fontSize = 13.sp)
            }
        },
        confirmButton = {
            Button(onClick = {
                val p = port.toIntOrNull()
                val ex = if (expiry.isBlank()) 0L else parseExpiry(expiry)
                if (host.isBlank() || p == null || p !in 1..65535) {
                    error = "أدخل الخادم ومنفذاً صحيحاً (1–65535)"
                } else if (ex == null) {
                    error = "صيغة التاريخ: 2026-12-31"
                } else {
                    onSave(
                        ProxyProfile(
                            id = initial?.id ?: java.util.UUID.randomUUID().toString(),
                            name = name.ifBlank { host },
                            host = host, port = p, username = user, password = pass, expiry = ex,
                            fails = initial?.fails ?: 0,
                            lastMs = initial?.lastMs ?: 0L,
                            lastTest = initial?.lastTest ?: 0L,
                        ),
                    )
                }
            }) { Text("حفظ") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("إلغاء") } },
    )
}

@Composable
private fun PasswordDialog(title: String, onDismiss: () -> Unit, onOk: (String) -> Unit) {
    var pass by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                pass, { pass = it }, label = { Text("كلمة المرور (4 أحرف على الأقل)") }, singleLine = true,
                visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = { Button(enabled = pass.length >= 4, onClick = { onOk(pass) }) { Text("موافق") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("إلغاء") } },
    )
}
