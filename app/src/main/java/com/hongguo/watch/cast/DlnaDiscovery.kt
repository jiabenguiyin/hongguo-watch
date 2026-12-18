// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.cast

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import java.net.DatagramPacket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.Dns
import okhttp3.OkHttpClient

/** 只在用户点选「投屏」时创建。网络变更后旧会话不可迁移至其它 Wi-Fi 或移动网络。 */
internal class DlnaNetwork private constructor(
    private val manager: ConnectivityManager,
    private val network: Network,
    val local: Inet4Address,
    private val prefix: Int,
) {
    val transport = DlnaTransport(network.socketFactory)

    fun available(): Boolean = runCatching {
        network == manager.activeNetwork && manager.isWifi(network) &&
            manager.getLinkProperties(network)?.linkAddresses?.any { it.address == local } == true
    }.getOrDefault(false)

    fun mediaClient(base: OkHttpClient): OkHttpClient = base.newBuilder()
        .socketFactory(network.socketFactory)
        .dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = network.getAllByName(hostname).toList()
        })
        .build()

    /** M-SEARCH 的回应是单播，短时发送后监听自己的临时端口即可。 */
    suspend fun discover(): List<Renderer> = withContext(Dispatchers.IO) {
        val endpoints = linkedMapOf<Inet4Address, java.net.URI>()
        val group = InetSocketAddress(InetAddress.getByName("239.255.255.250"), 1900)
        MulticastSocket(null).use { sock ->
            network.bindSocket(sock)
            sock.bind(InetSocketAddress(local, 0))
            sock.networkInterface = NetworkInterface.getByInetAddress(local)
            sock.timeToLive = 1
            sock.soTimeout = 250
            val buffer = ByteArray(4096)
            val start = System.nanoTime()
            var sent = 0
            while (endpoints.size < 12) {
                currentCoroutineContext().ensureActive()
                val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
                if (elapsed >= 3200) break
                if (sent == 0 || (sent == 1 && elapsed >= 950)) {
                    for (type in DlnaProtocol.searches) {
                        val bytes = DlnaProtocol.search(type)
                        sock.send(DatagramPacket(bytes, bytes.size, group))
                    }
                    sent++
                }
                val packet = DatagramPacket(buffer, buffer.size)
                try {
                    sock.receive(packet)
                } catch (_: SocketTimeoutException) {
                    continue
                }
                val peer = packet.address as? Inet4Address ?: continue
                if (!DlnaProtocol.sameLan(local, peer, prefix) || peer in endpoints) continue
                val message = String(buffer, 0, packet.length, Charsets.ISO_8859_1)
                endpoints[peer] = DlnaProtocol.location(message, peer) ?: continue
            }
        }
        val permits = Semaphore(4)
        endpoints.map { (peer, url) ->
            async {
                permits.withPermit {
                    try {
                        transport.describe(url, peer)
                    } catch (_: Exception) {
                        currentCoroutineContext().ensureActive()
                        null
                    }
                }
            }
        }.awaitAll().filterNotNull().sortedBy { it.name }
    }

    companion object {
        private fun ConnectivityManager.isWifi(network: Network): Boolean {
            val caps = getNetworkCapabilities(network) ?: return false
            return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        }

        fun current(context: Context): DlnaNetwork? = runCatching {
            val cm = context.applicationContext.getSystemService(ConnectivityManager::class.java) ?: return null
            val network = cm.activeNetwork ?: return null
            if (!cm.isWifi(network)) return null
            val link = cm.getLinkProperties(network)?.linkAddresses?.firstOrNull {
                it.address is Inet4Address && (it.address.isSiteLocalAddress || it.address.isLinkLocalAddress) &&
                    it.prefixLength in 8..30
            } ?: return null
            DlnaNetwork(cm, network, link.address as Inet4Address, link.prefixLength)
        }.getOrNull()
    }
}
