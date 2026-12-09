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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

/**
 * تبويب الدمج الذكي (SmartBond): مفتاح واحد للخدمة المستقلة التي توزع اتصالات
 * TCP بين الواي فاي وبيانات الجوال، مع حالة حية وشرح صادق لما يفعله الدمج فعلاً.
 */
@Composable
fun BondTab(app: WgApp) {
    val ctx = LocalContext.current
    val st by BondEngine.state.collectAsState()
    val enabled = st.mode != "off"

    Column(
        Modifier.fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("🔗 الدمج الذكي (SmartBond)", style = MaterialTheme.typography.titleLarge)
        Text(
            "توزيع اتصالات تطبيقاتك بين الواي فاي وبيانات الجوال اتصالاً اتصالاً حسب قياس السرعة، " +
                "مع تجاوز فوري إلى الشبكة الأخرى عند الفشل. يعمل بالروت بلا سيرفر خارجي، " +
                "ويتوقف مؤقتاً تلقائياً عند تشغيل أي نفق VPN ثم يستأنف بعد إيقافه — بلا تعطيل أية ميزة.",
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
                        val rootOk = RootTools.su("id -u").first == 0
                        if (!rootOk) {
                            Toast.makeText(ctx, "الروت غير متاح — لا يمكن تشغيل الدمج", Toast.LENGTH_LONG).show()
                        } else {
                            BondService.start(ctx)
                            Toast.makeText(ctx, "جارٍ تشغيل الدمج…", Toast.LENGTH_SHORT).show()
                        }
                    } else {
                        BondService.stop(ctx)
                    }
                }
            )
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
                            else "غير متاحة الآن"
                    )
                }
                if (st.cellIface.isNotEmpty()) {
                    Text(
                        "📡 بيانات الجوال (${st.cellIface}): " +
                            if (st.cellRttMs >= 0) "${st.cellRttMs}ms • الوزن ${100 - st.wifiWeightPct}%"
                            else "غير متاحة الآن"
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
                "توزيع الاتصالات الجديدة: واي فاي ${st.wifiWeightPct}% / بيانات ${100 - st.wifiWeightPct}%",
                style = MaterialTheme.typography.bodySmall
            )
        }

        // شرح صادق لما يفعله الدمج فعلاً
        ElevatedCard(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("ما يفعله الدمج فعلاً:", style = MaterialTheme.typography.titleMedium)
                Text("• يوزّع كل اتصال TCP جديد بين الشبكتين حسب قياس الكمون كل 20 ثانية (الأسرع وزن أعلى، بسقوف 15–85%).", style = MaterialTheme.typography.bodySmall)
                Text("• عند فشل الاتصال عبر شبكة يجرب الأخرى تلقائياً — تجاوز فوري للانقطاع.", style = MaterialTheme.typography.bodySmall)
                Text("• يجمّع السرعة عبر الاتصالات المتزامنة (تصفح/تحميلات متعددة). سرعة اتصال واحد تبقى بسرعة شبكته — تجميع الحزمة الواحدة يتطلب MPTCP على الطرفين.", style = MaterialTheme.typography.bodySmall)
                Text("• TCP/IPv4 فقط يُوزَّع؛ UDP وIPv6 يتبعان الشبكة الافتراضية كما هي.", style = MaterialTheme.typography.bodySmall)
                Text("• أولوية النفق: مع أي نفق (WireGuard/OpenVPN/Xray أو VPN خارجي) يتوقف مؤقتاً ولا يعطّله أبداً.", style = MaterialTheme.typography.bodySmall)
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
