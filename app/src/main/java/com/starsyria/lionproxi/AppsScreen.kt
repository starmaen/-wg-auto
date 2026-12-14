package com.starsyria.lionproxi

import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private data class AppItem(val pkg: String, val label: String)

@Composable
fun AppsScreen(modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    val s by Store.settings.collectAsState()
    var query by remember { mutableStateOf("") }

    val apps by produceState(initialValue = emptyList<AppItem>()) {
        value = withContext(Dispatchers.IO) {
            val pm = ctx.packageManager
            pm.getInstalledApplications(0)
                .filter { it.packageName != ctx.packageName && pm.getLaunchIntentForPackage(it.packageName) != null }
                .map { AppItem(it.packageName, pm.getApplicationLabel(it).toString()) }
                .sortedBy { it.label.lowercase() }
        }
    }

    val modes = listOf(
        SplitMode.ALL to "كل التطبيقات عبر البروكسي",
        SplitMode.ONLY to "التطبيقات المحددة فقط عبر البروكسي",
        SplitMode.EXCEPT to "كل التطبيقات عدا المحددة (تتجاوز البروكسي)",
    )

    Column(modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        Text("تقسيم الحركة", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(top = 16.dp))
        modes.forEach { (m, label) ->
            Row(Modifier.fillMaxWidth().clickable { Store.update { it.copy(splitMode = m) } }, verticalAlignment = Alignment.CenterVertically) {
                RadioButton(selected = s.splitMode == m, onClick = { Store.update { it.copy(splitMode = m) } })
                Text(label)
            }
        }
        Text("التغييرات تُطبَّق عند الاتصال التالي.", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)

        if (s.splitMode != SplitMode.ALL) {
            OutlinedTextField(
                query, { query = it }, singleLine = true, label = { Text("بحث عن تطبيق") },
                modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
            )
            val shown = apps.filter { query.isBlank() || it.label.contains(query, true) || it.pkg.contains(query, true) }
            Text("المحدد: ${s.splitApps.size}", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                items(shown, key = { it.pkg }) { a ->
                    val checked = a.pkg in s.splitApps
                    val toggle = {
                        Store.update { cur ->
                            cur.copy(splitApps = if (checked) cur.splitApps - a.pkg else cur.splitApps + a.pkg)
                        }
                    }
                    val icon = remember(a.pkg) {
                        runCatching { ctx.packageManager.getApplicationIcon(a.pkg).toBitmap(72, 72).asImageBitmap() }.getOrNull()
                    }
                    Row(Modifier.fillMaxWidth().clickable { toggle() }.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = checked, onCheckedChange = { toggle() })
                        if (icon != null) Image(bitmap = icon, contentDescription = null, modifier = Modifier.size(36.dp))
                        Column(Modifier.padding(start = 12.dp)) {
                            Text(a.label, fontSize = 15.sp)
                            Text(a.pkg, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }
    }
}
