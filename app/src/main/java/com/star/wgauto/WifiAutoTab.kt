package com.star.wgauto

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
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
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * تبويب الواي فاي التلقائي: فحص الشبكات المتوفرة وعرضها، ثم الاتصال التلقائي
 * فقط بالشبكات التي أضافها المستخدم بكلمة سرها أو سمح بها صراحةً (المفتوحة).
 */
@Composable
fun WifiAutoTab(app: WgApp) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val st by WifiAuto.state.collectAsState()
    val saved by app.store.wifiSaved.collectAsState()
    var enabled by remember { mutableStateOf(app.store.prefGet("wifiAutoEnabled") == "1") }
    var rootState by remember { mutableStateOf<Boolean?>(null) }
    var rootBusy by remember { mutableStateOf(false) }
    var editSsid by remember { mutableStateOf<String?>(null) }
    var editSecure by remember { mutableStateOf(true) }

    fun toast(m: String) = Toast.makeText(ctx, m, Toast.LENGTH_LONG).show()

    fun saveEntry(e: SavedWifi) {
        app.store.updateWifiSaved { list ->
            if (list.any { it.ssid == e.ssid }) list.map { if (it.ssid == e.ssid) e else it }
            else list + e
        }
    }

    fun removeEntry(ssid: String) {
        app.store.updateWifiSaved { list -> list.filterNot { it.ssid == ssid } }
    }

    fun doScan() {
        if (st.scanning || st.busy) return
        WifiAuto.state.value = WifiAuto.state.value.copy(scanning = true, lastEvent = "جارٍ فحص الشبكات…")
        scope.launch {
            val rootOk = withContext(Dispatchers.IO) { RootTools.requestRoot() }
            rootState = rootOk
            if (!rootOk) {
                WifiAuto.state.value = WifiAuto.state.value.copy(
                    scanning = false, lastEvent = "الروت غير ممنوح — امنح التطبيق صلاحية الجذر"
                )
                return@launch
            }
            val res = withContext(Dispatchers.IO) {
                if (!WifiAuto.wifiReady()) {
                    WifiAuto.enableWifi()
                    Thread.sleep(2500)
                }
                val nets = WifiAuto.scan()
                val cur = WifiAuto.currentSsid()
                nets to cur
            }
            WifiAuto.state.value = WifiAuto.state.value.copy(
                networks = res.first, connectedSsid = res.second, scanning = false,
                lastEvent = if (res.first.isEmpty()) "لا توجد شبكات ظاهرة — تأكد أن الواي فاي والموقع مفعّلان ثم جرّب مرة أخرى"
                else "عُثر على ${res.first.size} شبكة"
            )
        }
    }

        /** يقرأ شبكات النظام المحفوظة (وكلمات سرها) بالروت ويدمجها في «شبكاتي». */
    fun doRootRead() {
        if (st.busy) return
        WifiAuto.state.value = WifiAuto.state.value.copy(
            busy = true, lastEvent = "جارٍ قراءة كلمات السر بالروت…"
        )
        scope.launch {
            val rootOk = withContext(Dispatchers.IO) { RootTools.requestRoot() }
            rootState = rootOk
            if (!rootOk) {
                WifiAuto.state.value = WifiAuto.state.value.copy(
                    busy = false, lastEvent = "الروت غير ممنوح — امنح التطبيق صلاحية الجذر"
                )
                return@launch
            }
            val n = withContext(Dispatchers.IO) {
                val list = try { RootWifiStore.readAll() } catch (e: Exception) { emptyList() }
                if (list.isNotEmpty()) {
                    app.store.updateWifiSaved { cur ->
                        val bySsid = cur.associateBy { it.ssid }.toMutableMap()
                        for (e in list) {
                            val old = bySsid[e.ssid]
                            bySsid[e.ssid] = if (old == null) SavedWifi(e.ssid, e.password, e.open, true)
                            else old.copy(password = e.password, open = e.open)
                        }
                        bySsid.values.toList()
                    }
                }
                list.size
            }
            WifiAuto.state.value = WifiAuto.state.value.copy(
                busy = false,
                lastEvent = if (n > 0) "قُرئت $n شبكة من النظام بالروت — ستُستخدم للاتصال التلقائي"
                else "لم أجد شبكات محفوظة في النظام — تأكد من صلاحية الروت"
            )
            toast(if (n > 0) "قُرئت $n شبكة من النظام" else "لا شبكات مقروءة")
        }
    }

    fun doConnect(e: SavedWifi) {
        if (st.busy) return
        WifiAuto.state.value = WifiAuto.state.value.copy(busy = true, lastEvent = "جارٍ الاتصال بـ ${e.ssid}…")
        scope.launch {
            val rootOk = withContext(Dispatchers.IO) { RootTools.requestRoot() }
            rootState = rootOk
            if (!rootOk) {
                WifiAuto.state.value = WifiAuto.state.value.copy(
                    busy = false, lastEvent = "الروت غير ممنوح — امنح التطبيق صلاحية الجذر"
                )
                return@launch
            }
            val res = withContext(Dispatchers.IO) {
                val r = WifiAuto.connect(e.ssid, e.password, e.open)
                r to WifiAuto.currentSsid()
            }
            WifiAuto.state.value = WifiAuto.state.value.copy(
                busy = false, connectedSsid = res.second, lastEvent = res.first.second
            )
            toast(res.first.second)
        }
    }

    fun setEnabled(want: Boolean) {
        if (!want) {
            enabled = false
            app.store.prefPut("wifiAutoEnabled", "0")
            WifiAutoService.stop(ctx)
            WifiAuto.state.value = WifiAuto.state.value.copy(
                running = false, busy = false, scanning = false,
                lastEvent = "أُوقف الاتصال التلقائي بالواي فاي"
            )
            return
        }
        rootBusy = true
        scope.launch {
            val ok = withContext(Dispatchers.IO) { RootTools.requestRoot() }
            rootBusy = false
            rootState = ok
            if (!ok) {
                toast("الروت غير ممنوح — اسمح للتطبيق في Magisk/KernelSU ثم أعد المحاولة")
            } else {
                enabled = true
                app.store.prefPut("wifiAutoEnabled", "1")
                WifiAutoService.start(ctx)
                toast("جارٍ تشغيل الاتصال التلقائي بالواي فاي…")
            }
        }
    }

    LaunchedEffect(Unit) {
        val ok = withContext(Dispatchers.IO) { RootTools.isRooted() }
        rootState = ok
        if (enabled && ok) WifiAutoService.start(ctx)
    }

    Column(
        Modifier.fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("📶 الواي فاي التلقائي", style = MaterialTheme.typography.titleLarge)
        Text(
            "يفحص شبكات الواي فاي المتوفرة ويعرضها. تتصل تلقائياً فقط بالشبكات التي تضيفها أنت بكلمة سرها، " +
                "وبالشبكات المفتوحة التي تسمح بها صراحةً — حسب اختيارك من الشبكات المتوفرة. يحتاج صلاحية الروت.",
            style = MaterialTheme.typography.bodyMedium
        )

        // المفتاح الرئيسي
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                if (enabled) "الاتصال التلقائي مفعّل" else "الاتصال التلقائي متوقف",
                style = MaterialTheme.typography.titleMedium
            )
            Switch(checked = enabled, enabled = !rootBusy, onCheckedChange = { setEnabled(it) })
        }

        // الحالة الحية
        ElevatedCard(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    when {
                        st.connectedSsid.isNotEmpty() -> "🟢 متصل الآن: ${st.connectedSsid}"
                        enabled && st.running -> "🟡 التلقائي يعمل — غير متصل بشبكة مسموحة الآن"
                        enabled -> "⏳ جارٍ التشغيل…"
                        else -> "⚪ التلقائي متوقف"
                    },
                    style = MaterialTheme.typography.bodyMedium
                )
                if (st.lastEvent.isNotEmpty()) {
                    Text(st.lastEvent, style = MaterialTheme.typography.bodySmall)
                }
                if (st.scanning || st.busy) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            }
        }

        // صلاحية الروت + زر الفحص
        ElevatedCard(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("🔐 صلاحية الروت", style = MaterialTheme.typography.titleMedium)
                Text(
                    when {
                        rootBusy -> "⏳ جارٍ طلب الصلاحية… اسمح للتطبيق في نافذة Magisk/KernelSU"
                        rootState == true -> "✅ ممنوحة"
                        rootState == false -> "🔴 غير ممنوحة — الفحص والاتصال التلقائي لن يعملا"
                        else -> "⚪ لم تُفحص بعد"
                    },
                    style = MaterialTheme.typography.bodySmall
                )
                OutlinedButton(
                    enabled = !rootBusy && !st.scanning && !st.busy,
                    onClick = { doScan() },
                    modifier = Modifier.fillMaxWidth()
                ) {
                                        Text(if (st.scanning) "⏳ جارٍ فحص الشبكات…" else "🔍 فحص الشبكات المتوفرة الآن")
                }
                OutlinedButton(
                    enabled = !rootBusy && !st.busy && !st.scanning,
                    onClick = { doRootRead() },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(if (st.busy) "⏳ جارٍ القراءة…" else "🔑 قراءة كلمات السر بالروت")
                }
            }
        }

        // الشبكات الظاهرة
        ElevatedCard(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    "📡 الشبكات المتوفرة (${st.networks.size})",
                    style = MaterialTheme.typography.titleMedium
                )
                if (st.networks.isEmpty()) {
                    Text(
                        "اضغط «فحص الشبكات المتوفرة الآن» لعرض الشبكات القريبة.",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                st.networks.forEach { ap ->
                    val sv = saved.firstOrNull { it.ssid == ap.ssid }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(ap.ssid, style = MaterialTheme.typography.bodyMedium)
                            Text(
                                "📶 " + "█".repeat(ap.bars) + "░".repeat(4 - ap.bars) + " ${ap.rssi}dBm • " +
                                    (if (ap.secured) "محمية" else "مفتوحة") +
                                    (if (sv != null) " • محفوظة" + (if (sv.auto) " (تلقائي)" else "") else ""),
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                        TextButton(onClick = { editSsid = ap.ssid; editSecure = ap.secured }) {
                            Text(if (sv != null) "تعديل" else if (ap.secured) "إضافة" else "السماح")
                        }
                    }
                    HorizontalDivider()
                }
            }
        }

        // شبكاتي المحفوظة
        ElevatedCard(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("📌 شبكاتي (${saved.size})", style = MaterialTheme.typography.titleMedium)
                if (saved.isEmpty()) {
                    Text(
                        "لا توجد شبكات محفوظة بعد. من قائمة الشبكات أعلاه: اضغط «إضافة» لشبكة محمية وأدخل كلمة سرها، " +
                            "أو «السماح» لشبكة مفتوحة.",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                saved.forEach { e ->
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.weight(1f)) {
                            Text(e.ssid, style = MaterialTheme.typography.bodyMedium)
                            Text(
                                (if (e.open) "شبكة مفتوحة — مسموح بها" else "محمية بكلمة سر") +
                                    (if (e.auto) " • اتصال تلقائي" else " • تلقائي متوقف") +
                                    (if (st.networks.isNotEmpty())
                                        (if (st.networks.any { it.ssid == e.ssid }) " • 🟢 متوفرة الآن" else " • ⚪ غير متوفرة الآن")
                                    else ""),
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                        Switch(
                            checked = e.auto,
                            onCheckedChange = { v -> saveEntry(e.copy(auto = v)) }
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        OutlinedButton(
                            onClick = { doConnect(e) },
                            enabled = !st.busy && !st.scanning,
                            modifier = Modifier.weight(1f)
                        ) { Text("اتصال الآن") }
                        TextButton(onClick = {
                            removeEntry(e.ssid)
                            toast("حُذفت ${e.ssid} من شبكاتي")
                        }) { Text("حذف") }
                    }
                    HorizontalDivider()
                }
            }
        }

        // شرح
        ElevatedCard(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("كيف يعمل:", style = MaterialTheme.typography.titleMedium)
                Text(
                    "• يفحص الشبكات القريبة كل 45 ثانية تقريباً وأنت مفعّل الاتصال التلقائي، ويتصل بأقوى شبكة متاحة من شبكاتك المفعّلة «تلقائي».",
                    style = MaterialTheme.typography.bodySmall
                )
                Text(
                    "• لا يتصل أبداً بشبكة لم تضفها أنت. الشبكات المفتوحة يتصل بها فقط بعد ضغط «السماح» وتفعيل مفتاح الاتصال التلقائي.",
                    style = MaterialTheme.typography.bodySmall
                )
                Text(
                    "• لا يكسر تشفير أي شبكة ولا يخمّن كلمات السر — يستخدم فقط كلمة السر التي تدخلها أنت.",
                    style = MaterialTheme.typography.bodySmall
                )
                Text(
                    "• إذا كنت متصلاً بشبكة مسموحة فلا يبدّل الاتصال. عند تعذّر الاتصال يعيد المحاولة تلقائياً.",
                    style = MaterialTheme.typography.bodySmall
                )
                Text(
                    "• يستخدم أوامر النظام عبر الروت (cmd wifi ثم wpa_cli احتياطاً)، فقد يختلف السلوك بين الأجهزة.",
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }
    }

    val edit = editSsid
    if (edit != null) {
        val existing = saved.firstOrNull { it.ssid == edit }
        var pass by remember(edit) { mutableStateOf(existing?.password ?: "") }
        var auto by remember(edit) { mutableStateOf(existing?.auto ?: true) }
        AlertDialog(
            onDismissRequest = { editSsid = null },
            title = { Text(edit) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (editSecure) {
                        OutlinedTextField(
                            value = pass,
                            onValueChange = { pass = it },
                            label = { Text("كلمة سر الشبكة") },
                            visualTransformation = PasswordVisualTransformation(),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                    } else {
                        Text("شبكة مفتوحة بدون كلمة سر. يُتصل بها تلقائياً فقط إذا فعّلت المفتاح أدناه.")
                    }
                    Text(
                        "«حفظ واتصال» يضيف الشبكة إلى جهازك ويتصل بها الآن.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Switch(checked = auto, onCheckedChange = { auto = it })
                        Spacer(Modifier.width(8.dp))
                        Text("اتصال تلقائي عندما تكون متاحة")
                    }
                }
            },
            confirmButton = {
                Row {
                    TextButton(onClick = {
                        if (editSecure && pass.isEmpty()) {
                            toast("أدخل كلمة السر أولاً")
                        } else {
                            saveEntry(SavedWifi(edit, pass, !editSecure, auto))
                            editSsid = null
                            toast("حُفظت $edit" + if (auto) " — ستتصل تلقائياً" else "")
                        }
                    }) { Text("حفظ") }
                    TextButton(onClick = {
                        if (editSecure && pass.isEmpty()) {
                            toast("أدخل كلمة السر أولاً")
                        } else {
                            val e = SavedWifi(edit, pass, !editSecure, auto)
                            saveEntry(e)
                            editSsid = null
                            doConnect(e)
                        }
                    }) { Text("حفظ واتصال") }
                }
            },
            dismissButton = {
                Row {
                    if (existing != null) {
                        TextButton(onClick = {
                            removeEntry(edit)
                            editSsid = null
                        }) { Text("حذف") }
                    }
                    TextButton(onClick = { editSsid = null }) { Text("إلغاء") }
                }
            }
        )
    }
}
