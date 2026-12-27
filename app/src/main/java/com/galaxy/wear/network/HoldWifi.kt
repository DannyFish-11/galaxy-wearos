package com.galaxy.wear.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalContext

/**
 * 这一页开着的时候让手表的 Wi-Fi 醒着，本 App 走它。
 *
 * 手表连着手机时系统走蓝牙、把 Wi-Fi 关了省电 —— 找同一个 Wi-Fi 里的电脑就永远找不到。
 * 不要求这个 Wi-Fi 能上外网：连的是家里的电脑。离开这一页就还回去。
 */
@Composable
fun HoldWifi() {
    val context = LocalContext.current.applicationContext
    DisposableEffect(Unit) {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                cm.bindProcessToNetwork(network)
            }

            override fun onLost(network: Network) {
                cm.bindProcessToNetwork(null)
            }
        }
        val asked = runCatching {
            val wifi = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build()
            cm.requestNetwork(wifi, callback)
        }.onFailure { Log.w("HoldWifi", "叫不醒 Wi-Fi: ${it.message}") }.isSuccess
        onDispose {
            if (asked) runCatching { cm.unregisterNetworkCallback(callback) }
            cm.bindProcessToNetwork(null)
        }
    }
}
