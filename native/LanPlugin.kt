package com.esoccer.game

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import com.getcapacitor.*
import com.getcapacitor.annotation.CapacitorPlugin
import java.net.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.concurrent.thread

@CapacitorPlugin(name = "Lan")
class LanPlugin : Plugin() {
    private var socket: DatagramSocket? = null
    private var lock: WifiManager.MulticastLock? = null
    private val io = Executors.newSingleThreadExecutor()
    // Replies must go back to the port each peer actually sends from; the joiner's is random.
    private val ports = ConcurrentHashMap<String, Int>()

    @PluginMethod
    fun open(call: PluginCall) {
        socket?.close()
        ports.clear()
        try {
            val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            if (lock == null) lock = wifi.createMulticastLock("esoccer").apply { acquire() }
            val s = DatagramSocket(null).apply {
                reuseAddress = true
                broadcast = true
                bind(InetSocketAddress(call.getInt("port", 0)!!))
            }
            // Wi-Fi without internet is not Android's default route, so the joiner must pin its socket to it.
            if (call.getBoolean("wifi", false) == true) {
                val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                cm.allNetworks.firstOrNull {
                    cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
                }?.bindSocket(s)
            }
            socket = s
            thread {
                val buf = ByteArray(65507)
                while (!s.isClosed) {
                    try {
                        val p = DatagramPacket(buf, buf.size)
                        s.receive(p)
                        ports[p.address.hostAddress!!] = p.port
                        notifyListeners("msg", JSObject()
                            .put("data", String(p.data, 0, p.length))
                            .put("ip", p.address.hostAddress))
                    } catch (_: Exception) {}
                }
            }
            call.resolve()
        } catch (e: Exception) { call.reject(e.message) }
    }

    private fun local(): List<Pair<String, Inet4Address>> =
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback && !it.name.startsWith("rmnet") && !it.name.startsWith("ccmni") }
            .flatMap { n -> n.inetAddresses.toList().filterIsInstance<Inet4Address>().map { n.name to it } }
            .filter { it.second.isSiteLocalAddress }

    @PluginMethod
    fun ips(call: PluginCall) {
        call.resolve(JSObject().put("ips", local().joinToString(", ") { "${it.second.hostAddress} (${it.first})" }))
    }

    // Broadcast plus a sweep of each local /24, for phones that drop broadcasts.
    private fun everyone(): List<InetAddress> = listOf(InetAddress.getByName("255.255.255.255")) +
        local().flatMap { (_, a) ->
            val prefix = a.hostAddress!!.substringBeforeLast('.')
            (1..254).map { InetAddress.getByName("$prefix.$it") }
        }

    @PluginMethod
    fun send(call: PluginCall) {
        val bytes = call.getString("data", "")!!.toByteArray()
        val ip = call.getString("ip", "")!!
        val port = ports[ip] ?: call.getInt("port", 47777)!!
        io.execute {
            val targets = if (ip.isEmpty()) everyone() else listOf(InetAddress.getByName(ip))
            for (t in targets) try { socket?.send(DatagramPacket(bytes, bytes.size, t, port)) } catch (_: Exception) {}
        }
        call.resolve()
    }

    override fun handleOnDestroy() {
        socket?.close()
        lock?.release()
    }
}
