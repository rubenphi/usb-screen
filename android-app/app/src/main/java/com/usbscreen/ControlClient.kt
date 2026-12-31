package com.usbscreen

import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean

class ControlClient(
    private val androidRes: String,
    private val onResolutionsReceived: (List<String>, String) -> Unit,
    private val onStatus: (String) -> Unit,
    private val customSender: ((String) -> Unit)? = null
) {
    private val running = AtomicBoolean(false)
    private val outQueue = LinkedBlockingQueue<String>(256)
    private var socket: Socket? = null
    private var readThread: Thread? = null
    private var writeThread: Thread? = null
    private var cachedResList: List<String> = emptyList()

    fun startCustom() {
        running.set(true)
        onStatus("Control AOA OK")
        enqueue("ANDROID_RES $androidRes")
    }

    fun feedIncomingLine(line: String) {
        if (line.startsWith("RES_LIST ")) {
            cachedResList = line.removePrefix("RES_LIST ")
                .split(",")
                .map { it.trim() }
                .filter { it.isNotEmpty() }
        } else if (line.startsWith("CURRENT_RES ")) {
            val current = line.removePrefix("CURRENT_RES ").trim()
            onResolutionsReceived(cachedResList, current)
        }
    }

    fun connect(port: Int = 5001) {
        if (!running.compareAndSet(false, true)) return

        val rt = Thread({
            while (running.get()) {
                try {
                    val sock = Socket()
                    sock.tcpNoDelay = true
                    sock.connect(InetSocketAddress("127.0.0.1", port), 2000)
                    socket = sock
                    onStatus("Control OK")
                    enqueue("ANDROID_RES $androidRes")

                    val wt = Thread({
                        try {
                            val writer = BufferedWriter(OutputStreamWriter(sock.getOutputStream()))
                            while (running.get() && !sock.isClosed) {
                                val cmd = outQueue.take()
                                writer.write(cmd)
                                writer.write("\n")
                                writer.flush()
                            }
                        } catch (_: Throwable) {
                        }
                    }, "ctrl-write")
                    writeThread = wt
                    wt.start()

                    val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
                    var resList: List<String> = emptyList()
                    while (running.get()) {
                        val line = reader.readLine() ?: break
                        if (line.startsWith("RES_LIST ")) {
                            resList = line.removePrefix("RES_LIST ")
                                .split(",")
                                .map { it.trim() }
                                .filter { it.isNotEmpty() }
                        } else if (line.startsWith("CURRENT_RES ")) {
                            val current = line.removePrefix("CURRENT_RES ").trim()
                            onResolutionsReceived(resList, current)
                        }
                    }
                } catch (t: Throwable) {
                    if (running.get()) {
                        onStatus("Reconectando control...")
                    }
                } finally {
                    try {
                        socket?.close()
                    } catch (_: Throwable) {
                    }
                    socket = null
                    writeThread?.interrupt()
                    writeThread = null
                }

                if (running.get()) {
                    try {
                        Thread.sleep(500)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }
        }, "ctrl-read")
        readThread = rt
        rt.start()
    }

    private fun enqueue(cmd: String) {
        if (!running.get()) return
        val sender = customSender
        if (sender != null) {
            sender(cmd)
            return
        }
        if (!outQueue.offer(cmd)) {
            outQueue.poll()
            outQueue.offer(cmd)
        }
    }

    fun sendMove(nx: Float, ny: Float) {
        enqueue(String.format(Locale.US, "M %.5f %.5f", nx.coerceIn(0f, 1f), ny.coerceIn(0f, 1f)))
    }

    fun sendButton(button: Int, down: Boolean) {
        enqueue("B $button ${if (down) 1 else 0}")
    }

    fun sendWheel(delta: Int) {
        enqueue("W $delta")
    }

    fun sendKey(keysymHex: Int, down: Boolean) {
        enqueue(String.format(Locale.US, "K %x %d", keysymHex, if (down) 1 else 0))
    }

    fun sendResolution(res: String) {
        enqueue("R $res")
    }

    fun sendAudioSource(mode: String) {
        enqueue("AUDIO_SRC $mode")
    }

    fun sendAudioEnable(enabled: Boolean) {
        enqueue("AUDIO_ENABLE ${if (enabled) 1 else 0}")
    }

    fun requestResolutions() {
        enqueue("GET_RES")
    }

    fun disconnect() {
        if (!running.getAndSet(false)) return
        outQueue.clear()
        try {
            socket?.close()
        } catch (_: Throwable) {
        }
        socket = null
        writeThread?.interrupt()
        writeThread = null
        readThread?.interrupt()
        readThread = null
    }
}
