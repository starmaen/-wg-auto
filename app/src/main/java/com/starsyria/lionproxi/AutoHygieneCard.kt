package com.starsyria.lionproxi

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

/**
 * بطاقة «الانتقاء والحذف التلقائي» في تبويب البروكسي:
 *  - مفتاح الانتقاء التلقائي (يُفحص الكل ويُختار الأسرع العامل عند كل اتصال).
 *  - مفتاح الحذف التلقائي: المنتهي صلاحيته + من بلغ حد الإخفاقات المتتالية (فردية أو جماعية).
 *  - أزرار حذف يدوي/جماعي فوري: المنتهية، الفاشلة، وتصفير العدّادات.
 */
@Composable
fun AutoHygieneCard() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val s by Store.settings.collectAsState()
    val profiles by Store.profiles.collectAsState()
    val running by ProxyHealth.running.collectAsState()
    val progress by ProxyHealth.progress.collectAsState()
    val lastSweep by ProxyHealth.lastSweep.collectAsState()
    val best by ProxyHealth.lastBest.collectAsState()
    var status by remember { mutableStateOf<String?>(null) }
    var pending by remember { mutableStateOf<PendingBulk?>(null) }

    val nowTs = System.currentTimeMillis()
    val limit = s.failLimitSafe
    val expiredCount = profiles.count { ProxyHealth.Rules.isExpired(it.expiry, nowTs) }
    val failingCount = profiles.count { ProxyHealth.Rules.isFailing(it.fails, limit) }
    val workingCount = profiles.count { it.lastMs > 0 && it.fails == 0 }

    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
        Column(
            Modifier.fillMaxWidth().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text("🎯 الانتقاء والحذف التلقائي", fontWeight = FontWeight.Bold, fontSize = 17.sp)
            Text(
                "الفحص الفردي والجماعي يُحسبان في نفس العدّاد، وأول نجاح يصفّره.",
                fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            // ---------------- الانتقاء التلقائي
            HygieneSwitchRow(
                title = "الانتقاء التلقائي للأفضل والأسرع",
                sub = "عند كل اتصال تُفحص البروكسيات الصالحة ويُختار الأسرع العامل تلقائياً.",
                checked = s.autoPick,
            ) { v ->
                Store.update { it.copy(autoPick = v) }
                status = if (v) "سيُختار الأسرع تلقائياً عند الاتصال" else "الاختيار يدوي الآن"
            }
            if (s.autoPick && best != null && best!!.ok) {
                Text(
                    "آخر انتقاء: ${best!!.name} — ${best!!.ms}ms",
                    fontSize = 12.sp, color = MaterialTheme.colorScheme.primary,
                )
            }

            HorizontalDivider(Modifier.padding(vertical = 4.dp))

            // ---------------- الحذف التلقائي
            HygieneSwitchRow(
                title = "الحذف التلقائي 🧹",
                sub = "حذف تلقائي لما انتهت صلاحيته أو تجاوز حد الإخفاقات (قبل الاتصال وبعد كل فحص).",
                checked = s.autoPurge,
            ) { v ->
                Store.update { it.copy(autoPurge = v) }
                status = if (v) "الحذف التلقائي مفعّل" else "الحذف التلقائي متوقف — الحذف يدوي فقط"
            }

            if (s.autoPurge) {
                HygieneSwitchRow(
                    title = "حذف ما انتهت صلاحيته الزمنية",
                    sub = "يُقارن تاريخ الانتهاء بساعة الجهاز.",
                    checked = s.purgeExpired,
                ) { v -> Store.update { it.copy(purgeExpired = v) } }

                HygieneSwitchRow(
                    title = "حذف من يفشل $limit اختبارات متتالية",
                    sub = "ينطبق على الاختبار الفردي والجماعي وفحص الصحة الدوري.",
                    checked = s.purgeFailed,
                ) { v -> Store.update { it.copy(purgeFailed = v) } }

                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("حد الإخفاقات قبل الحذف: $limit", Modifier.weight(1f), fontSize = 13.sp)
                    TextButton(
                        enabled = limit > 2,
                        onClick = { Store.update { it.copy(failLimit = (it.failLimitSafe - 1).coerceAtLeast(2)) } },
                    ) { Text("−") }
                    TextButton(
                        enabled = limit < 10,
                        onClick = { Store.update { it.copy(failLimit = (it.failLimitSafe + 1).coerceAtMost(10)) } },
                    ) { Text("+") }
                }
            }

            // ---------------- الملخّص
            Text(
                "الإجمالي ${profiles.size}  •  يعمل ${workingCount}  •  منتهي $expiredCount  •  فاشل $failingCount",
                fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (running) {
                Text(
                    "جارٍ الفحص… ${progress.first}/${progress.second}",
                    fontSize = 12.sp, color = MaterialTheme.colorScheme.primary,
                )
            }
            lastSweep?.let { rep ->
                if (rep.count > 0) Text("آخر تنظيف: ${rep.summary}", fontSize = 12.sp, color = Red)
            }
            status?.let { Text(it, fontSize = 12.sp, color = MaterialTheme.colorScheme.primary) }

            // ---------------- أزرار فورية
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(
                    enabled = profiles.isNotEmpty() && !running,
                    onClick = {
                        scope.launch {
                            status = "جارٍ التنظيف…"
                            val rep = ProxyHealth.sweep("يدوي")
                            status = rep.summary
                            Toast.makeText(ctx, rep.summary, Toast.LENGTH_LONG).show()
                        }
                    },
                ) { Text("تنظيف الآن") }

                TextButton(
                    enabled = expiredCount > 0,
                    onClick = { pending = PendingBulk(PendingBulk.Kind.EXPIRED, expiredCount) },
                ) { Text("حذف المنتهية ($expiredCount)") }

                TextButton(
                    enabled = failingCount > 0,
                    onClick = { pending = PendingBulk(PendingBulk.Kind.FAILING, failingCount) },
                ) { Text("حذف الفاشلة ($failingCount)") }

                TextButton(
                    enabled = profiles.any { it.tested },
                    onClick = {
                        Store.resetHealth()
                        status = "صُفّرت عدّادات الإخفاقات"
                    },
                ) { Text("تصفير العدّادات") }
            }
        }
    }

    pending?.let { req ->
        BulkDeleteDialog(
            count = req.count,
            label = if (req.kind == PendingBulk.Kind.EXPIRED) "بروكسي انتهت صلاحيته" else "بروكسي فشل $limit اختبارات",
            onDismiss = { pending = null },
            onConfirm = {
                pending = null
                scope.launch {
                    val removed = when (req.kind) {
                        PendingBulk.Kind.EXPIRED -> ProxyHealth.purgeExpiredNow().size
                        PendingBulk.Kind.FAILING -> ProxyHealth.purgeFailingNow().size
                    }
                    status = "حُذف $removed بروكسي"
                    Toast.makeText(ctx, "حُذف $removed بروكسي", Toast.LENGTH_LONG).show()
                }
            },
        )
    }
}

/** نوع الحذف الجماعي المطلوب من البطاقة. */
data class PendingBulk(val kind: Kind, val count: Int) {
    enum class Kind { EXPIRED, FAILING }
}

/** حوار تأكيد موحّد لأي حذف جماعي. */
@Composable
fun BulkDeleteDialog(count: Int, label: String, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("تأكيد الحذف") },
        text = {
            Text("سيُحذف $count $label نهائياً. لا يمكن التراجع — صدّر نسخة احتياطية إن أردت الرجوع لاحقاً.")
        },
        confirmButton = {
            Button(
                onClick = onConfirm,
                colors = ButtonDefaults.buttonColors(containerColor = Red),
            ) { Text("حذف") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("إلغاء") } },
    )
}

@Composable
internal fun HygieneSwitchRow(title: String, sub: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 14.sp)
            if (sub.isNotEmpty()) {
                Text(sub, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Switch(checked = checked, onCheckedChange = onChange, modifier = Modifier.width(52.dp))
    }
}
