package com.example.nova

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities

object RestrictedMobileDetector {
    fun detect(connectivityManager: ConnectivityManager, network: Network?): Boolean? =
        detect(connectivityManager, network, requireCellular = true)

    fun detect(connectivityManager: ConnectivityManager, network: Network?, requireCellular: Boolean): Boolean? {
        if (network == null) return null
        val caps = connectivityManager.getNetworkCapabilities(network) ?: return null
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL) ||
            (requireCellular && !caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR))) return null
        return WhitelistDetector().detect(network).restricted
    }

    fun buildNetworkId(network: Network?): String? = network?.toString()
}
