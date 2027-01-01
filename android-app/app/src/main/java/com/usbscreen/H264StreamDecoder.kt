package com.usbscreen

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.view.Surface
import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean

class H264StreamDecoder(
    private val surface: Surface,
    private val onFirstFrame: () -> Unit,
    private val onVideoSizeChanged: (Int, Int) -> Unit,
    private val onError: (String) -> Unit
) {
    private val running = AtomicBoolean(false)
    private var codec: MediaCodec? = null
    private var outputThread: Thread? = null

    fun decodeLoop(input: InputStream) {
        if (!running.compareAndSet(false, true)) return

        var firstFrameSent = false
        try {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 1920, 1080).apply {
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 2 * 1024 * 1024)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                }
            }

            val decoder = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            decoder.configure(format, surface, null, 0)
            decoder.start()
            codec = decoder

            val outThread = Thread({
                val info = MediaCodec.BufferInfo()
                while (running.get()) {
                    try {
                        val outIndex = decoder.dequeueOutputBuffer(info, 10_000)
                        if (outIndex >= 0) {
                            decoder.releaseOutputBuffer(outIndex, true)
                            if (!firstFrameSent) {
                                firstFrameSent = true
                                onFirstFrame()
                            }
                        } else if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                            val outFmt = decoder.outputFormat
                            val w = if (outFmt.containsKey("crop-right") && outFmt.containsKey("crop-left")) {
                                outFmt.getInteger("crop-right") - outFmt.getInteger("crop-left") + 1
                            } else {
                                outFmt.getInteger(MediaFormat.KEY_WIDTH)
                            }
                            val h = if (outFmt.containsKey("crop-bottom") && outFmt.containsKey("crop-top")) {
                                outFmt.getInteger("crop-bottom") - outFmt.getInteger("crop-top") + 1
                            } else {
                                outFmt.getInteger(MediaFormat.KEY_HEIGHT)
                            }
                            if (w > 0 && h > 0) {
                                onVideoSizeChanged(w, h)
                            }
                        }
                    } catch (_: IllegalStateException) {
                        break
                    } catch (_: Throwable) {
                        break
                    }
                }
            }, "h264-output")
            outputThread = outThread
            outThread.start()

            val readBuf = ByteArray(65536)
            var acc = ByteArray(1024 * 1024)
            var accLen = 0

            while (running.get()) {
                val n = input.read(readBuf)
                if (n <= 0) break

                if (accLen + n > acc.size) {
                    val newCap = maxOf(acc.size * 2, accLen + n)
                    acc = acc.copyOf(newCap)
                }
                System.arraycopy(readBuf, 0, acc, accLen, n)
                accLen += n

                var start = findStartCode(acc, 0, accLen)
                if (start < 0) {
                    if (accLen > 4) {
                        System.arraycopy(acc, accLen - 4, acc, 0, 4)
                        accLen = 4
                    }
                    continue
                }

                while (running.get()) {
                    val next = findStartCode(acc, start + 3, accLen)
                    if (next < 0) break

                    queueNal(decoder, acc, start, next - start)
                    start = next
                }

                val remaining = accLen - start
                if (remaining > 0 && start > 0) {
                    System.arraycopy(acc, start, acc, 0, remaining)
                }
                accLen = remaining
            }
        } catch (t: Throwable) {
            if (running.get()) {
                onError(t.message ?: t.javaClass.simpleName)
            }
        } finally {
            stop()
        }
    }

    private fun queueNal(decoder: MediaCodec, data: ByteArray, offset: Int, length: Int) {
        if (length <= 0) return
        val inIndex = decoder.dequeueInputBuffer(50_000)
        if (inIndex >= 0) {
            val buf = decoder.getInputBuffer(inIndex) ?: return
            buf.clear()
            if (length <= buf.remaining()) {
                buf.put(data, offset, length)
                decoder.queueInputBuffer(inIndex, 0, length, System.nanoTime() / 1000L, 0)
            } else {
                decoder.queueInputBuffer(inIndex, 0, 0, 0L, 0)
            }
        }
    }

    private fun findStartCode(data: ByteArray, from: Int, limit: Int): Int {
        var i = from
        val end = limit - 3
        while (i <= end) {
            if (data[i] == 0.toByte() && data[i + 1] == 0.toByte()) {
                if (data[i + 2] == 1.toByte()) {
                    return if (i > from && data[i - 1] == 0.toByte()) i - 1 else i
                }
                if (i + 3 < limit && data[i + 2] == 0.toByte() && data[i + 3] == 1.toByte()) {
                    return i
                }
            }
            i++
        }
        return -1
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        try {
            outputThread?.join(300)
        } catch (_: InterruptedException) {
        }
        outputThread = null
        try {
            codec?.stop()
        } catch (_: Throwable) {
        }
        try {
            codec?.release()
        } catch (_: Throwable) {
        }
        codec = null
    }
}
