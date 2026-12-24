package com.callrecorder.app.adb

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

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
 *
 * Why discovery can fail even when the user did everything right: the
 * pairing service is advertised ONLY while the pairing sheet is in the
 * foreground. The moment the user leaves Settings to type the code in
 * this app, the sheet closes and the advertisement stops — so a search
 * that starts after that finds nothing. That is why the pairing dialog
 * also offers a manual IP:port entry (the pairing sheet shows the IP
 * address and port next to the code): manual entry pairs directly
 * without mDNS at all. Discovery stays the first attempt, with
 * several rounds, because it works when the sheet is still open.
 *
 * Two defects of the first version are fixed here:
 * - NsdManager allows only one resolve at a time. A second
 *   onServiceFound (mDNS re-announcement) while a resolve was in
 *   flight threw, and the catch counted the latch down — aborting
 *   the whole search with "not found" even though the first resolve
 *   might still have succeeded. Duplicate announcements are now
 *   ignored while a resolve is running.
 * - A failed resolve used to end the search at once. It now only
 *   frees the resolve slot; the search keeps waiting for the next
 *   announcement until the round times out.
 */
object AdbDiscovery {

    data class Endpoint(val host: String, val port: Int)

    /** What a discovery attempt saw — written to the Diagnostics log. */
    data class Report(
        val rounds: Int,
        val servicesFound: Int,
        val resolveFailures: Int,
        val discoveryErrors: List<Int>,
        val elapsedMs: Long
    )

    private const val PAIRING_TYPE = "_adb-tls-pairing._tcp."

    /**
     * The pairing endpoint, or null if the pairing dialog is not open.
     * Tries up to [maxRounds] discovery rounds (Shizuku does the same:
     * up to 5 retries with backoff), [timeoutMs] total.
     */
    fun findPairing(
        context: Context,
        timeoutMs: Long = 15_000,
        maxRounds: Int = 3
    ): Pair<Endpoint?, Report> {
        val started = System.currentTimeMillis()
        var found = 0
        var failures = 0
        val errors = mutableListOf<Int>()
        val perRound = (timeoutMs / maxRounds).coerceAtLeast(1_000)
        for (round in 1..maxRounds) {
            val result = findOnce(context, PAIRING_TYPE, perRound)
            found += result.servicesFound
            failures += result.resolveFailures
            errors += result.discoveryErrors
            val endpoint = result.endpoint
            if (endpoint != null) {
                return endpoint to Report(
                    round, found, failures, errors,
                    System.currentTimeMillis() - started
                )
            }
            if (round < maxRounds) Thread.sleep(500)
        }
        return null to Report(
            maxRounds, found, failures, errors,
            System.currentTimeMillis() - started
        )
    }

    private data class RoundResult(
        val endpoint: Endpoint?,
        val servicesFound: Int,
        val resolveFailures: Int,
        val discoveryErrors: List<Int>
    )

    private fun findOnce(context: Context, type: String, timeoutMs: Long): RoundResult {
        val nsd = context.getSystemService(Context.NSD_SERVICE) as? NsdManager
            ?: return RoundResult(null, 0, 0, listOf(-1))
        val result = arrayOfNulls<Endpoint>(1)
        val latch = CountDownLatch(1)
        val resolving = AtomicBoolean(false)
        val foundCount = AtomicInteger(0)
        val failureCount = AtomicInteger(0)
        val errors = mutableListOf<Int>()
        val resolveListener = object : NsdManager.ResolveListener {
            override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                failureCount.incrementAndGet()
                // The service may re-announce a moment later; free the
                // resolve slot and keep waiting until the round ends.
                resolving.set(false)
            }

            override fun onServiceResolved(info: NsdServiceInfo) {
                val host = info.host?.hostAddress
                if (host != null && info.port > 0) {
                    result[0] = Endpoint(host, info.port)
                    latch.countDown()
                } else {
                    resolving.set(false)
                }
            }
        }
        val discoveryListener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onServiceFound(info: NsdServiceInfo) {
                foundCount.incrementAndGet()
                // Only one resolve at a time; ignore duplicate
                // announcements while one is running instead of
                // throwing and aborting the search.
                if (resolving.compareAndSet(false, true)) {
                    try {
                        nsd.resolveService(info, resolveListener)
                    } catch (_: Exception) {
                        failureCount.incrementAndGet()
                        resolving.set(false)
                    }
                }
            }

            override fun onServiceLost(info: NsdServiceInfo) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                errors.add(errorCode)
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
        return RoundResult(result[0], foundCount.get(), failureCount.get(), errors)
    }
}
