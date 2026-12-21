package com.star.wgauto

import android.content.Context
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
 * TCP بين الواي فاي وكل شرائح الجوال حسب السرعة الحقيقية المقاسة، مع حالة حية لكل شبكة.
 */
@Composable
fun BondTab(app: WgApp) {
    val ctx = LocalContext.current
    val st by BondEngine.state.collectAsState()
    val enabled = st.mode != "off"
    val scope = rememberCoroutineScope()
    val bondPrefs = remember { ctx.getSharedPreferences("wgauto_bond", Context.MODE_PRIVATE) }
    // null = جارٍ الفحص، true = الصلاحية ممنوحة، false = مرفوضة/غير متاحة
    var rootState by remember { mutableStateOf<Boolean?>(null) }
    var rootBusy by remember { mutableStateOf(false) }
    // تفضيل الواي فاي (معامل ضرب على سرعته المقدّرة في الجدولة)
    var wifiBias by remember { mutableStateOf(bondPrefs.getFloat("wifiBias", 1f)) }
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
            "توزيع اتصالات تطبيقاتك بين الواي فاي وكل شرائح الجوال اتصالاً اتصالاً حسب السرعة الحقيقية المقاسة، " +
                "مع تجاوز فوري إلى شبكة أخرى عند الفشل. يعمل بالروت بلا سيرفر خارجي. " +
                "مع أي VPN (داخلي أو خارجي) لا يتوقف: مرور VPN يبقى داخل النفق كما هو، " +
                "والدمج يوزّع ما يخرج خارج النفق فقط (تطبيقات مستثناة من VPN أو نفق مقسّم). " +
                "مع نفق كامل (0.0.0.0/0) يمرّ كل المرور داخل النفق فلا يضيف الدمج سرعة.",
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
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                when (st.mode) {
                    "off" -> Text("⚪ الخدمة متوقفة")
                    "starting" -> Text("⏳ جارٍ التشغيل…")
                    "running" -> Text("🟢 يعمل — توزيع لكل اتصال جديد")
                    "paused" -> Text("⏸ متوقف مؤقتاً: نفق VPN داخلي كامل يمرّر كل المرور — استئناف تلقائي بعد إيقافه")
                    "error" -> Text("🔴 خطأ: ${st.errorMsg}")
                }

                // كل شبكة مكتشفة: واي فاي + كل شريحة جوال، مع مفتاح مشاركة لكل منها
                for (l in st.links) {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text("${if (l.wifi) "📶" else "📡"} ${l.title} (${l.iface})")
                            Text(
                                if (!l.enabled) "معطّلة من الدمج"
                                else if (l.down) "⛔ متوقفة — الاتصالات محوّلة لبقية الشبكات (تُفحص تلقائياً)"
                                else (if (l.rttMs >= 0) "${l.rttMs}ms" else "غير متاحة الآن") +
                                    " • سرعة مقدّرة ${fmtMbps(l.capMbps)} • الآن ${fmtMbps(l.liveMbps)} • حصة ${l.sharePct}%",
                                style = MaterialTheme.typography.bodySmall
                            )
                            Text(
                                "اتصالات نشطة ${l.active} • خرج ${l.conns} اتصال • ${fmtBytes(l.bytes)}",
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                        Switch(
                            checked = l.enabled,
                            onCheckedChange = { on -> BondEngine.setLinkEnabled(ctx, l.label, on) }
                        )
                    }
                }
                if (st.links.isEmpty() && st.mode != "off") {
                    Text("لم تُكتشف شبكات بعد…", style = MaterialTheme.typography.bodySmall)
                }
                if (st.mode == "running" || st.mode == "paused") {
                    Text("🔄 اتصالات نشطة الآن: ${st.activeConns}")
                    if (st.droppedConns > 0) {
                        Text("✗ اتصالات فشلت على كل الشبكات: ${st.droppedConns}")
                    }
                }
                if (st.lastEvent.isNotEmpty()) {
                    Text("آخر حدث: ${st.lastEvent}", style = MaterialTheme.typography.bodySmall)
                }
            }
        }

        // شريط الحصص الحي
        if ((st.mode == "running" || st.mode == "paused") && st.links.any { it.enabled }) {
            LinearProgressIndicator(
                progress = { st.wifiWeightPct / 100f },
                modifier = Modifier.fillMaxWidth()
            )
            Text(
                "توزيع الاتصالات الجديدة بحسب السرعة: " +
                    st.links.filter { it.enabled }
                        .joinToString(" / ") { "${it.title.removeSuffix(" 🌍")} ${it.sharePct}%" },
                style = MaterialTheme.typography.bodySmall
            )
        }

        // السرعة الفعلية + تفضيل الواي فاي
        ElevatedCard(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("⚖️ تفضيل الواي فاي", style = MaterialTheme.typography.titleMedium)
                Text(
                    "يُضرب في سرعة الواي فاي المقدّرة عند التوزيع: 1× = بحسب السرعة فقط، 2× = ضعف الأفضلية " +
                        "(لتوفير باقة الجوال/التجوال). الشبكة البطيئة فعلاً لا تُعطى أكثر مما تتحمل.",
                    style = MaterialTheme.typography.bodySmall
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for ((txt, v) in listOf("1×" to 1f, "1.5×" to 1.5f, "2×" to 2f, "3×" to 3f)) {
                        OutlinedButton(
                            onClick = {
                                wifiBias = v
                                bondPrefs.edit().putFloat("wifiBias", v).apply()
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(if (wifiBias == v) "✓ $txt" else txt)
                        }
                    }
                }
                OutlinedButton(
                    enabled = st.mode == "running",
                    onClick = {
                        BondEngine.remeasureNow()
                        Toast.makeText(ctx, "جارٍ قياس السرعة الفعلية لكل شبكة…", Toast.LENGTH_SHORT).show()
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("🔄 قياس السرعة الفعلية الآن")
                }
                Text(
                    "القياس يستهلك نحو 4.5MB من كل شبكة جوال و9MB من الواي فاي. يتكرر تلقائياً عند تغيّر الشبكة " +
                        "أو عند الخمول، وبين ذلك تُقاس السرعة مجاناً من حركة تطبيقاتك الفعلية.",
                    style = MaterialTheme.typography.bodySmall
                )
            }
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
                        }
                    )
                }
                OutlinedTextField(
                    value = cfUrl,
                    onValueChange = {
                        cfUrl = it
                        app.store.prefPut("cfRelayUrl", it)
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
                        "وقناة لكل شبكة ⇐ تجميع عبر كل الشبكات معاً. عند فشل القناة يُجرّب الاتصال المباشر " +
                        "تلقائياً على نفس الشبكة فلا ينقطع شيء. أثناء أي VPN نشط تُوقَف القنوات تلقائياً (لا اتصال خارج النفق)، " +
                        "وفي وضع النفق المقسّم أو مع تطبيقات مستثناة من VPN يعمل الدمج فعلاً للباقي.",
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }

        // شرح صادق لما يفعله الدمج فعلاً
        ElevatedCard(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("ما يفعله الدمج فعلاً:", style = MaterialTheme.typography.titleMedium)
                Text("• يوزّع كل اتصال TCP جديد بين كل الشبكات (واي فاي + الشريحتين) بنسبة سرعتها الحقيقية: قياس متعدد التدفقات + ذروة الحركة الفعلية المرصودة.", style = MaterialTheme.typography.bodySmall)
                Text("• الشريحة الثانية تعمل فقط إن كان جهازك يسمح ببيانات الشريحتين معاً؛ وإلا لن تظهر في القائمة.", style = MaterialTheme.typography.bodySmall)
                Text("• عند فشل الاتصال عبر شبكة يجرب الأخرى تلقائياً — تجاوز فوري للانقطاع.", style = MaterialTheme.typography.bodySmall)
                Text("• يجمّع السرعة عبر الاتصالات المتزامنة (تصفح/تحميلات متعددة). سرعة اتصال واحد تبقى بسرعة شبكته — تجميع الحزمة الواحدة يتطلب MPTCP على الطرفين.", style = MaterialTheme.typography.bodySmall)
                Text("• TCP/IPv4 فقط يُوزَّع؛ UDP وIPv6 يتبعان الشبكة الافتراضية كما هي.", style = MaterialTheme.typography.bodySmall)
                Text("• النفق أولاً: مرور أي VPN (واير جوارد/OpenVPN/غيره) يبقى داخل النفق ولا يخرج شيء خارجه. الدمج يعمل فقط على ما يخرج خارج النفق: تطبيقات مستثناة من VPN خارجي، أو نفق داخلي مقسّم (AllowedIPs جزئي). النفق الكامل يمرّر كل شيء داخله، والنفق نفسه اتصال واحد بسرعة شبكة واحدة، فلا يضيف الدمج سرعة معه.", style = MaterialTheme.typography.bodySmall)
                Text("• اتصالات النظام وDNS والعناوين المحلية (الراوتر وغيره) تُستثنى حفاظاً على الاستقرار.", style = MaterialTheme.typography.bodySmall)
                Text("• شبكة عليها 🌍 تجوال: عطّلها بمفتاحها إن أردت حماية رصيدك، أو ارفع تفضيل الواي فاي.", style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

private fun fmtMbps(m: Double): String =
    if (m >= 10) "%.0f Mbps".format(m) else "%.1f Mbps".format(m)

private fun fmtBytes(b: Long): String = when {
    b >= 1L shl 30 -> "%.1fGB".format(b / 1073741824.0)
    b >= 1L shl 20 -> "%.1fMB".format(b / 1048576.0)
    b >= 1L shl 10 -> "%.1fKB".format(b / 1024.0)
    else -> "${b}B"
}
