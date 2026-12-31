package com.usbscreen

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

class AudioPlayer {
    private val running = AtomicBoolean(false)
    private var thread: Thread? = null
    private var socket: Socket? = null
    private var track: AudioTrack? = null
    private val directMode = AtomicBoolean(false)

    private fun buildTrack(): AudioTrack {
        val sampleRate = 48000
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_STEREO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(7680)

        val builder = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .build()
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(minBuf)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            builder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
        }
        return builder.build().also { it.play() }
    }

    fun startDirect() {
        if (!directMode.compareAndSet(false, true)) return
        track = buildTrack()
    }

    fun feedPcm(data: ByteArray, len: Int) {
        if (!directMode.get()) return
        val aligned = (len / 4) * 4
        if (aligned > 0) {
            try {
                track?.write(data, 0, aligned)
            } catch (_: Throwable) {
            }
        }
    }

    fun start(port: Int = 5002) {
        if (!running.compareAndSet(false, true)) return

        thread = Thread({
            val audioTrack = buildTrack()
            track = audioTrack

            val buf = ByteArray(1920)
            while (running.get()) {
                try {
                    val sock = Socket()
                    sock.tcpNoDelay = true
                    sock.connect(InetSocketAddress("127.0.0.1", port), 2000)
                    socket = sock

                    val ins = sock.getInputStream()
                    while (running.get()) {
                        // Drain only if backlog exceeds ~150ms, keeping exact 4-byte PCM frame alignment
                        while (ins.available() > 28800 && running.get()) {
                            var rem = buf.size
                            var off = 0
                            while (rem > 0) {
                                val r = ins.read(buf, off, rem)
                                if (r <= 0) break
                                off += r
                                rem -= r
                            }
                        }

                        var filled = 0
                        while (filled < buf.size && running.get()) {
                            val r = ins.read(buf, filled, buf.size - filled)
                            if (r <= 0) break
                            filled += r
                        }
                        if (filled <= 0) break
                        // Write only complete 4-byte stereo 16-bit frames
                        val aligned = (filled / 4) * 4
                        if (aligned > 0) {
                            audioTrack.write(buf, 0, aligned)
                        }
                    }
                } catch (_: Throwable) {
                } finally {
                    try { socket?.close() } catch (_: Throwable) {}
                    socket = null
                }

                if (running.get()) {
                    try { Thread.sleep(200) } catch (_: InterruptedException) { break }
                }
            }

            try { audioTrack.stop() } catch (_: Throwable) {}
            try { audioTrack.release() } catch (_: Throwable) {}
            track = null
        }, "usb-audio").also { it.start() }
    }

    fun stop() {
        directMode.set(false)
        if (!running.getAndSet(false)) {
            try { track?.stop() } catch (_: Throwable) {}
            try { track?.release() } catch (_: Throwable) {}
            track = null
            return
        }
        try { socket?.close() } catch (_: Throwable) {}
        socket = null
        thread?.interrupt()
        thread = null
    }
}
