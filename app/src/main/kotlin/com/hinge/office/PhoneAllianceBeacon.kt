package com.hinge.office

import java.util.UUID

/** Parse only the two supported vendor advertisements. No stored addresses or device names. */
internal object PhoneAllianceBeacon {
    private val frame = PhoneRadioFrame
    val identity = frame.shortUuid("3333")
    val title = frame.shortUuid("3334")
    val shortService = frame.shortUuid("3331")

    class Match(val kind: RadioKind, val label: String, val token: String,
                val vivo: Boolean = false, val brandId: Int? = null)

    fun parse(services: Collection<UUID>, fields: Map<UUID, ByteArray>, name: String?): Match? {
        val id = fields[identity]
        if (id != null && id.size in 14..32) {
            val role = String(id, Charsets.UTF_8).split('-', limit = 3).getOrNull(1)
            if (role == "r" || role == "sr") {
                val text = fields[title]?.let { String(it, Charsets.UTF_8) }
                return Match(RadioKind.Wlan, frame.clean(text.orEmpty()).ifBlank {
                    frame.clean(name.orEmpty()).ifBlank { "互传设备" }
                }, frame.hex(id.copyOf(4)))
            }
        }

        // The 16-bit service-data keys can vary by vendor. The long service UUID
        // identifies MTA. A generic FFFF payload alone is never a transfer target.
        val markers = fields.filter { (uuid, data) ->
            data.size == 6 && uuid.mostSignificantBits.ushr(32) <= 0x1ffL && uuid.leastSignificantBits == frame.marker.leastSignificantBits &&
                uuid.mostSignificantBits.toInt() == frame.marker.mostSignificantBits.toInt()
        }
        // In the six-byte alliance field the low byte of the service number
        // identifies a vendor family. This is a format hint, never an identity.
        val brand = markers.keys.singleOrNull()?.let { it.mostSignificantBits.ushr(32).toInt() and 255 }
        val knownService = frame.alliance in services
        if (!knownService && !(markers.isNotEmpty() && (shortService in services || fields[frame.name]?.size == 27))) return null
        val raw = fields[frame.name]?.takeIf { it.size in 26..27 }
            ?: fields.values.singleOrNull { it.size == 27 } ?: return null
        val end = (10..25).firstOrNull { raw[it] == 0.toByte() } ?: 26
        val label = frame.clean(String(raw, 10, end - 10, Charsets.UTF_8))
        // Some vivo scan responses omit the six-byte field. Only use the label
        // as a format hint for an otherwise complete, recognized MTA frame.
        val vivo = if (brand == null || brand == 255) knownService &&
            (label.startsWith("vivo ", true) || label.startsWith("iQOO ", true)) else brand in 20..29
        // The label can suggest a connection format, never an advertised brand.
        // 114 is also used as an app marker by Easy Share, so leave it ambiguous.
        val brandId = brand?.takeIf { it != 114 && allianceBrandName(it) != null }
        return Match(RadioKind.Alliance, label.ifBlank { "互传设备" }, frame.hex(raw.copyOfRange(8, 10)), vivo, brandId)
    }
}
