package com.hinge.office

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import java.io.Closeable
import java.io.IOException

/** Lives on the desktop media worker and never waits for audio hardware to accept more data. */
internal class DesktopAudioPlayer : Closeable {
    private val track: AudioTrack
    private var writtenFrames = 0L

    init {
        val rate = 48000
        val channel = AudioFormat.CHANNEL_OUT_STEREO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minimum = AudioTrack.getMinBufferSize(rate, channel, encoding)
        if (minimum <= 0) throw IOException("手机不支持桌面立体声输出")
        track = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setChannelMask(channel).setEncoding(encoding).build())
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(maxOf(minimum, 9600))
            .build()
        try {
            check(track.state == AudioTrack.STATE_INITIALIZED)
            track.play()
        } catch (error: Exception) {
            track.release()
            throw error
        }
    }

    fun offer(packet: DesktopVideoPacket, videoPtsUs: Long) {
        if (videoPtsUs > packet.presentationTimeUs && videoPtsUs - packet.presentationTimeUs > 100_000) return
        val playingFrames = track.playbackHeadPosition.toLong() and 0xffff_ffffL
        val queued = (writtenFrames - playingFrames) and 0xffff_ffffL
        val available = ((4800 - queued) * 4).coerceIn(0, packet.data.size.toLong()).toInt()
        if (available == 0) return
        val written = track.write(packet.data, 0, available, AudioTrack.WRITE_NON_BLOCKING)
        if (written < 0) throw IOException("手机音频输出已中断")
        writtenFrames += written / 4
    }

    override fun close() {
        try { track.pause(); track.flush() }
        finally { track.release() }
    }
}
