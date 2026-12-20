package com.hinge.office

import android.content.Context
import android.content.pm.PackageManager
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import moe.shizuku.server.IShizukuService
import rikka.shizuku.Shizuku

// The legacy invitation needs the device address. A group interface such as
// p2p-p2p0-1 can have a different MAC. Never substitute wlan0, a VPN or a peer.
internal fun directDeviceAvailable(iface: String?) =
    iface != null && iface.matches(Regex("p2p0|p2p-(p2p0|wlan0)-[0-9]+"))

internal fun directAddressFromLink(line: String): String? {
    if (line.length > 2048 || line.trim().any { it == '\r' || it == '\n' }) return null
    val fields = Regex("""\d+:\s+p2p0:\s+.*?\blink/ether\s+(\S+)(?:[ \t]+.*)?""")
        .matchEntire(line.trim()) ?: return null
    return directOwnerMac(fields.groupValues[1])
}

// Stellar 1.1 supplies the MIT Shizuku client protocol. The only command is a
// fixed, read-only query with no file, device label or other external input.
internal object DirectAddressAccess {
    private val codes = AtomicInteger(14000)

    fun manager(context: Context): String? {
        fun installed(pkg: String) = try {
            context.packageManager.getApplicationInfo(pkg, 0).enabled
        } catch (_: PackageManager.NameNotFoundException) { false }
        return when {
            installed("roro.stellar.manager") -> "Stellar"
            installed("moe.shizuku.privileged.api") -> "Shizuku"
            else -> null
        }
    }

    private suspend fun connected(): IShizukuService? {
        val attached = CompletableDeferred<Unit>()
        val listener = Shizuku.OnBinderReceivedListener { attached.complete(Unit) }
        Shizuku.addBinderReceivedListenerSticky(listener)
        try {
            withTimeoutOrNull(1500L) { attached.await() } ?: return null
            return Shizuku.getBinder()?.takeIf { it.pingBinder() }?.let { IShizukuService.Stub.asInterface(it) }
        } finally {
            Shizuku.removeBinderReceivedListener(listener)
        }
    }

    // Only called from an explicit tap, never from discovery or automatic reads.
    // Ask the service directly about current permission: the client caches grants.
    suspend fun authorize(manager: String): String? = withContext(Dispatchers.IO) {
        val offline = if (manager == "Stellar") "请先启动 Stellar，并确认已开启 Shizuku 兼容层。"
            else "请先启动 Shizuku 服务。"
        try {
            val service = connected() ?: return@withContext offline
            if (service.checkSelfPermission()) return@withContext null
            val code = codes.incrementAndGet()
            val result = CompletableDeferred<Boolean>()
            val listener = Shizuku.OnRequestPermissionResultListener { request, grant ->
                if (request == code) result.complete(grant == PackageManager.PERMISSION_GRANTED)
            }
            Shizuku.addRequestPermissionResultListener(listener)
            try {
                ensureActive()
                Shizuku.requestPermission(code)
                when (withTimeoutOrNull(45_000L) { result.await() }) {
                    true -> null
                    false -> "未获得授权。可在 $manager 中管理 Hinge 的权限。"
                    null -> "授权已超时，请重试。"
                }
            } finally {
                Shizuku.removeRequestPermissionResultListener(listener)
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { offline }
    }

    suspend fun read(): String? = withContext(Dispatchers.IO) {
        try {
            val service = connected() ?: return@withContext null
            if (!service.checkSelfPermission()) return@withContext null
            ensureActive()
            val process = service.newProcess(
                arrayOf("/system/bin/ip", "-o", "link", "show", "dev", "p2p0"), null, null
            ) ?: return@withContext null
            try {
                if (!process.waitForTimeout(2L, "SECONDS") || process.exitValue() != 0) return@withContext null
                val pipe = process.inputStream ?: return@withContext null
                pipe.use {
                    val poll = StructPollfd().apply {
                        fd = it.fileDescriptor
                        events = OsConstants.POLLIN.toShort()
                    }
                    if (Os.poll(arrayOf(poll), 1000) <= 0) return@withContext null
                    ensureActive()
                    val buffer = ByteArray(2049)
                    val size = Os.read(it.fileDescriptor, buffer, 0, buffer.size)
                    if (size !in 1..2048) null else directAddressFromLink(String(buffer, 0, size, Charsets.US_ASCII))
                }
            } finally {
                runCatching { process.destroy() }
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { null } // No output, address or binder exception in diagnostics.
    }
}
