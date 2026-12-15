package com.starsyria.lionproxi

import android.app.Activity
import android.net.VpnService
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun HomeScreen(modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    val state by VpnState.state.collectAsState()
    val msg by VpnState.message.collectAsState()
    val rxSpeed by VpnState.rxSpeed.collectAsState()
    val txSpeed by VpnState.txSpeed.collectAsState()
    val rx by VpnState.rxBytes.collectAsState()
    val tx by VpnState.txBytes.collectAsState()
    val profiles by Store.profiles.collectAsState()
    val activeId by Store.activeId.collectAsState()
    val active = profiles.firstOrNull { it.id == activeId }
    val currentName by VpnState.currentProfile.collectAsState()
    val settings by Store.settings.collectAsState()
    val autoBest by ProxyHealth.lastBest.collectAsState()
    val autoProgress by ProxyHealth.progress.collectAsState()
    val adv by Advanced.status.collectAsState()
    val guardOn by Advanced.guardOn.collectAsState()
    val hotspotOn by Advanced.hotspotOn.collectAsState()
    val ipv6Off by Advanced.ipv6Off.collectAsState()
    var menu by remember { mutableStateOf(false) }

    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        if (res.resultCode == Activity.RESULT_OK) startVpn(ctx)
    }

    fun toggle() {
        if (state == ConnState.CONNECTED || state == ConnState.CONNECTING || state == ConnState.RECONNECTING) {
            stopVpn(ctx)
            return
        }
        if (active == null) {
            Toast.makeText(ctx, "أضف ملف بروكسي أولاً من تبويب «البروكسي»", Toast.LENGTH_LONG).show()
            return
        }
        val i = VpnService.prepare(ctx)
        if (i != null) launcher.launch(i) else startVpn(ctx)
    }

    val color = when (state) {
        ConnState.CONNECTED -> Green
        ConnState.CONNECTING, ConnState.RECONNECTING -> Color(0xFFE0A030)
        ConnState.ERROR -> Red
        ConnState.DISCONNECTED -> MaterialTheme.colorScheme.primary
    }
    val label = when (state) {
        ConnState.CONNECTED -> "متصل"
        ConnState.CONNECTING -> "جارٍ الاتصال…"
        ConnState.RECONNECTING -> "إعادة الاتصال…"
        ConnState.ERROR -> "فشل الاتصال"
        ConnState.DISCONNECTED -> "غير متصل"
    }

    Column(
        modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(18.dp),
    ) {
        Text("Lion Proxi", fontSize = 26.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)

        if (settings.advanced && adv.active) {
            val feats = buildList {
                if (guardOn) add("جدار الحماية")
                if (hotspotOn) add("بث شفاف")
                if (ipv6Off) add("IPv6 معطّل")
            }
            Card(colors = CardDefaults.cardColors(containerColor = Green.copy(alpha = 0.18f)), modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    Text("⚡ الوضع المتقدم يعمل — ${adv.label}", fontWeight = FontWeight.SemiBold)
                    if (feats.isNotEmpty()) Text(feats.joinToString("  •  "), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        } else if (settings.advanced) {
            Card(colors = CardDefaults.cardColors(containerColor = Red.copy(alpha = 0.15f)), modifier = Modifier.fillMaxWidth()) {
                Text("الوضع المتقدم مفعّل لكنه غير متاح (لا روت ولا Shizuku) — راجع الإعدادات.", Modifier.padding(12.dp), fontSize = 13.sp)
            }
        }

        Box(
            Modifier.padding(top = 12.dp).size(190.dp).clip(CircleShape).background(color).clickable { toggle() },
            contentAlignment = Alignment.Center,
        ) {
            val icon = when (state) {
                ConnState.CONNECTED -> Icons.Default.Check
                ConnState.CONNECTING, ConnState.RECONNECTING -> Icons.Default.Refresh
                ConnState.ERROR -> Icons.Default.Warning
                ConnState.DISCONNECTED -> Icons.Default.PlayArrow
            }
            Icon(icon, contentDescription = null, tint = Color.White, modifier = Modifier.size(84.dp))
        }
        Text(label, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
        Text(
            if (state == ConnState.CONNECTED || state == ConnState.CONNECTING || state == ConnState.RECONNECTING) "اضغط للإيقاف" else "اضغط للاتصال",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        if (state == ConnState.ERROR && msg != null) {
            Card(colors = CardDefaults.cardColors(containerColor = Red.copy(alpha = 0.18f)), modifier = Modifier.fillMaxWidth()) {
                Text(msg ?: "", Modifier.padding(14.dp))
            }
        }

        if (state == ConnState.RECONNECTING && msg != null) {
            Card(colors = CardDefaults.cardColors(containerColor = Color(0xFFE0A030).copy(alpha = 0.2f)), modifier = Modifier.fillMaxWidth()) {
                Text(msg ?: "", Modifier.padding(14.dp))
            }
        }
        if (state == ConnState.CONNECTED && currentName != null && active != null && currentName != active.name) {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer), modifier = Modifier.fillMaxWidth()) {
                Text("تم التبديل تلقائياً إلى: $currentName", Modifier.padding(14.dp))
            }
        }
        val left = active?.let { daysLeft(it.expiry) }
        if (active != null && left != null && left <= 3) {
            Card(colors = CardDefaults.cardColors(containerColor = Red.copy(alpha = 0.18f)), modifier = Modifier.fillMaxWidth()) {
                Text("${active.name}: ${expiryText(active.expiry)}", Modifier.padding(14.dp))
            }
        }

        Card(modifier = Modifier.fillMaxWidth().clickable { menu = true }) {
            Column(Modifier.padding(16.dp)) {
                Text("البروكسي الحالي", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
                Text(active?.name ?: "لا يوجد — اضغط للاختيار", fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                if (active != null) Text("${active.host}:${active.port}", color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (active != null) expiryText(active.expiry)?.let { Text(it, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                profiles.forEach { p ->
                    DropdownMenuItem(text = { Text(p.name) }, onClick = { Store.setActive(p.id); menu = false })
                }
            }
        }

        if (settings.autoPick) {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(12.dp)) {
                    Text("🎯 الانتقاء التلقائي مفعّل", fontWeight = FontWeight.SemiBold)
                    Text(
                        "عند كل اتصال تُفحص البروكسيات الصالحة ويُختار الأسرع العامل تلقائياً.",
                        fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    autoBest?.let { b ->
                        if (b.ok) Text("آخر انتقاء: ${b.name} — ${b.ms}ms", fontSize = 12.sp, color = Green)
                    }
                    if (state == ConnState.CONNECTING && autoProgress.second > 0) {
                        Text("جارٍ فحص ${autoProgress.first}/${autoProgress.second}…", fontSize = 12.sp)
                    }
                }
            }
        }
        if (state == ConnState.CONNECTED || state == ConnState.CONNECTING || state == ConnState.RECONNECTING) {
            Text("لتغيير البروكسي أو الإعدادات: افصل ثم اتصل من جديد", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
        }

        if (state == ConnState.CONNECTED) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                StatCard("تنزيل", "${formatBytes(rxSpeed)}/ث", formatBytes(rx), Modifier.weight(1f))
                StatCard("رفع", "${formatBytes(txSpeed)}/ث", formatBytes(tx), Modifier.weight(1f))
            }
        }

        if (settings.killSwitch) {
            Text("قاطع الطوارئ مفعّل: عند سقوط البروكسي تُحجب الحركة بدل أن تتسرب.", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        LeakTestCard(active, settings)
    }
}

@Composable
private fun LeakTestCard(active: ProxyProfile?, settings: AppSettings) {
    val scope = rememberCoroutineScope()
    var running by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<LeakTest.Result?>(null) }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("فحص التسريب", fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
            Text("يقارن عنوانك الحقيقي بعنوان الخروج عبر البروكسي.", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Button(
                enabled = active != null && !running,
                onClick = {
                    running = true
                    scope.launch {
                        result = withContext(Dispatchers.IO) { LeakTest.run(active!!) }
                        running = false
                    }
                },
            ) { Text(if (running) "جارٍ الفحص…" else "ابدأ الفحص") }

            result?.let { r ->
                r.real?.let { Text("عنوانك الحقيقي: ${it.ip} — ${it.country} — ${it.isp}", fontSize = 13.sp) }
                    ?: Text("تعذر قراءة عنوانك الحقيقي (لا إنترنت مباشر؟)", fontSize = 13.sp)
                r.exit?.let { Text("عنوان الخروج: ${it.ip} — ${it.country} — ${it.isp}", fontSize = 13.sp) }
                if (r.error != null) Text(r.error, color = Red, fontSize = 13.sp)
                if (r.real != null && r.exit != null) {
                    if (r.real.ip == r.exit.ip) Text("⚠ العنوانان متطابقان: البروكسي لا يخفي عنوانك.", color = Red, fontSize = 13.sp)
                    else Text("✓ عنوانك الحقيقي مخفي.", color = Green, fontSize = 13.sp)
                }
                Text(
                    if (settings.dnsMode == DnsMode.PROXY) "✓ DNS يُحل عند البروكسي (لا تسريب DNS)."
                    else "DNS مخصص: يمر عبر النفق ويحتاج دعم UDP من البروكسي.",
                    fontSize = 13.sp,
                )
                Text(
                    if (settings.ipv6) "IPv6 مفعّل داخل النفق." else "✓ IPv6 محجوب داخل النفق (لا تسريب IPv6).",
                    fontSize = 13.sp,
                )
            }
        }
    }
}

@Composable
private fun StatCard(title: String, speed: String, total: String, modifier: Modifier) {
    Card(modifier) {
        Column(Modifier.padding(14.dp)) {
            Text(title, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
            Text(speed, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
            Text("الإجمالي $total", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
        }
    }
}
