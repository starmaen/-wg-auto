package com.starsyria.lionproxi

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun WebshareCard() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var key by remember { mutableStateOf(Store.webshareApiKey()) }
    var auto by remember { mutableStateOf(Store.webshareAutoSync()) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    var lastSync by remember { mutableLongStateOf(Store.webshareLastSync()) }

    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
        Column(
            Modifier.fillMaxWidth().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text("Webshare · جلب البروكسيات", fontWeight = FontWeight.Bold, fontSize = 17.sp)
            Text(
                "مفتاح API خاص بحسابك؛ يُحفظ في التخزين الآمن للتطبيق. لا تشاركه ولا تضعه داخل APK.",
                fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            OutlinedTextField(
                value = key, onValueChange = { key = it },
                label = { Text("Webshare API key") }, singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth()
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(checked = auto, onCheckedChange = { enabled ->
                    if (enabled && key.isBlank()) {
                        status = "أدخل مفتاح API واحفظه أولًا"
                    } else {
                        auto = enabled
                        Store.setWebshareApiKey(key)
                        Store.setWebshareAutoSync(enabled)
                        WebshareSyncWorker.configure(ctx, enabled)
                        if (enabled) WebshareSyncWorker.syncNow(ctx)
                    }
                })
                Column(Modifier.padding(start = 8.dp)) {
                    Text(if (auto) "التحديث التلقائي مفعّل" else "التحديث التلقائي متوقف")
                    Text("كل 12 ساعة عند توفر الإنترنت؛ قد يؤجله Android",
                        fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {
                    Store.setWebshareApiKey(key)
                    if (key.isBlank()) {
                        auto = false
                        Store.setWebshareAutoSync(false)
                        WebshareSyncWorker.configure(ctx, false)
                        status = "حُذف المفتاح وأُوقف التحديث التلقائي"
                    } else status = "تم حفظ المفتاح على الجهاز"
                }) { Text(if (key.isBlank()) "حذف المفتاح" else "حفظ المفتاح") }

                Button(enabled = !busy, onClick = {
                    if (key.isBlank()) {
                        status = "أدخل مفتاح API أولًا"
                    } else {
                        Store.setWebshareApiKey(key)
                        busy = true
                        status = "جارٍ جلب القائمة…"
                        scope.launch {
                            try {
                                val found = withContext(Dispatchers.IO) {
                                    WebshareApi.fetchDirect(key.trim())
                                }
                                Store.mergeWebshareProfiles(found)
                                lastSync = System.currentTimeMillis()
                                Store.setWebshareLastSync(lastSync)
                                status = "تم تحديث ${found.size} بروكسي"
                            } catch (e: Exception) {
                                status = e.message ?: "تعذّر جلب القائمة"
                            } finally {
                                busy = false
                            }
                        }
                    }
                }) { Text(if (busy) "جارٍ الجلب…" else "جلب الآن") }
            }
            if (lastSync > 0L) {
                val date = java.text.SimpleDateFormat(
                    "yyyy-MM-dd HH:mm", java.util.Locale.getDefault()
                ).format(java.util.Date(lastSync))
                Text("آخر تحديث: $date", fontSize = 11.sp)
            }
            if (status.isNotBlank()) Text(status, fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
        }
    }
}
