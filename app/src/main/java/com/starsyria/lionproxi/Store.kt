package com.starsyria.lionproxi

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray

/** Profiles (with passwords) are kept in EncryptedSharedPreferences (Android Keystore). */
object Store {
    private lateinit var prefs: SharedPreferences

    val profiles = MutableStateFlow<List<ProxyProfile>>(emptyList())
    val activeId = MutableStateFlow<String?>(null)
    val settings = MutableStateFlow(AppSettings())

    fun init(ctx: Context) {
        val app = ctx.applicationContext
        prefs = try {
            val key = MasterKey.Builder(app).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
            EncryptedSharedPreferences.create(
                app, "lion_secure", key,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
            )
        } catch (e: Exception) {
            app.getSharedPreferences("lion_plain", Context.MODE_PRIVATE)
        }
        load()
    }

    fun activeProfile(): ProxyProfile? = profiles.value.firstOrNull { it.id == activeId.value }

    private fun load() {
        val list = try {
            val arr = JSONArray(prefs.getString("profiles", "[]"))
            (0 until arr.length()).map { ProxyProfile.fromJson(arr.getJSONObject(it)) }
        } catch (e: Exception) {
            emptyList()
        }
        profiles.value = list
        activeId.value = prefs.getString("active", null)?.takeIf { id -> list.any { it.id == id } } ?: list.firstOrNull()?.id
        val d = AppSettings()
        settings.value = AppSettings(
            splitMode = runCatching { SplitMode.valueOf(prefs.getString("splitMode", "ALL")!!) }.getOrDefault(d.splitMode),
            splitApps = prefs.getStringSet("splitApps", emptySet())?.toSet() ?: emptySet(),
            dnsMode = runCatching { DnsMode.valueOf(prefs.getString("dnsMode", "PROXY")!!) }.getOrDefault(d.dnsMode),
            customDns = prefs.getString("customDns", d.customDns) ?: d.customDns,
            mtu = prefs.getInt("mtu", d.mtu),
            ipv6 = prefs.getBoolean("ipv6", d.ipv6),
            udpRelay = prefs.getBoolean("udpRelay", d.udpRelay),
            relayPort = prefs.getInt("relayPort", d.relayPort),
            killSwitch = prefs.getBoolean("killSwitch", d.killSwitch),
            autoReconnect = prefs.getBoolean("autoReconnect", d.autoReconnect),
            failover = prefs.getBoolean("failover", d.failover),
            appLock = prefs.getBoolean("appLock", d.appLock),
            secureScreen = prefs.getBoolean("secureScreen", d.secureScreen),
            advanced = prefs.getBoolean("advanced", d.advanced),
            advTransparent = prefs.getBoolean("advTransparent", d.advTransparent),
            advGuard = prefs.getBoolean("advGuard", d.advGuard),
            advIpv6Off = prefs.getBoolean("advIpv6Off", d.advIpv6Off),
        )
    }

    fun saveProfile(p: ProxyProfile) {
        val cur = profiles.value
        val next = if (cur.any { it.id == p.id }) cur.map { if (it.id == p.id) p else it } else cur + p
        persistProfiles(next)
        if (activeId.value == null) setActive(p.id)
    }

    fun deleteProfile(id: String) {
        persistProfiles(profiles.value.filterNot { it.id == id })
        if (activeId.value == id) setActive(profiles.value.firstOrNull()?.id)
    }

    fun setActive(id: String?) {
        activeId.value = id
        prefs.edit().putString("active", id).apply()
    }

    private fun persistProfiles(list: List<ProxyProfile>) {
        profiles.value = list
        val arr = JSONArray()
        list.forEach { arr.put(it.toJson()) }
        prefs.edit().putString("profiles", arr.toString()).apply()
    }

    fun update(change: (AppSettings) -> AppSettings) {
        val s = change(settings.value)
        settings.value = s
        prefs.edit()
            .putString("splitMode", s.splitMode.name)
            .putStringSet("splitApps", s.splitApps)
            .putString("dnsMode", s.dnsMode.name)
            .putString("customDns", s.customDns)
            .putInt("mtu", s.mtu)
            .putBoolean("ipv6", s.ipv6)
            .putBoolean("udpRelay", s.udpRelay)
            .putInt("relayPort", s.relayPort)
            .putBoolean("killSwitch", s.killSwitch)
            .putBoolean("autoReconnect", s.autoReconnect)
            .putBoolean("failover", s.failover)
            .putBoolean("appLock", s.appLock)
            .putBoolean("secureScreen", s.secureScreen)
            .putBoolean("advanced", s.advanced)
            .putBoolean("advTransparent", s.advTransparent)
            .putBoolean("advGuard", s.advGuard)
            .putBoolean("advIpv6Off", s.advIpv6Off)
            .apply()
    }
}
