package com.hinge.office

internal data class DesktopDispatch(val id: String, val status: String, val reason: String = "")

internal data class DesktopProgress(val step: String = "preparing", val bytes: Long = 0, val total: Long = 0) {
    val committed get() = step == "publishing" || step == "queue"
}

internal fun transferStatus(kind: String) = when {
    kind == "file_received" || kind.endsWith("_completed") -> "completed"
    kind == "transfer_sent" -> "sent"
    kind == "transfer_failed" || kind.endsWith("_queued") -> "queued"
    kind.endsWith("_unconfirmed") -> "unconfirmed"
    kind.endsWith("_cancelled") -> "cancelled"
    kind.endsWith("_failed") || kind.endsWith("_rejected") -> "failed"
    else -> "transferring"
}

internal fun ShareRow.waitingForReceipt(): Boolean =
    text("status") == "awaitingPickup" || (text("status") == "unconfirmed" && number("expiresAt") > 0)

internal fun ShareRow.transferActive(): Boolean =
    text("status") in setOf("queued", "transferring", "publishing") || waitingForReceipt()

internal fun ShareRow.canClearTransfer(): Boolean = !transferActive() && text("status") != "unconfirmed"

internal fun ShareRow.canCancelQueued() = text("status") == "queued" && text("id").startsWith("native-")

internal fun ShareRow.transferGroup(): String = text("batchId").takeIf { it.isNotBlank() }
    ?.let { "batch-${text("direction")}-${text("deviceId").lowercase()}-$it" } ?: text("id")

// Keep active groups intact. The history limit must never stop receipt polling
// or truncate the files in the most recent batch of up to 256 items.
internal fun trimTransfers(rows: List<ShareRow>): List<ShareRow> {
    if (rows.size <= 100) return rows
    val groups = rows.groupBy { it.transferGroup() }
    val retained = groups.filterValues { group -> group.any { !it.canClearTransfer() } }.keys.toMutableSet()
    var count = retained.sumOf { groups.getValue(it).size }
    for ((key, group) in groups) {
        if (key in retained) continue
        if (count >= 100) break
        retained.add(key)
        count += group.size
    }
    return rows.filter { it.transferGroup() in retained }
}

internal fun ShareRow.isConfirmedSave() = text("status") == "completed" &&
    (text("direction") == "receive" || this["saveConfirmed"] == true)

internal fun batchStatus(rows: List<ShareRow>): String = rows.groupingBy { row ->
    when (row.text("status")) {
        "completed" -> if (row.text("direction") == "receive") "已保存" else if (row.isConfirmedSave()) "对方已保存" else "已发出"
        "sent" -> "已发出"
        "queued" -> "已排队"
        "awaitingPickup" -> "已上传待接收"
        "unconfirmed" -> "待核对"
        "failed" -> "失败"
        "cancelled" -> "已取消"
        "publishing" -> "确认上传中"
        else -> "传输中"
    }
}.eachCount().entries.joinToString("，") { "${it.key} ${it.value} 项" }

internal data class PhoneRemainder(val saved: Int, val uncertain: Int, val notSent: Int) {
    val skip get() = saved + uncertain
}

internal fun phoneRemainder(count: Int, saved: Int, committingIndex: Int?): PhoneRemainder {
    val confirmed = saved.coerceIn(0, count)
    val uncertain = if (committingIndex == confirmed && confirmed < count) 1 else 0
    return PhoneRemainder(confirmed, uncertain, count - confirmed - uncertain)
}

// An optional, one-use choice for an explicit folder copy. The broker owns
// one pending choice per connection. Background delivery never requests one.
internal data class FolderConflict(
    val file: java.io.File,
    val size: Long = file.length(),
    val modified: Long = file.lastModified(),
    val token: String = java.util.UUID.randomUUID().toString(),
    val issuedAt: Long = System.nanoTime(),
) {
    fun matches(target: java.io.File, reply: String, now: Long = System.nanoTime()): Boolean =
        token == reply && now - issuedAt in 0L..120_000_000_000L && unchanged(target)

    private fun unchanged(target: java.io.File) = file == target && file.isFile &&
        file.canonicalFile == file.absoluteFile && file.length() == size && file.lastModified() == modified

    // The verified temp file is in the same directory. Never delete the old file first.
    fun replaceIfUnchanged(temp: java.io.File, target: java.io.File): Boolean =
        temp.parentFile == target.parentFile && unchanged(target) && temp.renameTo(target)
}
