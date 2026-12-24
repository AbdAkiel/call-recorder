package com.callrecorder.app.adb

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Finds this phone's own wireless-debugging services over mDNS.
 *
 * Android advertises two services while wireless debugging is on:
 * - `_adb-tls-pairing._tcp` — only while the user has the "Pair device
 *   with pairing code" dialog open; holds the pairing port.
 * - `_adb-tls-connect._tcp` — while wireless debugging is enabled; the
 *   port changes every time it is toggled, which is exactly why mDNS
 *   discovery exists instead of a fixed port.
 *
 * The resolved host is the phone's own Wi-Fi address. The caller tries
 * that first and falls back to 127.0.0.1, because adbd also listens on
 * loopback for the local connection.
 */
object AdbDiscovery {

    data class Endpoint(val host: String, val port: Int)

    private const val PAIRING_TYPE = "_adb-tls-pairing._tcp."

    /** The pairing endpoint, or null if the pairing dialog is not open. */
    fun findPairing(context: Context, timeoutMs: Long = 10_000): Endpoint? =
        find(context, PAIRING_TYPE, timeoutMs)

    private fun find(context: Context, type: String, timeoutMs: Long): Endpoint? {
        val nsd = context.getSystemService(Context.NSD_SERVICE) as? NsdManager
            ?: return null
        val result = arrayOfNulls<Endpoint>(1)
        val latch = CountDownLatch(1)
        val resolveListener = object : NsdManager.ResolveListener {
            override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                latch.countDown()
            }

            override fun onServiceResolved(info: NsdServiceInfo) {
                val host = info.host?.hostAddress
                if (host != null && info.port > 0) result[0] = Endpoint(host, info.port)
                latch.countDown()
            }
        }
        val discoveryListener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onServiceFound(info: NsdServiceInfo) {
                try {
                    nsd.resolveService(info, resolveListener)
                } catch (_: Exception) {
                    latch.countDown()
                }
            }

            override fun onServiceLost(info: NsdServiceInfo) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                latch.countDown()
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
        }
        try {
            nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, discoveryListener)
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
        } finally {
            try {
                nsd.stopServiceDiscovery(discoveryListener)
            } catch (_: Exception) {
            }
        }
        return result[0]
    }
}
