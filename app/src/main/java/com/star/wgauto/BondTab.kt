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
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
 * تبويب الدمج الذكي (SmartBond): مفتاح واحد للخدمة المستقلة التي توزع اتصالات
 * TCP بين الواي فاي وبيانات الجوال، مع حالة حية وشرح صادق لما يفعله الدمج فعلاً.
 */
@Composable
fun BondTab(app: WgApp) {
    val ctx = LocalContext.current
    val st by BondEngine.state.collectAsState()
    val enabled = st.mode != "off"
    val scope = rememberCoroutineScope()
    // null = جارٍ الفحص، true = الصلاحية ممنوحة، false = مرفوضة/غير متاحة
    var rootState by remember { mutableStateOf<Boolean?>(null) }
    var rootBusy by remember { mutableStateOf(false) }
    // إعدادات الدمج المُشفَّر عبر مُرحّل كلود فلاير (محفوظة فوراً عند الكتابة)
    var cfOn by remember { mutableStateOf(app.store.prefGet("cfRelay") == "1") }
    var cfUrl by remember { mutableStateOf(app.store.prefGet("cfRelayUrl") ?: "") }
    var cfToken by remember { mutableStateOf(app.store.prefGet("cfRelayToken") ?: "") }

    // فحص صلاحية الروت مرة عند فتح التبويب — على خيط خلفي دائماً،
    // لأن أول نداء su يفتح نافذة Magisk وينتظر ضغط المستخدم.
    LaunchedEffect(Unit) {
        rootState = withContext(Dispatchers.IO) { RootTools.isRooted() }
    }

    Column(
        Modifier.fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("🔗 الدمج الذكي (SmartBond)", style = MaterialTheme.typography.titleLarge)
        Text(
            "توزيع اتصالات تطبيقاتك بين الواي فاي وبيانات الجوال اتصالاً اتصالاً، " +
                "مع محاولة الشبكة الأخرى إذا فشل اتصال جديد. يعمل بالروت بلا سيرفر خارجي، " +
                "وعند اكتشاف VPN يتوقف الدمج مؤقتاً ثم يحاول الاستئناف بعد إيقافه.",
            style = MaterialTheme.typography.bodyMedium
        )

        // المفتاح الرئيسي
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                if (enabled) "الخدمة تعمل" else "الخدمة متوقفة",
                style = MaterialTheme.typography.titleMedium
            )
            Switch(
                checked = enabled,
                onCheckedChange = { want ->
                    app.store.prefPut("bondEnabled", if (want) "1" else "0")
                    if (want) {
                        // الفحص على خيط خلفي: أول نداء su يفتح نافذة Magisk وينتظر
                        // ضغط المستخدم — على خيط الواجهة كان يجمّد التطبيق ويُقتل الطلب.
                        rootBusy = true
                        scope.launch {
                            val rootOk = withContext(Dispatchers.IO) { RootTools.requestRoot() }
                            rootState = rootOk
                            rootBusy = false
                            if (!rootOk) {
                                Toast.makeText(
                                    ctx,
                                    "الروت غير ممنوح — اسمح للتطبيق في Magisk/KernelSU ثم أعد المحاولة",
                                    Toast.LENGTH_LONG
                                ).show()
                            } else {
                                BondService.start(ctx)
                                Toast.makeText(ctx, "جارٍ تشغيل الدمج…", Toast.LENGTH_SHORT).show()
                            }
                        }
                    } else {
                        BondService.stop(ctx)
                    }
                }
            )
        }

        // مؤشر صلاحية الروت — ظاهر دائماً مع زر طلب صريح
        ElevatedCard(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("🔐 صلاحية الروت", style = MaterialTheme.typography.titleMedium)
                Text(
                    when {
                        rootBusy -> "⏳ جارٍ طلب الصلاحية… اسمح للتطبيق في نافذة Magisk/KernelSU"
                        rootState == true -> "✅ ممنوحة — الدمج يعمل بصلاحيات الجذر"
                        rootState == false -> "🔴 غير ممنوحة — لن يعمل الدمج. اضغط الزر واسمح للتطبيق في Magisk/KernelSU"
                        else -> "⚪ لم تُفحص بعد"
                    },
                    style = MaterialTheme.typography.bodySmall
                )
                OutlinedButton(
                    enabled = !rootBusy,
                    onClick = {
                        rootBusy = true
                        scope.launch {
                            val ok = withContext(Dispatchers.IO) { RootTools.requestRoot() }
                            rootState = ok
                            rootBusy = false
                            Toast.makeText(
                                ctx,
                                if (ok) "✅ مُنحت صلاحية الروت"
                                else "لم تُمنح — افتح Magisk/KernelSU وامنح WG Auto صلاحية الجذر",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(if (rootState == true) "إعادة فحص صلاحية الروت" else "طلب صلاحية الروت الآن")
                }
            }
        }

        // بطاقة الحالة الحية
        ElevatedCard(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                when (st.mode) {
                    "off" -> Text("⚪ الخدمة متوقفة")
                    "starting" -> Text("⏳ جارٍ التشغيل…")
                    "running" -> Text("🟢 يعمل — توزيع لكل اتصال جديد")
                    "paused" -> Text("⏸ متوقف مؤقتاً: نفق VPN نشط — استئناف تلقائي بعد إيقافه")
                    "error" -> Text("🔴 خطأ: ${st.errorMsg}")
                }
                if (st.wifiIface.isNotEmpty()) {
                    Text(
                        "📶 واي فاي (${st.wifiIface}): " +
                            if (st.wifiRttMs >= 0) "${st.wifiRttMs}ms • الوزن ${st.wifiWeightPct}%"
                            else "الكمون غير مقاس • حصة السعة المقدّرة ${st.wifiWeightPct}%"
                    )
                }
                if (st.cellIface.isNotEmpty()) {
                    Text(
                        "📡 بيانات الجوال (${st.cellIface}): " +
                            if (st.cellRttMs >= 0) "${st.cellRttMs}ms • الوزن ${100 - st.wifiWeightPct}%"
                            else "الكمون غير مقاس • حصة السعة المقدّرة ${100 - st.wifiWeightPct}%"
                    )
                }
                if (st.mode == "running" || st.mode == "paused") {
                    Text("🔄 اتصالات نشطة الآن: ${st.activeConns}")
                    Text("📶 خرجت عبر الواي فاي: ${st.connsWifi} اتصال • ${fmtBytes(st.bytesWifi)}")
                    Text("📡 خرجت عبر البيانات: ${st.connsCell} اتصال • ${fmtBytes(st.bytesCell)}")
                    if (st.droppedConns > 0) {
                        Text("✗ اتصالات فشلت على الواجهتين معاً: ${st.droppedConns}")
                    }
                }
                if (st.lastEvent.isNotEmpty()) {
                    Text("آخر حدث: ${st.lastEvent}", style = MaterialTheme.typography.bodySmall)
                }
            }
        }

        // شريط الوزن الحي
        if (st.mode == "running" || st.mode == "paused") {
            LinearProgressIndicator(
                progress = { st.wifiWeightPct / 100f },
                modifier = Modifier.fillMaxWidth()
            )
            Text(
                "حصة السعة المقدّرة: واي فاي ${st.wifiWeightPct}% / بيانات ${100 - st.wifiWeightPct}% (ليست نسبة توزيع مضمونة)",
                style = MaterialTheme.typography.bodySmall
            )
        }

        // الدمج المُشفَّر عبر مُرحّل كلود فلاير (بلا VPS وبلا اشتراك)
        ElevatedCard(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("🔐 الدمج المُشفَّر (Cloudflare)", style = MaterialTheme.typography.titleMedium)
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        if (cfOn) "القنوات المُشفَّرة مفعّلة" else "معطّل — الاتصالات تخرج مباشرة",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Switch(
                        checked = cfOn,
                        onCheckedChange = { v ->
                            cfOn = v
                            app.store.prefPut("cfRelay", if (v) "1" else "0")
                            BondEngine.notifyRelaySettingsChanged()
                        }
                    )
                }
                OutlinedTextField(
                    value = cfUrl,
                    onValueChange = {
                        cfUrl = it
                        app.store.prefPut("cfRelayUrl", it)
                        BondEngine.notifyRelaySettingsChanged()
                    },
                    label = { Text("رابط المُرحّل (عنوان الـ Worker)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = cfToken,
                    onValueChange = {
                        cfToken = it
                        app.store.prefPut("cfRelayToken", it)
                        BondEngine.notifyRelaySettingsChanged()
                    },
                    label = { Text("رمز الوصول (BOND_TOKEN)") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                if (st.cfMsg.isNotEmpty()) {
                    Text(st.cfMsg, style = MaterialTheme.typography.bodySmall)
                }
                if (st.cfStreams > 0) {
                    Text(
                        "تدفّقات تمرّ الآن عبر القنوات المُشفَّرة: ${st.cfStreams}",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                Text(
                    "كيف يعمل: كل اتصال جديد يُفضَّل عبر قناة TLS مُشفَّرة إلى حافة كلود فلاير (خروج IP الحافة)، " +
                        "وقناة لكل شبكة ⇐ توزيع الاتصالات المتوازية بين الواي فاي والبيانات. عند فشل القناة " +
                        "يفشل الاتصال ولا يُجرّب المباشر تلقائياً. عند اكتشاف VPN تتوقف القنوات والدمج مؤقتاً، " +
                        "بما في ذلك النفق المقسّم.",
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }

        // شرح صادق لما يفعله الدمج فعلاً
        ElevatedCard(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("ما يفعله الدمج فعلاً:", style = MaterialTheme.typography.titleMedium)
                Text("• يوزّع اتصالات TCP بين الشبكتين بحسب الحمل والسعة المقدّرة من الاتصالات السابقة.", style = MaterialTheme.typography.bodySmall)
                Text("• عند فشل اتصال جديد عبر شبكة قد يحاول الأخرى؛ الاتصالات القائمة لا تنتقل تلقائياً.", style = MaterialTheme.typography.bodySmall)
                Text("• يجمّع السرعة عبر الاتصالات المتزامنة (تصفح/تحميلات متعددة). سرعة اتصال واحد تبقى بسرعة شبكته — تجميع الحزمة الواحدة يتطلب MPTCP على الطرفين.", style = MaterialTheme.typography.bodySmall)
                Text("• TCP/IPv4 فقط يُوزَّع؛ UDP وIPv6 يتبعان الشبكة الافتراضية كما هي.", style = MaterialTheme.typography.bodySmall)
                Text("• عند اكتشاف VPN، كاملاً أو مقسّماً، يتوقف الدمج مؤقتاً. لا يُعدّ ذلك ضماناً لمنع التسريب أثناء تغيّر حالة VPN.", style = MaterialTheme.typography.bodySmall)
                Text("• اتصالات النظام وDNS والعناوين المحلية (الراوتر وغيره) تُستثنى حفاظاً على الاستقرار.", style = MaterialTheme.typography.bodySmall)
                Text("• يستهلك بيانات الجوال بحسب وزنه — راقب الباقة إن كان وزن البيانات مرتفعاً.", style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

private fun fmtBytes(b: Long): String = when {
    b >= 1L shl 30 -> "%.1fGB".format(b / 1073741824.0)
    b >= 1L shl 20 -> "%.1fMB".format(b / 1048576.0)
    b >= 1L shl 10 -> "%.1fKB".format(b / 1024.0)
    else -> "${b}B"
}
