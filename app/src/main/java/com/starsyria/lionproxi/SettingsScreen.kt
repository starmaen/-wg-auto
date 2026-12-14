package com.starsyria.lionproxi

import android.content.Intent
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.TextButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun SettingsScreen(modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    val clip = LocalClipboardManager.current
    val logs by AppLog.lines.collectAsState()
    val s by Store.settings.collectAsState()
    var mtuText by remember(s.mtu) { mutableStateOf(s.mtu.toString()) }
    var dnsText by remember(s.customDns) { mutableStateOf(s.customDns) }

    Column(
        modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("الإعدادات", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)

        AdvancedCard(s)

        Text("DNS", fontWeight = FontWeight.SemiBold)
        Row(Modifier.fillMaxWidth().clickable { Store.update { it.copy(dnsMode = DnsMode.PROXY) } }, verticalAlignment = Alignment.CenterVertically) {
            RadioButton(selected = s.dnsMode == DnsMode.PROXY, onClick = { Store.update { it.copy(dnsMode = DnsMode.PROXY) } })
            Column {
                Text("عبر البروكسي (مُوصى به)")
                Text("يحل الأسماء عند خادم البروكسي، ويعمل حتى لو لم يدعم UDP.", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Row(Modifier.fillMaxWidth().clickable { Store.update { it.copy(dnsMode = DnsMode.CUSTOM) } }, verticalAlignment = Alignment.CenterVertically) {
            RadioButton(selected = s.dnsMode == DnsMode.CUSTOM, onClick = { Store.update { it.copy(dnsMode = DnsMode.CUSTOM) } })
            Column {
                Text("خوادم DNS مخصصة")
                Text("يتطلب أن يدعم البروكسي UDP.", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (s.dnsMode == DnsMode.CUSTOM) {
            OutlinedTextField(
                dnsText, { dnsText = it; Store.update { c -> c.copy(customDns = it) } },
                label = { Text("عناوين DNS مفصولة بفاصلة") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
            )
        }

        OutlinedTextField(
            mtuText,
            { v ->
                mtuText = v.filter(Char::isDigit)
                mtuText.toIntOrNull()?.takeIf { it in 576..1500 }?.let { m -> Store.update { it.copy(mtu = m) } }
            },
            label = { Text("MTU (576–1500)") }, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.fillMaxWidth(),
        )

        SwitchRow("تمرير IPv6", "فعّله فقط إذا كان البروكسي يدعم IPv6.", s.ipv6) { v -> Store.update { it.copy(ipv6 = v) } }
        SwitchRow("ترحيل UDP عبر SOCKS5", "للألعاب والمكالمات. يحتاج دعم UDP ASSOCIATE من مزود البروكسي.", s.udpRelay) { v -> Store.update { it.copy(udpRelay = v) } }

        Text("التغييرات تُطبَّق عند الاتصال التالي.", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)

        Text("الحماية والاستقرار", fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.primary)
        SwitchRow("قاطع الطوارئ (Kill Switch)", "عند سقوط البروكسي تُحجب الحركة بدل أن تخرج بدون حماية.", s.killSwitch) { v -> Store.update { it.copy(killSwitch = v) } }
        SwitchRow("إعادة الاتصال تلقائياً", "عند تغيّر الشبكة (واي فاي ↔ بيانات) أو انقطاع البروكسي.", s.autoReconnect) { v -> Store.update { it.copy(autoReconnect = v) } }
        SwitchRow("التبديل التلقائي بين البروكسيات", "إن فشل البروكسي الحالي ينتقل لبروكسي آخر من قائمتك (غير المنتهي).", s.failover) { v -> Store.update { it.copy(failover = v) } }
        SwitchRow("حماية الشاشة", "يمنع لقطات الشاشة وتسجيلها ويخفي المعاينة في التطبيقات الأخيرة.", s.secureScreen) { v -> Store.update { it.copy(secureScreen = v) } }
        SwitchRow("قفل التطبيق", "بصمة أو قفل الشاشة عند فتح التطبيق.", s.appLock) { v ->
            if (v && !canUseBiometric(ctx)) {
                Toast.makeText(ctx, "فعّل بصمة أو قفل شاشة في إعدادات الهاتف أولاً", Toast.LENGTH_LONG).show()
            } else {
                Store.update { it.copy(appLock = v) }
            }
        }
        TextButton(onClick = {
            try { ctx.startActivity(Intent(Settings.ACTION_VPN_SETTINGS)) } catch (_: Exception) {}
        }) { Text("إعدادات VPN في النظام ← فعّل «حظر الاتصالات بدون VPN» لحماية أقوى") }
        Text(
            "زر سريع: اسحب شريط الإعدادات السريعة ← تحرير ← أضف «Lion Proxi» للاتصال بلمسة واحدة.",
            fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("سجل الاتصال", fontWeight = FontWeight.SemiBold)
                    Row {
                        TextButton(onClick = { clip.setText(AnnotatedString(logs.joinToString("\n"))) }) { Text("نسخ") }
                        TextButton(onClick = { AppLog.clear() }) { Text("مسح") }
                    }
                }
                if (logs.isEmpty()) Text("لا أحداث بعد.", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                logs.takeLast(40).reversed().forEach {
                    Text(it, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                }
            }
        }

        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("حول التطبيق", fontWeight = FontWeight.SemiBold)
                Text("Lion Proxi 1.0.0")
                Text("Star Syria", color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("starsyria2500@gmail.com", color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("محرك النفق: hev-socks5-tunnel (رخصة MIT)", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun SwitchRow(title: String, sub: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
        Column(Modifier.weight(1f)) {
            Text(title)
            Text(sub, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
private fun AdvancedCard(s: AppSettings) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val st by Advanced.status.collectAsState()
    val guardOn by Advanced.guardOn.collectAsState()
    val ipv6Off by Advanced.ipv6Off.collectAsState()
    val batteryOk by Advanced.batteryOk.collectAsState()
    var busy by remember { mutableStateOf(false) }

    fun check(then: (Advanced.Status) -> Unit = {}) {
        busy = true
        scope.launch {
            val r = withContext(Dispatchers.IO) { Advanced.refresh() }
            busy = false
            then(r)
        }
    }

    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Column(Modifier.weight(1f)) {
                    Text("الوضع المتقدم (روت / Shizuku)", fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                    Text("حماية وشفافية أعمق على مستوى النظام.", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Switch(checked = s.advanced, onCheckedChange = { on ->
                    Store.update { it.copy(advanced = on) }
                    if (on) check { r ->
                        Toast.makeText(
                            ctx,
                            if (r.active) "الوضع المتقدم يعمل — ${r.label}" else "لم يُكتشف روت أو Shizuku",
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                })
            }

            if (s.advanced) {
                when {
                    busy -> Text("جارٍ الفحص… (قد يظهر طلب صلاحية روت)", fontSize = 13.sp)
                    st.active -> Text("● يعمل — ${st.label}", color = Green, fontWeight = FontWeight.SemiBold)
                    else -> Text("○ غير متاح: لم يُكتشف روت ولا Shizuku مفعّل بإذن", color = Red, fontSize = 13.sp)
                }
                Text(
                    "روت: ${if (st.rootAvailable) "متاح" else "غير متاح"}  •  Shizuku: " +
                        when {
                            !st.shizukuRunning -> "غير شغّال"
                            !st.shizukuGranted -> "شغّال (يحتاج إذناً)"
                            else -> "مفعّل (uid ${st.shizukuUid})"
                        },
                    fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row {
                    TextButton(enabled = !busy, onClick = { check() }) { Text("إعادة الفحص") }
                    if (st.shizukuRunning && !st.shizukuGranted) {
                        TextButton(onClick = { Advanced.requestShizuku() }) { Text("منح إذن Shizuku") }
                    }
                }

                if (st.privileged) {
                    SwitchRow(
                        "جدار ناري ضد التسرب" + if (guardOn) "  ● يعمل" else "",
                        "عند الاتصال يمنع أي حزمة تخرج من الشبكة الحقيقية خارج النفق (يتجاهل التطبيقات المستثناة).",
                        s.advGuard,
                    ) { v -> Store.update { it.copy(advGuard = v) } }
                    SwitchRow(
                        "تعطيل IPv6 في النظام أثناء الاتصال" + if (ipv6Off) "  ● يعمل" else "",
                        "يمنع تسرب IPv6 من أي مسار. يُعاد تلقائياً عند الفصل.",
                        s.advIpv6Off,
                    ) { v -> Store.update { it.copy(advIpv6Off = v) } }
                } else if (st.active) {
                    Text("هذا الوضع (adb فقط) يتيح استثناء البطارية؛ الجدار والبث الشفاف يتطلبان صلاحية روت.", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }

                if (st.active) {
                    TextButton(onClick = {
                        scope.launch {
                            val ok = withContext(Dispatchers.IO) { Advanced.exemptFromBattery() }
                            Toast.makeText(ctx, if (ok) "تم الاستثناء من توفير البطارية" else "تعذر الاستثناء", Toast.LENGTH_LONG).show()
                        }
                    }) { Text(if (batteryOk) "✓ مستثنى من توفير البطارية" else "استثناء من توفير البطارية") }
                }
                if (st.privileged) {
                    TextButton(onClick = {
                        scope.launch {
                            withContext(Dispatchers.IO) { Advanced.emergencyReset() }
                            Toast.makeText(ctx, "أُزيلت كل قواعد الحماية", Toast.LENGTH_LONG).show()
                        }
                    }) { Text("طوارئ: إزالة كل قواعد الحماية الآن") }
                }
            }
        }
    }
}
