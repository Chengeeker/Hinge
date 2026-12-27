package com.hinge.office

import android.content.Context
import android.net.ConnectivityManager
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString

/** A single WSS attempt. Forward only the opaque inner TLS byte stream. */
internal class DesktopRelayListener(private val pipe: Socket) : WebSocketListener() {
    val status = CompletableFuture<Int>()
    private var received = 0L
    private var acknowledged = 0L

    private fun stop(socket: WebSocket, code: Int = 0) {
        if (!status.complete(code) && status.getNow(0) == 101) runCatching { pipe.close() }
        socket.cancel()
    }

    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
        stop(webSocket, response?.code?.takeIf { it in setOf(401, 409, 503) } ?: 0)
    }

    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) = stop(webSocket)
    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = stop(webSocket)

    override fun onMessage(webSocket: WebSocket, text: String) {
        if (text != "ready" || !status.complete(101)) stop(webSocket)
    }

    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
        if (status.getNow(0) != 101 || bytes.size !in 1..65536) return stop(webSocket)
        try {
            // Acknowledge only after writing to the bounded loopback socket.
            bytes.write(pipe.getOutputStream())
            received += bytes.size
            if (received - acknowledged >= 131072) {
                if (!webSocket.send("ack:$received")) return stop(webSocket)
                acknowledged = received
            }
        } catch (_: IOException) {
            stop(webSocket)
        }
    }
}

/** Android TLS providers need an actual connected file descriptor. The listener exists only
 * until our own socket has connected. Nothing on this loopback link is plaintext. */
internal fun desktopRelayPipe(client: Socket): Socket {
    val local = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
    return ServerSocket(0, 1, local).use { listener ->
        listener.soTimeout = 2000
        client.bind(InetSocketAddress(local, 0))
        client.connect(InetSocketAddress(local, listener.localPort), 2000)
        val pipe = listener.accept()
        try {
            check(pipe.inetAddress == local && pipe.port == client.localPort)
            pipe.tcpNoDelay = true
            pipe
        } catch (failure: Exception) {
            pipe.close()
            throw failure
        }
    }
}

internal class DesktopRelaySocket : Closeable {
    private val closed = AtomicBoolean(false)
    @Volatile private var pipe: Socket? = null
    @Volatile private var upstream: WebSocket? = null
    @Volatile private var connecting: CompletableFuture<Int>? = null

    fun connect(context: Context, peer: String, client: Socket) {
        val config = DesktopRelayStore.read(context, peer)
        val network = context.getSystemService(ConnectivityManager::class.java)?.activeNetwork
            ?: throw IOException("请检查手机联网状态")
        // The foreground service may have bound the process to an isolated local Wi-Fi.
        val factory = http.newBuilder().socketFactory(network.socketFactory)
            .dns(object : Dns {
                override fun lookup(hostname: String) = network.getAllByName(hostname).toList()
            }).build()
        val request = if (config.unified) {
            val (endpoint, token, localRelayId) = DesktopRelayStore.readUnifiedCredentials(context)
                ?: throw IOException("请先在设置 → Cloud Relay 完成设备注册")
            val scheme = if (endpoint.startsWith("https://", ignoreCase = true)) "wss://" else "ws://"
            val authority = endpoint.substringAfter("://")
            val encodedTarget = java.net.URLEncoder.encode(config.key, "UTF-8")
            Request.Builder().url("$scheme$authority/v1/desktop/phone?target=$encodedTarget")
                .header("Authorization", "Bearer $token")
                .header("X-Hinge-Relay-Device", localRelayId)
                .build()
        } else {
            Request.Builder().url("wss://${config.host}/v1/phone")
                .header("Authorization", "Bearer ${config.key}").build()
        }
        val link = desktopRelayPipe(client)
        pipe = link
        try {
            for (attempt in 0..1) {
                check(!closed.get())
                val listener = DesktopRelayListener(link)
                connecting = listener.status
                val ws = factory.newWebSocket(request, listener)
                upstream = ws
                check(!closed.get())
                val status = try {
                    listener.status.get(12, TimeUnit.SECONDS)
                } catch (_: TimeoutException) {
                    throw IOException("公网连接超时，请检查手机网络和电脑端中继")
                }
                if (status == 101) {
                    Thread({ pump(link, ws) }, "HingeDesktopRelay").start()
                    return
                }
                if (attempt == 0 && (status == 409 || status == 503)) {
                    Thread.sleep(1200)
                    continue
                }
                throw IOException(when (status) {
                    401 -> "公网配置已失效，请在局域网重新打开电脑桌面"
                    409 -> "电脑桌面正被占用，请稍后再试"
                    503 -> "电脑未连接中继，请确认已开机并开启公网远控"
                    else -> "无法连接公网中继，请检查手机网络和电脑端部署"
                })
            }
        } catch (failure: Exception) {
            close()
            throw failure
        }
    }

    private fun pump(link: Socket, ws: WebSocket) {
        try {
            val input = link.getInputStream()
            val buffer = ByteArray(16 * 1024)
            while (!closed.get()) {
                val size = input.read(buffer)
                if (size <= 0 || ws.queueSize() > 256 * 1024 || !ws.send(buffer.toByteString(0, size))) break
            }
        } catch (_: IOException) {
            // Closing either side interrupts the desktop TLS read and stops the session.
        } finally { close() }
    }

    override fun close() {
        closed.set(true)
        connecting?.complete(0)
        upstream?.cancel()
        runCatching { pipe?.close() }
    }

    companion object {
        private val http by lazy {
            OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
                .retryOnConnectionFailure(false).connectTimeout(8, TimeUnit.SECONDS)
                .pingInterval(15, TimeUnit.SECONDS).build()
        }
    }
}
