package com.hinge.office

import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/** Easy Share puts short messages in its authenticated offer and never opens the ZIP socket. */
internal object EasyShareContent {
    private const val MAX_QUOTED_BYTES = 30_000 // Leave space for the header in a control frame.
    private val aliases = listOf("catShareText", "easyShareText")

    fun outgoing(rows: List<ShareRow>, session: EasyShareSession?): String? {
        if (session == null) return null
        val row = rows.singleOrNull() ?: return null
        val text = PhoneSources.originalText(row) ?: return null
        if (text.length > MAX_QUOTED_BYTES || text.isBlank() ||
            JSONObject.quote(text).toByteArray().size > MAX_QUOTED_BYTES) return null
        return text.takeIf { it.toByteArray().size.toLong() == row.number("sizeBytes") }
    }

    fun incoming(data: JSONObject, session: EasyShareSession?, count: Int, total: Long): ByteArray? {
        val fields = aliases.filter(data::has)
        if (fields.isEmpty()) return null
        fun invalid(): Nothing = throw IOException("文字分享格式不受支持")
        if (count != 1 || session == null || fields.size != 1) invalid()
        val value = data.opt(fields.single()) as? String ?: invalid()
        if (value.length > 32_768 || value.isBlank()) invalid()
        val bytes = value.toByteArray()
        // Easy Share 1.0.7 reports zero bytes for text. Never trust it for size or storage.
        if (bytes.size > 32_768 || bytes.decodeToString() != value ||
            total != 0L && total != bytes.size.toLong()) invalid()
        return bytes
    }

    fun save(bytes: ByteArray, file: PhoneItem, directory: File, pulse: () -> Unit): File {
        if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory)
            throw IOException("无法创建保存目录")
        val pending = File.createTempFile(".hinge-alliance-", ".part", directory)
        try {
            FileOutputStream(pending).use { output ->
                output.write(bytes)
                output.fd.sync()
            }
            pulse()
            return PhoneWire.publish(pending, directory, file.name)
        } finally {
            pending.delete()
        }
    }
}
