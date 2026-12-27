package dev.flowroute.app.core

import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URI
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal object ChannelProbe {
    private val endpoints = listOf(
        "https://cp.cloudflare.com/generate_204",
        "https://www.gstatic.com/generate_204",
        "https://www.msftconnecttest.com/connecttest.txt",
    )

    suspend fun measure(proxy: Proxy): Int = firstSuccess { url ->
        val start = System.nanoTime()
        val connection = URI(url).toURL().openConnection(proxy) as HttpURLConnection
        try {
            connection.useCaches = false
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 2500
            connection.readTimeout = 2500
            if (connection.responseCode !in 200..299) -1
            else ((System.nanoTime() - start) / 1_000_000).toInt()
        } finally { connection.disconnect() }
    }

    internal suspend fun firstSuccess(probe: (String) -> Int): Int {
        for (endpoint in endpoints) {
            currentCoroutineContext().ensureActive()
            val latency = try { probe(endpoint) } catch (_: java.io.IOException) { -1 }
            if (latency >= 0) return latency
        }
        return -1
    }
}
