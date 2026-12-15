package com.starsyria.lionproxi

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

@Composable
fun ProxySourcesCard() {
    val scope = rememberCoroutineScope()
    var urls by remember { mutableStateOf(Store.proxyFeedUrls()) }
    var url by remember { mutableStateOf("") }
    var pasteOpen by remember { mutableStateOf(false) }
    var pasteText by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }

    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
        Column(
            Modifier.fillMaxWidth().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text("مصادر بروكسي متعددة", fontWeight = FontWeight.Bold, fontSize = 17.sp)
            Text(
                "أضف روابط HTTPS للقوائم، أو استورد ملفًا، أو الصق عدة أسطر. " +
                    "الصيغ: IP:PORT أو IP:PORT:USER:PASS أو socks5://…",
                fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            OutlinedTextField(
                value = url, onValueChange = { url = it.trim() },
                label = { Text("رابط قائمة HTTPS") }, singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {
                    val value = url.trim()
                    when {
                        !value.startsWith("https://") -> status = "استخدم رابط HTTPS مباشرًا لملف قائمة"
                        value in urls -> status = "هذا المصدر مضاف مسبقًا"
                        else -> {
                            urls = urls + value
                            Store.setProxyFeedUrls(urls)
                            url = ""
                            status = "حُفظ المصدر؛ اضغط «تحديث المصادر»"
                        }
                    }
                }) { Text("إضافة المصدر") }

                Button(enabled = !busy && urls.isNotEmpty(), onClick = {
                    busy = true
                    status = "جارٍ تحديث ${urls.size} مصدر…"
                    scope.launch {
                        val all = mutableListOf<ProxyProfile>()
                        val errors = mutableListOf<String>()
                        for (feed in urls) {
                            try { all += ProxyImport.fetchHttpsFeed(feed) }
                            catch (e: Exception) {
                                errors += "${android.net.Uri.parse(feed).host}: ${e.message}"
                            }
                        }
                        if (all.isNotEmpty()) Store.mergeImportedProfiles(all)
                        status = if (all.isEmpty()) {
                            errors.take(2).joinToString("؛ ").ifBlank { "لم أجد بروكسيات" }
                        } else {
                            "تم جلب ${all.distinctBy { it.id }.size} بروكسي" +
                                if (errors.isEmpty()) " من ${urls.size} مصدر" else "؛ تعذر جلب ${errors.size}"
                        }
                        busy = false
                    }
                }) { Text(if (busy) "جارٍ التحديث…" else "تحديث المصادر") }
            }

            urls.forEach { feed ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(android.net.Uri.parse(feed).host ?: feed, Modifier.weight(1f), fontSize = 12.sp)
                    TextButton(onClick = {
                        urls = urls - feed
                        Store.setProxyFeedUrls(urls)
                        status = "حُذف المصدر؛ البروكسيات المستوردة بقيت محفوظة"
                    }) { Text("حذف") }
                }
            }

            TextButton(onClick = { pasteOpen = true }) { Text("لصق مجموعة بروكسيات") }
            if (status.isNotBlank()) {
                Text(status, fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
            }
        }
    }

    if (pasteOpen) {
        AlertDialog(
            onDismissRequest = { pasteOpen = false },
            title = { Text("لصق عدة بروكسيات") },
            text = {
                OutlinedTextField(
                    value = pasteText, onValueChange = { pasteText = it },
                    label = { Text("سطر لكل بروكسي") }, minLines = 6,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(onClick = {
                    val found = ProxyImport.parse(pasteText, "Paste")
                    if (found.isEmpty()) status = "لم أجد صيغة بروكسي مفهومة"
                    else {
                        Store.mergeImportedProfiles(found)
                        status = "تم استيراد ${found.size} بروكسي"
                        pasteText = ""
                        pasteOpen = false
                    }
                }) { Text("استيراد") }
            },
            dismissButton = { TextButton(onClick = { pasteOpen = false }) { Text("إلغاء") } }
        )
    }
}
