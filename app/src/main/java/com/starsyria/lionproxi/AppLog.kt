package com.starsyria.lionproxi

import kotlinx.coroutines.flow.MutableStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** In-memory connection log (last 200 lines) shown in Settings. Never contains passwords. */
object AppLog {
    val lines = MutableStateFlow<List<String>>(emptyList())
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    @Synchronized
    fun add(msg: String) {
        lines.value = (lines.value + "${fmt.format(Date())}  $msg").takeLast(200)
    }

    fun clear() {
        lines.value = emptyList()
    }
}
