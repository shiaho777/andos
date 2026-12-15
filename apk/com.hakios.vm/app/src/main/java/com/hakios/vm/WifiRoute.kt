package com.hakios.vm

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.util.AtomicFile
import android.util.Log
import java.io.File
import java.io.IOException

internal class WifiRoute(private val context: Context, directory: File) : AutoCloseable {
    private val resolver = AtomicFile(File(directory, "resolv.conf"))
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private var network: Network? = null
    private var capabilities: NetworkCapabilities? = null
    private var published: String? = null
    private var closed = false
    private var scanout: SharedScanout? = null
    private val wifiManager = context.getSystemService(WifiManager::class.java)
    private var power = WifiManager.WIFI_STATE_UNKNOWN

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = synchronized(this@WifiRoute) {
            if (!closed) {
                power = wifiManager?.wifiState ?: WifiManager.WIFI_STATE_UNKNOWN
                publishWifi()
            }
        }
    }

    @Synchronized
    fun attach(frame: SharedScanout?) {
        if (closed) return
        scanout = frame
        publishWifi()
    }

    private fun publishWifi() {
        val caps = capabilities
        val route = when {
            connectivity == null -> 0
            network == null -> 1
            caps == null -> 0
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> 5
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> 2
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> 3
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> 4
            else -> 6
        }
        scanout?.publishWifi(power or (route shl 4))
    }

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = synchronized(this@WifiRoute) {
            if (closed || this@WifiRoute.network == network) return@synchronized
            this@WifiRoute.network = network
            capabilities = null
            refresh()
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) = synchronized(this@WifiRoute) {
            if (closed || this@WifiRoute.network != network) return@synchronized
            capabilities = networkCapabilities
            refresh()
        }

        override fun onLost(network: Network) = synchronized(this@WifiRoute) {
            if (closed || this@WifiRoute.network != network) return@synchronized
            this@WifiRoute.network = null
            capabilities = null
            refresh()
        }
    }

    init {
        context.registerReceiver(receiver, IntentFilter(WifiManager.WIFI_STATE_CHANGED_ACTION))
        try {
            synchronized(this) {
                connectivity?.registerDefaultNetworkCallback(callback)
                try {
                    network = connectivity?.activeNetwork
                    capabilities = network?.let { connectivity?.getNetworkCapabilities(it) }
                    power = wifiManager?.wifiState ?: WifiManager.WIFI_STATE_UNKNOWN
                    publish()
                } catch (error: Exception) {
                    closed = true
                    connectivity?.unregisterNetworkCallback(callback)
                    throw error
                }
            }
        } catch (error: Exception) {
            context.unregisterReceiver(receiver)
            throw error
        }
    }

    @Synchronized
    fun activeNetwork() = network

    private fun refresh() {
        publishWifi()
        try {
            publish()
        } catch (error: IOException) {
            Log.w("HakiOS", "Could not update the Android network route", error)
        }
    }

    private fun publish() {
        val wifi = capabilities?.let {
            it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                it.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        } == true
        val handle = if (wifi) network?.networkHandle ?: 0L else 0L
        val configuration = buildString {
            appendLine("# hakios-network ${java.lang.Long.toUnsignedString(handle)}")
            appendLine("nameserver 127.0.0.1")
        }
        if (configuration == published) return
        val stream = resolver.startWrite()
        try {
            stream.write(configuration.toByteArray(Charsets.US_ASCII))
            resolver.finishWrite(stream)
        } catch (error: IOException) {
            resolver.failWrite(stream)
            throw error
        }
        published = configuration
    }

    override fun close() {
        synchronized(this) {
            if (closed) return
            closed = true
            scanout = null
        }
        context.unregisterReceiver(receiver)
        connectivity?.unregisterNetworkCallback(callback)
    }
}
