package com.starsyria.lionproxi

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch

fun startVpn(ctx: Context) {
    val wg = ctx.applicationContext as? com.star.wgauto.WgApp
    if (wg != null) {
        runCatching { wg.engine.stop() }
        runCatching { wg.ovpn.stop() }
        runCatching { com.star.wgauto.XrayEngine.stop(ctx) }
    }
    ContextCompat.startForegroundService(ctx, Intent(ctx, LionVpnService::class.java).setAction(LionVpnService.ACTION_START))
}

fun stopVpn(ctx: Context) {
    ctx.startService(Intent(ctx, LionVpnService::class.java).setAction(LionVpnService.ACTION_STOP))
}

fun startRelay(ctx: Context) {
    ContextCompat.startForegroundService(ctx, Intent(ctx, RelayService::class.java).setAction(RelayService.ACTION_START))
}

fun stopRelay(ctx: Context) {
    ctx.startService(Intent(ctx, RelayService::class.java).setAction(RelayService.ACTION_STOP))
}

fun biometricAuthenticators(): Int =
    if (Build.VERSION.SDK_INT >= 30) {
        BiometricManager.Authenticators.BIOMETRIC_WEAK or BiometricManager.Authenticators.DEVICE_CREDENTIAL
    } else {
        BiometricManager.Authenticators.BIOMETRIC_WEAK
    }

fun canUseBiometric(ctx: Context): Boolean =
    BiometricManager.from(ctx).canAuthenticate(biometricAuthenticators()) == BiometricManager.BIOMETRIC_SUCCESS

class MainActivity : FragmentActivity() {
    private val notifPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }
    private var locked by mutableStateOf(false)
    private var leftAt = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        // Screen protection: blocks screenshots / screen recording and hides the app preview in Recents.
        lifecycleScope.launch {
            Store.settings.collect { s ->
                if (s.secureScreen) window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
                else window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
        }
        locked = Store.settings.value.appLock && canUseBiometric(this)
        setContent {
            LionTheme {
                if (locked) LockScreen { authenticate() } else AppRoot()
            }
        }
        if (locked) authenticate()
    }

    override fun onStop() {
        super.onStop()
        leftAt = SystemClock.elapsedRealtime()
    }

    override fun onStart() {
        super.onStart()
        if (Store.settings.value.appLock && !locked && leftAt != 0L &&
            SystemClock.elapsedRealtime() - leftAt > 20_000 && canUseBiometric(this)
        ) {
            locked = true
            authenticate()
        }
    }

    private fun authenticate() {
        val prompt = BiometricPrompt(
            this, ContextCompat.getMainExecutor(this),
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    locked = false
                }
            },
        )
        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle("Lion Proxi")
            .setSubtitle("أكّد هويتك لفتح التطبيق")
            .setAllowedAuthenticators(biometricAuthenticators())
        if (Build.VERSION.SDK_INT < 30) info.setNegativeButtonText("إلغاء")
        prompt.authenticate(info.build())
    }
}

@Composable
fun LockScreen(onUnlock: () -> Unit) {
    Column(
        Modifier.fillMaxSize().padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text("Lion Proxi", fontSize = 28.sp, color = MaterialTheme.colorScheme.primary)
        Text("التطبيق مقفل", Modifier.padding(vertical = 16.dp))
        Button(onClick = onUnlock) { Text("فتح") }
    }
}

@Composable
fun AppRoot() {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    val items = listOf(
        "الرئيسية" to Icons.Default.Home,
        "البروكسي" to Icons.Default.Person,
        "التطبيقات" to Icons.Default.List,
        "البث" to Icons.Default.Share,
        "الإعدادات" to Icons.Default.Settings,
    )
    Scaffold(
        bottomBar = {
            NavigationBar {
                items.forEachIndexed { i, (label, icon) ->
                    NavigationBarItem(
                        selected = tab == i,
                        onClick = { tab = i },
                        icon = { Icon(icon, contentDescription = label) },
                        label = { Text(label) },
                    )
                }
            }
        },
    ) { pad ->
        val m = Modifier.padding(pad)
        when (tab) {
            0 -> HomeScreen(m)
            1 -> ProfilesScreen(m)
            2 -> AppsScreen(m)
            3 -> HotspotScreen(m)
            else -> SettingsScreen(m)
        }
    }
}

@Composable
fun LionServiceTab() { LionTheme { AppRoot() } }
