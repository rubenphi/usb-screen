package com.usbscreen

import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

class ControlClient(
    private val androidRes: String,
    private val onResolutionsReceived: (List<String>, String) -> Unit,
    private val onStatus: (String) -> Unit,
    private val customSender: (String) -> Unit
) {
    private val running = AtomicBoolean(false)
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

    private fun enqueue(cmd: String) {
        if (!running.get()) return
        customSender(cmd)
    }

    fun sendMove(nx: Float, ny: Float) {
        enqueue(String.format(Locale.US, "M %.5f %.5f", nx.coerceIn(0f, 1f), ny.coerceIn(0f, 1f)))
    }

    fun sendRelativeMove(dx: Int, dy: Int) {
        if (dx != 0 || dy != 0) {
            enqueue("MR $dx $dy")
        }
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
        running.set(false)
    }
}
