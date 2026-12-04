package com.hinge.office

import android.os.Handler
import android.os.Looper
import android.view.FrameMetrics
import android.view.Window
import androidx.compose.runtime.*

class FrameSamples{
    private val frames=ArrayDeque<Pair<Long,Long>>()
    fun add(now:Long,span:Long){if(span<0||frames.lastOrNull()?.first?.let{now<=it}==true)return;frames.addLast(now to span);while(frames.size>512||(frames.size>2&&frames.elementAt(1).first<now-1000))frames.removeFirst()}
    fun p95(now:Long):Double?{if(frames.size<2||now-frames.last().first>3000)return null;val sorted=frames.map{it.second}.sorted();return sorted[(kotlin.math.ceil(sorted.size*.95).toInt()-1)]/1000000.0}
}
internal class DesktopStreamSample(private val values: Map<String, Any?>) {
    private val sessionId = values.number("sessionId")
    private val timeMs = values.number("timeMs")

    fun rateSince(previous: DesktopStreamSample, counter: String, scale: Double = 1000.0): Double? {
        val delta = difference(previous, counter) ?: return null
        return delta * scale / (timeMs - previous.timeMs)
    }

    fun decodeMsSince(previous: DesktopStreamSample): Double? {
        val count = difference(previous, "decodeSamples")?.takeIf { it > 0 } ?: return null
        return difference(previous, "decodeTimeNs")?.let { it / count.toDouble() / 1_000_000.0 }
    }

    private fun difference(previous: DesktopStreamSample, counter: String): Long? {
        if (sessionId != previous.sessionId || timeMs <= previous.timeMs) return null
        val current = (values[counter] as? Number)?.toLong() ?: return null
        val last = (previous.values[counter] as? Number)?.toLong() ?: return null
        return (current - last).takeIf { it >= 0 }
    }
}

@Composable fun desktopStatistics(model: HingeModel, enabled: Boolean): String {
    val event = model.desktop
    val sessionId = event.number("sessionId")
    val samples = remember(sessionId, enabled) { FrameSamples() }
    var previous by remember(sessionId, enabled) { mutableStateOf<DesktopStreamSample?>(null) }
    var result by remember(sessionId, enabled) { mutableStateOf("") }
    if (enabled) {
        DisposableEffect(samples) {
            val listener = Window.OnFrameMetricsAvailableListener { _, metrics, _ ->
                samples.add(android.os.SystemClock.elapsedRealtime(), metrics.getMetric(FrameMetrics.TOTAL_DURATION))
            }
            model.activity.window.addOnFrameMetricsAvailableListener(listener, Handler(Looper.getMainLooper()))
            onDispose { model.activity.window.removeOnFrameMetricsAvailableListener(listener) }
        }
        LaunchedEffect(sessionId, event["timeMs"], event["state"]) {
            if (event.text("state") != "stats") return@LaunchedEffect
            val current = DesktopStreamSample(event)
            previous?.let { baseline ->
                fun value(number: Double?, format: String = "%.1f") = number?.let { format.format(it) } ?: "—"
                fun rate(key: String) = value(current.rateSince(baseline, key), "%.0f")
                fun metric(key: String) = (event[key] as? Number)?.toDouble()?.takeIf { it > 0 }
                val texture = if (event["textureSampling"] == true) rate("consumed") else "—"
                val roundTrip = (event["roundTripMs"] as? Number)?.toDouble()?.takeIf { it >= 0 }
                val mode = when (event.text("decoderMode")) {
                    "hardware" -> "硬解"
                    "software" -> "软解"
                    else -> "解码"
                }
                result = listOf(
                    "接收 ${rate("received")} · 解码 ${rate("decoded")} · 输出 ${rate("presented")} FPS",
                    "视频 ${value(current.rateSince(baseline, "videoBytes", .008))} Mbps · 会话往返 ${value(roundTrip, "%.0f")} ms",
                    "$mode ${value(current.decodeMsSince(baseline))} ms · 待解码 ${event.number("pending")}",
                    "视频最大间隔 ${value(metric("maxVideoGapMs"))} ms · 屏幕 ${value(metric("displayHz"), "%.0f")} Hz",
                    "界面帧耗时 P95 ${value(samples.p95(android.os.SystemClock.elapsedRealtime()))} ms · 取帧 $texture FPS",
                    event.text("decoderName"),
                ).filter { it.isNotEmpty() }.joinToString("\n")
            }
            previous = current
        }
    }
    return result
}
