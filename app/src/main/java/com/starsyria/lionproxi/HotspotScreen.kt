package com.starsyria.lionproxi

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
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.net.Inet4Address
import java.net.NetworkInterface

private fun localAddresses(): List<Pair<String, String>> = try {
    NetworkInterface.getNetworkInterfaces().toList()
        .filter { it.isUp && !it.isLoopback }
        .flatMap { ni -> ni.inetAddresses.toList().filterIsInstance<Inet4Address>().map { ni.name to (it.hostAddress ?: "") } }
        .filter { it.second.isNotEmpty() }
} catch (e: Exception) {
    emptyList()
}

@Composable
fun HotspotScreen(modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    val clip = LocalClipboardManager.current
    val running by VpnState.relayRunning.collectAsState()
    val err by VpnState.relayMessage.collectAsState()
    val s by Store.settings.collectAsState()
    val adv by Advanced.status.collectAsState()
    val hotspotOn by Advanced.hotspotOn.collectAsState()
    var portText by remember(s.relayPort) { mutableStateOf(s.relayPort.toString()) }
    var addrs by remember { mutableStateOf(localAddresses()) }

    Column(
        modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text("بث الشبكة (Hotspot)", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
        Text(
            "شغّل نقطة الاتصال (Hotspot) في الهاتف، ثم فعّل البث هنا. الأجهزة المتصلة تضبط البروكسي يدوياً على عنوان الهاتف والمنفذ أدناه، فتمر حركتها عبر بروكسيك المدفوع.",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        OutlinedTextField(
            portText,
            { v ->
                portText = v.filter(Char::isDigit)
                portText.toIntOrNull()?.takeIf { it in 1024..65535 }?.let { p -> Store.update { it.copy(relayPort = p) } }
            },
            label = { Text("المنفذ (1024–65535)") }, singleLine = true, enabled = !running,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.fillMaxWidth(),
        )

        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            Text(if (running) "البث يعمل" else "البث متوقف", fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
            Switch(checked = running, onCheckedChange = { on ->
                if (on) {
                    if (Store.activeProfile() == null) {
                        android.widget.Toast.makeText(ctx, "أضف ملف بروكسي أولاً", android.widget.Toast.LENGTH_LONG).show()
                    } else {
                        startRelay(ctx)
                    }
                } else stopRelay(ctx)
            })
        }
        if (err != null) Text(err!!, color = Red)

        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                val canTransparent = s.advanced && adv.privileged
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    Column(Modifier.weight(1f)) {
                        Text("بث شفاف (تجريبي)", fontWeight = FontWeight.SemiBold)
                        Text("الأجهزة المتصلة تمر عبر البروكسي تلقائياً بلا أي ضبط عليها (يتطلب روت).", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(checked = s.advTransparent, enabled = canTransparent && !running, onCheckedChange = { v -> Store.update { it.copy(advTransparent = v) } })
                }
                when {
                    !canTransparent -> Text("فعّل «الوضع المتقدم» بصلاحية الروت من الإعدادات أولاً.", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    running && hotspotOn -> Text("● البث الشفاف يعمل", color = Green, fontWeight = FontWeight.SemiBold)
                    s.advTransparent -> Text("سيُفعَّل عند تشغيل البث. شغّل Hotspot الهاتف أولاً.", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (canTransparent) {
                    Text("يعمل مع TCP وDNS. UDP الآخر (ألعاب/مكالمات) محجوب على الأجهزة المتصلة لمنع التسرب.", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }

        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("عناوين الهاتف", fontWeight = FontWeight.SemiBold)
                    TextButton(onClick = { addrs = localAddresses() }) { Text("تحديث") }
                }
                if (addrs.isEmpty()) Text("لا توجد شبكة نشطة", color = MaterialTheme.colorScheme.onSurfaceVariant)
                addrs.forEach { (name, ip) ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Column {
                            Text("$ip:${s.relayPort}", fontSize = 16.sp)
                            Text(name, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        TextButton(onClick = { clip.setText(AnnotatedString("$ip:${s.relayPort}")) }) { Text("نسخ") }
                    }
                }
            }
        }

        Text(
            "على الجهاز المتصل: الإعدادات ← الواي فاي ← البروكسي ← يدوي (HTTP) بنفس العنوان والمنفذ، أو SOCKS5 في التطبيقات التي تدعمه. عنوان نقطة الاتصال عادةً يبدأ بـ 192.168 أو 172.",
            fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            "أمان: يقبل البث اتصالات الشبكة المحلية فقط، ولا يحتاج كلمة مرور. فعّله عندما تحتاجه فقط وكن واثقاً بالأجهزة المتصلة بنقطتك.",
            fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
