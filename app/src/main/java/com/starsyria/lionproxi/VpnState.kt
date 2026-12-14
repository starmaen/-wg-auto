package com.starsyria.lionproxi

import kotlinx.coroutines.flow.MutableStateFlow

enum class ConnState { DISCONNECTED, CONNECTING, CONNECTED, RECONNECTING, ERROR }

object VpnState {
    val state = MutableStateFlow(ConnState.DISCONNECTED)
    val message = MutableStateFlow<String?>(null)
    val currentProfile = MutableStateFlow<String?>(null)
    val latency = MutableStateFlow<Map<String, Long>>(emptyMap()) // profile id -> ms, -1 = failed
    val rxBytes = MutableStateFlow(0L)
    val txBytes = MutableStateFlow(0L)
    val rxSpeed = MutableStateFlow(0L)
    val txSpeed = MutableStateFlow(0L)

    val relayRunning = MutableStateFlow(false)
    val relayMessage = MutableStateFlow<String?>(null)

    fun isActiveTunnel(): Boolean = state.value != ConnState.DISCONNECTED

    fun set(s: ConnState, msg: String? = null) {
        state.value = s
        message.value = msg
        if (s != ConnState.CONNECTED) {
            rxSpeed.value = 0; txSpeed.value = 0
            if (s == ConnState.CONNECTING) { rxBytes.value = 0; txBytes.value = 0 }
        }
    }
}
