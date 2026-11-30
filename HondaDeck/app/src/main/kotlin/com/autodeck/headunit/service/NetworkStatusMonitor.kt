package com.autodeck.headunit.service

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Acompanha a internet do tablet (normalmente o roteador do celular).
 *
 * Diferencia "Wi-Fi ligado mas sem internet" (celular com o roteador ligado e os dados
 * móveis desligados) de "online de verdade" (rede validada pelo Android).
 */
class NetworkStatusMonitor(context: Context) {

    data class Status(
        /** Há alguma rede ativa (Wi-Fi do celular, por exemplo). */
        val connected: Boolean = false,
        val wifi: Boolean = false,
        /** O Android confirmou que essa rede chega na internet. */
        val internet: Boolean = false
    ) {
        /** "ONLINE", "NO_INTERNET" (rede sem dados) ou "OFFLINE". */
        val label: String
            get() = when {
                internet -> "ONLINE"
                connected -> "NO_INTERNET"
                else -> "OFFLINE"
            }
    }

    private val cm = context.applicationContext
        .getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

    private val _state = MutableStateFlow(read())
    val state: StateFlow<Status> = _state

    private var registered = false

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = refresh()
        override fun onLost(network: Network) = refresh()
        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) = refresh()
    }

    fun start() {
        if (!registered) {
            registered = runCatching { cm?.registerDefaultNetworkCallback(callback) }.isSuccess
        }
        refresh()
    }

    fun refresh() {
        val now = read()
        if (now != _state.value) _state.value = now
    }

    private fun read(): Status {
        val manager = cm ?: return Status()
        return runCatching {
            val active = manager.activeNetwork ?: return@runCatching Status()
            val caps = manager.getNetworkCapabilities(active) ?: return@runCatching Status()
            Status(
                connected = true,
                wifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI),
                internet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            )
        }.getOrDefault(Status())
    }
}
