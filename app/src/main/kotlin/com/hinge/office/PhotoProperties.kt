@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
package com.hinge.office

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.provider.MediaStore.MediaColumns
import android.text.format.Formatter
import android.util.Xml
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.exifinterface.media.ExifInterface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.xmlpull.v1.XmlPullParser
import java.text.DateFormat
import java.text.DecimalFormat
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt

private data class HingePhotoDetails(
    val width: Int = 0,
    val height: Int = 0,
    val place: String? = null,
    val album: String? = null,
    val taken: String? = null,
    val modified: Long? = null,
    val sizeBytes: Long? = null,
    val mimeType: String = "",
    val camera: String? = null,
    val lens: String? = null,
    val exposure: List<Pair<String, String>> = emptyList(),
)

private fun photoDateLabel(time: Long, precise: Boolean = false): String =
    DateFormat.getDateTimeInstance(DateFormat.MEDIUM, if (precise) DateFormat.MEDIUM else DateFormat.SHORT).format(Date(time))

private fun readHingePhotoDetails(context: Context, photo: Map<String, Any?>): HingePhotoDetails {
    val uri = runCatching { Uri.parse(photo.text("uri")) }.getOrNull() ?: return HingePhotoDetails()
    val resolver = context.contentResolver
    val modern = Build.VERSION.SDK_INT >= 29
    val fallbackSize = photo.number("sizeBytes").takeIf { it > 0L }
    val fallbackTaken = photo.number("takenAt").takeIf { it > 0L }
    val fallbackModified = photo.number("dateModified").takeIf { it > 0L }?.let { if (it < 10_000_000_000L) it * 1000L else it }
    val fallbackMime = photo.text("mimeType")

    val columns = buildList {
        add(if (modern) MediaColumns.RELATIVE_PATH else MediaColumns.DATA)
        add(MediaColumns.WIDTH)
        add(MediaColumns.HEIGHT)
        if (modern) add(MediaColumns.BUCKET_DISPLAY_NAME)
        add(MediaColumns.SIZE)
        add(MediaColumns.DATE_MODIFIED)
        add(MediaColumns.MIME_TYPE)
    }.toTypedArray()

    val indexed = runCatching {
        resolver.query(uri, columns, null, null, null)?.use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            val path = cursor.getString(0)?.takeIf(String::isNotBlank)
            val folder = if (modern) path?.trimEnd('/') else path?.substringBeforeLast('/', "")
            val storage = if (modern && MediaStore.getVolumeName(uri) != MediaStore.VOLUME_EXTERNAL_PRIMARY) "外置存储" else "手机存储"
            val bucketIdx = if (modern) 3 else -1
            val sizeIdx = if (modern) 4 else 3
            val modIdx = if (modern) 5 else 4
            val mimeIdx = if (modern) 6 else 5
            val modSec = if (!cursor.isNull(modIdx)) cursor.getLong(modIdx) else 0L
            HingePhotoDetails(
                width = cursor.getInt(1),
                height = cursor.getInt(2),
                place = folder?.let { if (modern) "$storage/$it/" else "$it/" },
                album = if (bucketIdx >= 0) cursor.getString(bucketIdx)?.takeIf(String::isNotBlank) else folder?.substringAfterLast('/')?.takeIf(String::isNotBlank),
                taken = fallbackTaken?.let(::photoDateLabel),
                modified = if (modSec > 0L) modSec * 1000L else fallbackModified,
                sizeBytes = if (!cursor.isNull(sizeIdx)) cursor.getLong(sizeIdx).takeIf { it > 0L } else fallbackSize,
                mimeType = cursor.getString(mimeIdx).orEmpty().ifBlank { fallbackMime },
            )
        }
    }.getOrNull() ?: HingePhotoDetails(
        width = photo.number("width").toInt(),
        height = photo.number("height").toInt(),
        taken = fallbackTaken?.let(::photoDateLabel),
        modified = fallbackModified,
        sizeBytes = fallbackSize,
        mimeType = fallbackMime,
    )

    val exif = runCatching { resolver.openFileDescriptor(uri, "r")?.use { ExifInterface(it.fileDescriptor) } }.getOrNull()
        ?: runCatching { resolver.openInputStream(uri)?.use(::ExifInterface) }.getOrNull()
    val bounds = if (indexed.width > 0 && indexed.height > 0) null else runCatching {
        BitmapFactory.Options().apply {
            inJustDecodeBounds = true
            resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, this) }
        }
    }.getOrNull()
    val width = indexed.width.takeIf { it > 0 } ?: bounds?.outWidth ?: 0
    val height = indexed.height.takeIf { it > 0 } ?: bounds?.outHeight ?: 0
    if (exif == null) return indexed.copy(width = width, height = height)

    val xmp = capturePhotoXmp(exif.getAttributeBytes(ExifInterface.TAG_XMP))
    fun tag(vararg names: String) = names.firstNotNullOfOrNull { name ->
        cleanExifText(exif.getAttribute(name)) ?: cleanExifText(xmp[name])
    }
    fun number(vararg names: String) = names.firstNotNullOfOrNull { name ->
        exif.getAttributeDouble(name, Double.NaN).takeIf(Double::isFinite) ?: parseRational(xmp[name])
    }
    val make = tag(ExifInterface.TAG_MAKE)
    val model = tag(ExifInterface.TAG_MODEL)
    val camera = if (model == null) make else if (make == null || model.startsWith(make, ignoreCase = true)) model else "$make $model"
    val decimal = DecimalFormat("0.##")
    val taken = tag(ExifInterface.TAG_DATETIME_ORIGINAL)?.let {
        runCatching {
            LocalDateTime.parse(it, DateTimeFormatter.ofPattern("uuuu:MM:dd HH:mm:ss", Locale.ROOT))
                .format(DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT))
        }.getOrNull()
    } ?: indexed.taken
    val lens = tag(ExifInterface.TAG_LENS_MODEL, "Lens") ?: lensRange(tag(ExifInterface.TAG_LENS_SPECIFICATION), decimal)
    return indexed.copy(
        width = width,
        height = height,
        taken = taken,
        camera = camera,
        lens = lens,
        exposure = buildList {
            tag(
                ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY,
                ExifInterface.TAG_ISO_SPEED,
                ExifInterface.TAG_RECOMMENDED_EXPOSURE_INDEX,
                ExifInterface.TAG_STANDARD_OUTPUT_SENSITIVITY,
            )?.takeIf { it.substringBefore(',').toIntOrNull()?.let { v -> v > 0 } == true }?.let { add("ISO" to it) }
            number(ExifInterface.TAG_EXPOSURE_BIAS_VALUE)?.let { add("曝光补偿" to (decimal.format(it) + " EV")) }
            (number(ExifInterface.TAG_EXPOSURE_TIME)?.takeIf { it > 0 }
                ?: number(ExifInterface.TAG_SHUTTER_SPEED_VALUE)?.let { 2.0.pow(-it) })
                ?.takeIf { it.isFinite() && it > 0 }?.let { add("快门" to shutterText(it)) }
            (number(ExifInterface.TAG_F_NUMBER)?.takeIf { it > 0 }
                ?: number(ExifInterface.TAG_APERTURE_VALUE)?.let { 2.0.pow(it / 2) })
                ?.takeIf { it.isFinite() && it > 0 }?.let { add("光圈" to ("ƒ/" + decimal.format(it))) }
            number(ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, "FocalLengthIn35mmFilm")?.takeIf { it > 0 }
                ?.let { add("35 mm 等效焦距" to (decimal.format(it) + " mm")) }
            number(ExifInterface.TAG_FOCAL_LENGTH)?.takeIf { it > 0 }?.let { add("焦距" to (decimal.format(it) + " mm")) }
            exif.getAttributeInt(ExifInterface.TAG_FLASH, -1).takeIf { it >= 0 }
                ?.let { add("闪光灯" to if (it and 1 == 1) "已闪光" else "未闪光") }
            number(ExifInterface.TAG_DIGITAL_ZOOM_RATIO)?.takeIf { it > 1.0 }?.let { add("数码变焦" to (decimal.format(it) + "×")) }
        },
    )
}

/** 1:1 mirror of Lucent Player's MediaProperties(inPlayer = true) layout. */
@Composable
internal fun HingePhotoProperties(
    photo: Map<String, Any?>,
    albumName: String,
    modifier: Modifier = Modifier,
    listState: LazyListState = rememberLazyListState(),
) {
    val context = LocalContext.current
    val name = photo.text("name")
    val details by produceState<HingePhotoDetails?>(null, photo.text("uri")) {
        value = withContext(Dispatchers.IO) { readHingePhotoDetails(context, photo) }
    }
    val inCameraSection = details?.let { it.camera != null || it.lens != null || it.exposure.isNotEmpty() } == true
    BoxWithConstraints(modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
        val sidePadding = 20.dp + (maxWidth - 680.dp).coerceAtLeast(0.dp) / 2
        LazyColumn(
            Modifier.fillMaxSize(),
            state = listState,
            contentPadding = PaddingValues(start = sidePadding, end = sidePadding, top = 18.dp, bottom = 22.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    val taken = details?.taken ?: photo.number("takenAt").takeIf { it > 0L }?.let(::photoDateLabel)
                    Text(
                        taken ?: name,
                        Modifier.semantics { heading() },
                        style = MaterialTheme.typography.titleLarge,
                    )
                    if (taken != null) Text(name, style = MaterialTheme.typography.bodyLarge)
                    if (!inCameraSection) HingePhotoSummary(name, details)
                }
            }
            if (details == null) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            details?.let { attributes ->
                item {
                    HorizontalDivider()
                    Column(Modifier.padding(top = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("拍摄信息", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
                        attributes.camera?.let { HingePropertyValue("拍摄机型", it) }
                        attributes.lens?.let { HingePropertyValue("镜头", it) }
                        if (inCameraSection) HingePhotoSummary(name, attributes)
                        if (attributes.exposure.isNotEmpty()) {
                            Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                                FlowRow(
                                    Modifier.fillMaxWidth().padding(12.dp),
                                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                                    verticalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    attributes.exposure.forEach { (label, measurement) -> HingePropertyValue(label, measurement) }
                                }
                            }
                        } else if (attributes.camera == null && attributes.lens == null) {
                            Text("此照片没有可读取的拍摄参数。", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
                item {
                    HorizontalDivider()
                    Column(Modifier.padding(top = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        attributes.modified?.let { HingePropertyValue("修改时间", photoDateLabel(it, precise = true)) }
                        attributes.place?.let { HingePropertyValue("存储位置", it) }
                        HingePropertyValue("所属图集", attributes.album ?: albumName)
                    }
                }
            }
        }
    }
}

@Composable
private fun HingePhotoSummary(name: String, details: HingePhotoDetails?) {
    val context = LocalContext.current
    val summary = buildList {
        if (details != null && details.width > 0 && details.height > 0) {
            add(DecimalFormat("0.#").format(details.width.toLong() * details.height / 1_000_000.0) + " MP")
            add("${details.width} × ${details.height}")
        }
        details?.sizeBytes?.let { add(Formatter.formatFileSize(context, it)) }
        add(photoFormatLabel(name, details?.mimeType.orEmpty()))
    }
    Text(
        summary.joinToString("  ·  "),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun HingePropertyValue(label: String, value: String) {
    Column {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.bodyMedium)
    }
}

private fun photoFormatLabel(name: String, mime: String): String = when (mime.lowercase(Locale.ROOT)) {
    "image/jpeg" -> "JPEG"
    "image/heic" -> "HEIC"
    "image/png" -> "PNG"
    "image/webp" -> "WEBP"
    else -> name.substringAfterLast('.', "").uppercase(Locale.ROOT).ifBlank {
        mime.substringAfter('/').takeUnless { it.isBlank() || it == "octet-stream" }?.uppercase(Locale.ROOT) ?: "未知格式"
    }
}

private fun cleanExifText(value: String?): String? = value?.trim()
    ?.takeIf { it.isNotEmpty() && !it.equals("unknown", true) && it != "-" }

private fun parseRational(value: String?): Double? {
    val n = value?.substringBefore('/')?.trim()?.toDoubleOrNull() ?: return null
    val d = value.substringAfter('/', "1").trim().toDoubleOrNull() ?: return null
    return (n / d).takeIf(Double::isFinite)
}

private fun lensRange(value: String?, decimal: DecimalFormat): String? {
    val parts = value?.split(',') ?: return null
    val min = parseRational(parts.firstOrNull())?.takeIf { it > 0 } ?: return null
    val max = parseRational(parts.getOrNull(1))?.takeIf { it > min }
    return decimal.format(min) + (max?.let { "–" + decimal.format(it) }.orEmpty()) + " mm"
}

private fun shutterText(seconds: Double): String {
    if (seconds in 0.000001..0.5) {
        val r = 1 / seconds
        val rounded = r.roundToInt()
        if (abs(r - rounded) < r * 0.01) return "1/$rounded s"
    }
    return DecimalFormat("0.######").format(seconds) + " s"
}

private fun capturePhotoXmp(bytes: ByteArray?): Map<String, String> {
    if (bytes == null || bytes.size > 256 * 1024) return emptyMap()
    val fields = setOf(
        "Make", "Model", "Lens", "LensModel", "LensSpecification", "PhotographicSensitivity", "ISOSpeed",
        "FNumber", "ApertureValue", "ExposureTime", "ShutterSpeedValue", "ExposureBiasValue", "FocalLength", "FocalLengthIn35mmFilm",
    )
    return buildMap {
        runCatching {
            val parser = Xml.newPullParser()
            bytes.inputStream().use { input ->
                parser.setInput(input, null)
                var field: String? = null
                var event = parser.eventType
                while (event != XmlPullParser.END_DOCUMENT) {
                    when (event) {
                        XmlPullParser.START_TAG -> {
                            for (i in 0 until parser.attributeCount) {
                                val key = parser.getAttributeName(i).substringAfter(':')
                                if (key in fields) put(key, parser.getAttributeValue(i))
                            }
                            field = parser.name.substringAfter(':').takeIf { it in fields }
                        }
                        XmlPullParser.TEXT -> field?.let { put(it, parser.text) }
                        XmlPullParser.END_TAG -> field = null
                    }
                    event = parser.next()
                }
            }
        }
    }
}
