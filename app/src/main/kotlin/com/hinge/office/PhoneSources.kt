package com.hinge.office

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.IOException
import java.io.InputStream
import kotlin.coroutines.coroutineContext

internal typealias ShareRow = Map<String, Any?>

/** Retain URI grants in this Activity only. Only the desktop queue needs a persistent path. */
internal class PhoneSources(private val context: Context) {
    private val resolver get() = context.contentResolver
    private val cache get() = File(context.cacheDir, "hinge_share")

    // Keep the user's selection local. Map entries can be copied into the desktop queue.
    private class CachedSelection(
        fields: ShareRow,
        val originalUri: Uri? = null,
        val originalText: String? = null,
    ) : AbstractMap<String, Any?>() {
        override val entries = fields.entries
    }

    fun open(row: ShareRow): InputStream {
        val uri = row["uri"] as? Uri ?: return File(row.text("path")).inputStream()
        return resolver.openInputStream(uri) ?: throw IOException("无法读取分享文件")
    }

    suspend fun prepare(uris: List<Uri>, text: String?): List<ShareRow> {
        require(uris.size <= 256) { "一次最多分享 256 个文件" }
        if (uris.isEmpty()) {
            require(!text.isNullOrBlank()) { "没有可分享的内容" }
            return listOf(cacheText(cachedFile(), text))
        }
        val rows = mutableListOf<ShareRow>()
        try {
            for ((index, uri) in uris.withIndex()) {
                coroutineContext.ensureActive()
                require(uri.scheme == "content" && !uri.authority.isNullOrBlank() &&
                    uri.authority?.substringAfterLast('@') != context.packageName + ".fileprovider") {
                    "请从系统文件选择器重新选择文件"
                }
                var title = ""
                var size = -1L
                val projection = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
                resolver.query(uri, projection, null, null, null)?.use { c ->
                    if (c.moveToFirst()) {
                        val n = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        val s = c.getColumnIndex(OpenableColumns.SIZE)
                        if (n >= 0) title = c.getString(n).orEmpty()
                        if (s >= 0 && !c.isNull(s)) size = c.getLong(s)
                    }
                }
                val name = safeName(title.ifBlank { uri.lastPathSegment?.substringAfterLast('/').orEmpty() }, index)
                val mime = resolver.getType(uri).orEmpty().ifBlank { "application/octet-stream" }
                val row = mapOf("uri" to uri, "name" to name, "mimeType" to mime, "sizeBytes" to size)
                rows.add(if (size >= 0) row else materialize(row))
            }
            return rows
        } catch (e: Exception) {
            release(rows)
            throw e
        }
    }

    private fun cachedFile(): File {
        cache.mkdirs()
        return File.createTempFile("share-", ".tmp", cache)
    }

    suspend fun materialize(row: ShareRow): ShareRow {
        val uri = row["uri"] as? Uri ?: return row
        val file = cachedFile()
        try {
            open(row).use { input ->
                file.outputStream().use { output ->
                    val buffer = ByteArray(128 * 1024)
                    while (true) {
                        coroutineContext.ensureActive()
                        val n = input.read(buffer)
                        if (n < 0) break
                        output.write(buffer, 0, n)
                    }
                }
            }
            return CachedSelection((row - "uri") + mapOf("path" to file.path,
                "sizeBytes" to file.length()), originalUri = uri)
        } catch (e: Exception) {
            file.delete()
            throw e
        }
    }

    fun release(rows: List<ShareRow>) {
        rows.mapNotNull { it["path"] as? String }.map(::File)
            .filter { it.parentFile == cache && it.name.startsWith("share-") }.forEach { it.delete() }
    }

    companion object {
        fun cacheText(file: File, text: String): ShareRow {
            require(text.isNotBlank()) { "没有可分享的内容" }
            try {
                val bytes = text.toByteArray()
                file.writeBytes(bytes)
                return CachedSelection(mapOf("name" to "分享文本.txt", "path" to file.path,
                    "mimeType" to "text/plain", "sizeBytes" to bytes.size.toLong()), originalText = text)
            } catch (e: Exception) {
                file.delete()
                throw e
            }
        }

        fun originalUri(row: ShareRow): Uri? = (row as? CachedSelection)?.originalUri ?: row["uri"] as? Uri
        fun originalText(row: ShareRow): String? = (row as? CachedSelection)?.originalText

        fun safeName(value: String, index: Int): String {
            val name = value.map {
                if (it.isISOControl() || it.category == CharCategory.FORMAT || it in "\\/:*?\"<>|") '_' else it
            }.joinToString("").trim().trim('.').trim().ifBlank { "分享文件_${index + 1}" }
            if (name.toByteArray().size <= 240) return name
            val suffix = name.substringAfterLast('.', "").takeIf { it.length in 1..15 }?.let { ".$it" }.orEmpty()
            return name.take(64).trimEnd { it.isHighSurrogate() || it == '.' || it.isWhitespace() } + suffix
        }
    }
}
