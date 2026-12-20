package com.hinge.office

import android.content.ClipData
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Process
import java.io.IOException
import java.util.concurrent.CancellationException

private val shareAuthority = Regex("[A-Za-z0-9_.-]+")
private val shareMime = Regex("[a-z0-9][a-z0-9!#&^_.+-]{0,126}/[a-z0-9][a-z0-9!#&^_.+-]{0,126}")

/** Rebuild from the current selection. Never forward an incoming Intent or expose a cache path. */
internal fun buildPhoneSystemChooser(context: Context, rows: List<ShareRow>): Intent {
    if (rows.size !in 1..256) throw IOException("请重新选择要分享的文件")
    val text = PhoneSources.originalText(rows.first())
    if (rows.size > 1 && rows.any { PhoneSources.originalText(it) != null }) {
        throw IOException("请将文字和文件分开分享")
    }
    return try {
        val send = if (text != null) {
            Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
        } else {
            val uris = rows.mapTo(ArrayList<Uri>()) { shareableUri(context, it) }
            val mime = commonShareType(rows)
            val clip = ClipData("分享文件", arrayOf(mime), ClipData.Item(uris.first()))
            for (i in 1 until uris.size) clip.addItem(ClipData.Item(uris[i]))
            val intent = if (uris.size == 1) {
                Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris.first())
            } else {
                Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
            }
            intent.setType(mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION).apply { clipData = clip }
        }
        Intent.createChooser(send, null).putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS,
            arrayOf(ComponentName(context, MainActivity::class.java)))
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        throw IOException("无法分享所选文件，请从系统文件选择器重新选择")
    }
}

private fun shareableUri(context: Context, row: ShareRow): Uri {
    val uri = requireNotNull(PhoneSources.originalUri(row))
    val authority = requireNotNull(uri.authority)
    val path = requireNotNull(uri.path)
    require(uri.scheme == "content" && authority == uri.encodedAuthority && shareAuthority.matches(authority))
    require(path.startsWith('/') && path.length > 1 && uri.fragment == null &&
        path.none { it.isISOControl() || it == '\\' } && path.split('/').none { it == ".." || it == "." })

    // An app-wide read permission isn't proof that the user shared this specific URI with us.
    val uid = Process.myUid()
    require(context.checkUriPermission(uri, Process.myPid(), uid, Intent.FLAG_GRANT_READ_URI_PERMISSION) ==
        PackageManager.PERMISSION_GRANTED)
    val provider = requireNotNull(context.packageManager.resolveContentProvider(
        authority, PackageManager.GET_URI_PERMISSION_PATTERNS))
    require(provider.packageName != context.packageName && provider.applicationInfo.uid != uid)
    require(provider.grantUriPermissions && provider.uriPermissionPatterns?.none { it.match(path) } != true)
    return uri
}

private fun commonShareType(rows: List<ShareRow>): String {
    val types = rows.map {
        (it["mimeType"] as? String)?.substringBefore(';')?.trim()?.lowercase()
            ?.takeIf(shareMime::matches) ?: "application/octet-stream"
    }.distinct()
    if (types.size == 1) return types.first()
    val group = types.first().substringBefore('/')
    return if (types.all { it.substringBefore('/') == group }) "$group/*" else "*/*"
}
