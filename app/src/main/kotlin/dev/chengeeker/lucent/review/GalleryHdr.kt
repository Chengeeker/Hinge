package dev.chengeeker.lucent.review

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.media.MediaFormat
import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.update

/**
 * Session-only evidence of verified HDR media, keyed by the version-scoped Coil URL.
 * Keep the registry small and never infer HDR from an image/video filename.
 */
object GalleryHdrRegistry {
    private val known = MutableStateFlow<Set<String>>(emptySet())
    private val inspected = java.util.Collections.synchronizedMap(
        object : LinkedHashMap<String, Boolean>(512, .75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>): Boolean = size > 512
        }
    )
    private val decoderSlots = Semaphore(2)

    fun recordHdr(url: String) {
        if (url.isBlank()) return
        inspected[url] = true
        known.update { current ->
            if (url in current) current
            else (current + url).toList().takeLast(512).toSet()
        }
    }

    fun isKnownHdr(url: String): Boolean = url in known.value

    suspend fun inspectLocalImage(context: Context, media: GalleryMedia): Boolean {
        if (Build.VERSION.SDK_INT < 34 || !media.localSource || media.video.isNotBlank()) return isKnownHdr(media.hdrKey)
        inspected[media.hdrKey]?.let { return it }
        return decoderSlots.withPermit {
            inspected[media.hdrKey]?.let { return@withPermit it }
            val hasGainmap = try {
                withContext(Dispatchers.IO) {
                    val source = ImageDecoder.createSource(context.contentResolver, Uri.parse(media.url))
                    val bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                        decoder.setTargetSampleSize((maxOf(info.size.width, info.size.height) / 96).coerceAtLeast(1))
                        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    }
                    try { bitmap.hasGainmap() } finally { bitmap.recycle() }
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                return@withPermit false
            }
            inspected[media.hdrKey] = hasGainmap
            if (hasGainmap) recordHdr(media.hdrKey)
            hasGainmap
        }
    }

    @Composable
    fun observeHdr(url: String): Boolean {
        val snapshot by known.collectAsState()
        return url in snapshot
    }
}

/** Android 14+ Ultra HDR uses an embedded gain map; filenames are not evidence. */
fun bitmapHasHdrGainmap(bitmap: Bitmap): Boolean =
    Build.VERSION.SDK_INT >= 34 && !bitmap.isRecycled && bitmap.hasGainmap()

/** SMPTE ST 2084 (HDR10 / Dolby Vision transfers) and HLG. */
fun isHdrVideoTransfer(transfer: Int?): Boolean =
    transfer == MediaFormat.COLOR_TRANSFER_ST2084 || transfer == MediaFormat.COLOR_TRANSFER_HLG
