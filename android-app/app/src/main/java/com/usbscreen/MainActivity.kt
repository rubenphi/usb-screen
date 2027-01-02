package com.usbscreen

import android.annotation.SuppressLint
import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.Point
import android.graphics.drawable.GradientDrawable
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.util.concurrent.LinkedBlockingQueue

class MainActivity : Activity(), SurfaceHolder.Callback {

    companion object {
        private const val ACTION_USB_PERMISSION = "com.usbscreen.USB_PERMISSION"
    }

    private lateinit var rootLayout: FrameLayout
    private lateinit var aspectSurface: AspectSurfaceView
    private lateinit var connectOverlay: LinearLayout
    private lateinit var settingsDrawer: ScrollView
    private lateinit var settingsContent: LinearLayout
    private lateinit var statusText: TextView
    private lateinit var panelStatusText: TextView
    private lateinit var resListContainer: LinearLayout
    private lateinit var aspectListContainer: LinearLayout
    private lateinit var audioSrcContainer: LinearLayout
    private lateinit var touchModeContainer: LinearLayout
    private lateinit var floatingKeyboard: FloatingKeyboardView
    private lateinit var quickBar: LinearLayout
    private lateinit var pillHandle: FrameLayout
    private lateinit var quickTouchBtn: TextView
    private lateinit var quickAudioBtn: TextView
    private lateinit var usbManager: UsbManager

    private val uiHandler = Handler(Looper.getMainLooper())
    private val hideQuickBarRunnable = Runnable { quickBar.visibility = View.GONE }

    private var surfaceReady = false
    private var touchEnabled = true
    private var touchpadMode = false
    private var keyboardEnabled = true
    private var audioEnabled = false
    private var aoaModeActive = false
    private var audioSourceMode = "default"
    private var androidRes = "1920x1080"
    private var currentPcRes = ""
    private var pcResolutions: List<String> = emptyList()

    private var workerThread: Thread? = null
    private var decoder: H264StreamDecoder? = null
    private var activePfd: ParcelFileDescriptor? = null
    private var controlClient: ControlClient? = null
    private var audioPlayer: AudioPlayer? = null

    private var twoFingerActive = false
    private var twoFingerMoved = false
    private var twoFingerStartY = 0f
    private var twoFingerLastScrollY = 0f
    private var padLastX = 0f
    private var padLastY = 0f
    private var padStartX = 0f
    private var padStartY = 0f
    private var padMoved = false
    private var padDownTime = 0L
    private var padLastTapTime = 0L
    private var padDragging = false
    private var threeFingerActive = false
    private var threeFingerHandled = false
    private var threeStartX = 0f
    private var threeStartY = 0f

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                ACTION_USB_PERMISSION -> {
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    val accessory = getAccessoryExtra(intent)
                    if (granted && accessory != null) {
                        startAoaStream(accessory)
                    } else {
                        setStatus("Permiso USB denegado")
                    }
                }
                UsbManager.ACTION_USB_ACCESSORY_DETACHED -> {
                    stopStream()
                    setStatus("Cable USB desconectado")
                    showConnectOverlay()
                }
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        usbManager = getSystemService(Context.USB_SERVICE) as UsbManager
        androidRes = queryAndroidLandscapeResolution()

        val prefs = getSharedPreferences("usbscreen_prefs", Context.MODE_PRIVATE)
        touchEnabled = prefs.getBoolean("touch_enabled", true)
        touchpadMode = prefs.getBoolean("touchpad_mode", false)
        keyboardEnabled = prefs.getBoolean("kb_enabled", true)

        rootLayout = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }

        aspectSurface = AspectSurfaceView(this).apply {
            holder.addCallback(this@MainActivity)
            setOnTouchListener { v, ev -> handleVideoTouch(v, ev) }
        }
        rootLayout.addView(aspectSurface, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER
        ))

        buildConnectOverlay()
        buildQuickBar()
        buildSettingsDrawer()

        floatingKeyboard = FloatingKeyboardView(
            context = this,
            onKeyEvent = { keysym, down ->
                if (keyboardEnabled) {
                    controlClient?.sendKey(keysym, down)
                }
            },
            onClose = {
                floatingKeyboard.releaseAllModifiers()
                floatingKeyboard.visibility = View.GONE
            }
        ).apply {
            visibility = View.GONE
        }
        rootLayout.addView(floatingKeyboard, FrameLayout.LayoutParams(
            (resources.displayMetrics.widthPixels * 0.85f).toInt(),
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        ).apply {
            bottomMargin = 16
        })

        setContentView(rootLayout)
        hideSystemUi()

        val filter = IntentFilter().apply {
            addAction(ACTION_USB_PERMISSION)
            addAction(UsbManager.ACTION_USB_ACCESSORY_DETACHED)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(usbReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(usbReceiver, filter)
        }
    }

    private fun buildConnectOverlay() {
        connectOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = panelBg(0xCC11151E.toInt(), 20f)
            setPadding(48, 36, 48, 36)
        }

        statusText = TextView(this).apply {
            text = "Listo. Resolución del dispositivo: $androidRes\nConecta el cable USB e inicia USB Screen en Linux.\nGestos (3 dedos): Tap/↓ Menú | ↑ Teclado | ← Config"
            setTextColor(Color.WHITE)
            textSize = 15f
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 24)
        }
        connectOverlay.addView(statusText)

        val btnAoa = Button(this).apply {
            text = "Conectar USB (AOA)"
            setOnClickListener { connectAoa() }
        }
        connectOverlay.addView(btnAoa)

        rootLayout.addView(connectOverlay, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER
        ))
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildQuickBar() {
        val density = resources.displayMetrics.density
        pillHandle = FrameLayout(this).apply {
            visibility = View.GONE
        }

        quickBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = panelBg(0xD8151A24.toInt(), 24f)
            setPadding(16, 10, 16, 10)
            visibility = View.GONE
        }

        val btnKb = TextView(this).apply {
            text = " ⌨ Teclado "
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(14, 10, 14, 10)
            setOnClickListener {
                floatingKeyboard.visibility =
                    if (floatingKeyboard.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                showQuickBarTemporarily()
            }
        }

        quickTouchBtn = TextView(this).apply {
            text = " Touch: ON "
            setTextColor(0xFF7CB2FF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(14, 10, 14, 10)
            setOnClickListener {
                touchEnabled = !touchEnabled
                updateQuickButtons()
                showQuickBarTemporarily()
            }
        }

        quickAudioBtn = TextView(this).apply {
            text = " Audio: OFF "
            setTextColor(0xFF9FB0CC.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(14, 10, 14, 10)
            setOnClickListener {
                setAudioEnabled(!audioEnabled)
                showQuickBarTemporarily()
            }
        }

        val btnSettings = TextView(this).apply {
            text = " ⚙ Config "
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(14, 10, 14, 10)
            setOnClickListener {
                quickBar.visibility = View.GONE
                settingsDrawer.visibility =
                    if (settingsDrawer.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                if (settingsDrawer.visibility == View.VISIBLE) {
                    controlClient?.requestResolutions()
                }
            }
        }

        quickBar.addView(btnKb)
        quickBar.addView(quickTouchBtn)
        quickBar.addView(quickAudioBtn)
        quickBar.addView(btnSettings)

        rootLayout.addView(quickBar, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.CENTER_HORIZONTAL
        ).apply {
            topMargin = (28 * density).toInt()
        })
    }

    private fun showQuickBarTemporarily() {
        quickBar.visibility = View.VISIBLE
        uiHandler.removeCallbacks(hideQuickBarRunnable)
        uiHandler.postDelayed(hideQuickBarRunnable, 4500)
    }

    private fun updateQuickButtons() {
        quickTouchBtn.text = if (touchEnabled) " Touch: ON " else " Touch: OFF "
        quickTouchBtn.setTextColor(if (touchEnabled) 0xFF7CB2FF.toInt() else 0xFF9FB0CC.toInt())
        quickAudioBtn.text = if (audioEnabled) " Audio: ON " else " Audio: OFF "
        quickAudioBtn.setTextColor(if (audioEnabled) 0xFF50FA7B.toInt() else 0xFF9FB0CC.toInt())
    }

    private fun buildSettingsDrawer() {
        settingsContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(28, 24, 28, 28)
        }

        settingsDrawer = ScrollView(this).apply {
            background = panelBg(0xEB121620.toInt(), 18f)
            visibility = View.GONE
            addView(settingsContent)
        }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(this).apply {
            text = "Configuración"
            setTextColor(Color.WHITE)
            textSize = 18f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val closeBtn = TextView(this).apply {
            text = " ✕ "
            setTextColor(Color.WHITE)
            textSize = 18f
            setPadding(12, 4, 12, 4)
            setOnClickListener { settingsDrawer.visibility = View.GONE }
        }
        headerRow.addView(title)
        headerRow.addView(closeBtn)
        settingsContent.addView(headerRow)

        panelStatusText = TextView(this).apply {
            text = "Pantalla Android: $androidRes"
            setTextColor(0xFF9FB0CC.toInt())
            textSize = 12f
            setPadding(0, 6, 0, 16)
        }
        settingsContent.addView(panelStatusText)

        // Touch mode switch & type
        val touchSwitch = Switch(this).apply {
            text = "Modo Touch (Ratón PC)"
            setTextColor(Color.WHITE)
            isChecked = touchEnabled
            setPadding(0, 8, 0, 8)
            setOnCheckedChangeListener { _, checked -> touchEnabled = checked }
        }
        settingsContent.addView(touchSwitch)

        settingsContent.addView(sectionLabel("Comportamiento del Touch (2 dedos: tap=clic der, deslizar=scroll)"))
        touchModeContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        settingsContent.addView(touchModeContainer)
        refreshTouchModeButtons()

        // Keyboard transmission switch
        val kbSwitch = Switch(this).apply {
            text = "Transmitir Teclado PC"
            setTextColor(Color.WHITE)
            isChecked = keyboardEnabled
            setPadding(0, 8, 0, 8)
            setOnCheckedChangeListener { _, checked ->
                keyboardEnabled = checked
                if (!checked) floatingKeyboard.releaseAllModifiers()
            }
        }
        settingsContent.addView(kbSwitch)

        val toggleKbBtn = Button(this).apply {
            text = "Mostrar / Ocultar Teclado Flotante"
            setOnClickListener {
                floatingKeyboard.visibility =
                    if (floatingKeyboard.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            }
        }
        settingsContent.addView(toggleKbBtn)

        // Audio switch & source selector
        val audioSwitch = Switch(this).apply {
            text = "Audio en Tablet (USB)"
            setTextColor(Color.WHITE)
            isChecked = audioEnabled
            setPadding(0, 14, 0, 8)
            setOnCheckedChangeListener { _, checked -> setAudioEnabled(checked) }
        }
        settingsContent.addView(audioSwitch)

        settingsContent.addView(sectionLabel("Fuente de audio en Linux"))
        audioSrcContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        settingsContent.addView(audioSrcContainer)
        refreshAudioSourceButtons()

        // Aspect ratio section
        settingsContent.addView(sectionLabel("Proporción en pantalla"))
        aspectListContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        settingsContent.addView(aspectListContainer)
        refreshAspectButtons()

        // Resolution section
        settingsContent.addView(sectionLabel("Resolución (★ = nativa $androidRes, ◆ = proporción)"))
        resListContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        settingsContent.addView(resListContainer)
        refreshResolutionButtons()

        // Connection button inside drawer too
        settingsContent.addView(sectionLabel("Conexión"))
        settingsContent.addView(Button(this).apply {
            text = "Reconectar USB (AOA)"
            setOnClickListener {
                settingsDrawer.visibility = View.GONE
                connectAoa()
            }
        })

        val drawerWidth = minOf((resources.displayMetrics.widthPixels * 0.42f).toInt(), 520)
        rootLayout.addView(settingsDrawer, FrameLayout.LayoutParams(
            drawerWidth,
            FrameLayout.LayoutParams.MATCH_PARENT,
            Gravity.END
        ).apply {
            topMargin = 12
            bottomMargin = 12
            rightMargin = 12
        })
    }

    private fun setAudioEnabled(enabled: Boolean) {
        audioEnabled = enabled
        updateQuickButtons()
        if (aoaModeActive) {
            controlClient?.sendAudioEnable(enabled)
        }
        if (enabled) {
            if (audioPlayer == null) {
                audioPlayer = AudioPlayer().also { it.startDirect() }
            }
        } else {
            audioPlayer?.stop()
            audioPlayer = null
        }
    }

    private fun refreshAudioSourceButtons() {
        audioSrcContainer.removeAllViews()
        val options = listOf(
            "default" to "Repetir audio actual (Bluetooth / Altavoces)",
            "sink" to "Solo salida \"USB_Screen_Tablet\" (Panel Linux)"
        )
        options.forEach { (key, label) ->
            val selected = (audioSourceMode == key)
            val btn = TextView(this).apply {
                text = (if (selected) "● " else "○ ") + label
                setTextColor(if (selected) 0xFF50FA7B.toInt() else Color.WHITE)
                textSize = 12f
                setPadding(16, 12, 16, 12)
                background = panelBg(if (selected) 0xFF1F382B.toInt() else 0xFF1D2330.toInt(), 10f)
                setOnClickListener {
                    audioSourceMode = key
                    controlClient?.sendAudioSource(key)
                    refreshAudioSourceButtons()
                }
            }
            audioSrcContainer.addView(btn, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 6 })
        }
    }

    private fun refreshTouchModeButtons() {
        touchModeContainer.removeAllViews()
        val options = listOf(
            false to "Touch en pantalla (Absoluto)",
            true to "Touchpad (Relativo)"
        )
        options.forEach { (isPad, label) ->
            val selected = (touchpadMode == isPad)
            val btn = TextView(this).apply {
                text = (if (selected) "● " else "○ ") + label
                setTextColor(if (selected) 0xFF7CB2FF.toInt() else Color.WHITE)
                textSize = 13f
                setPadding(16, 12, 16, 12)
                background = panelBg(if (selected) 0xFF213458.toInt() else 0xFF1D2330.toInt(), 10f)
                setOnClickListener {
                    touchpadMode = isPad
                    getSharedPreferences("usbscreen_prefs", Context.MODE_PRIVATE)
                        .edit().putBoolean("touchpad_mode", isPad).apply()
                    refreshTouchModeButtons()
                }
            }
            touchModeContainer.addView(btn, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 6 })
        }
    }

    private fun refreshAspectButtons() {
        aspectListContainer.removeAllViews()
        val current = aspectSurface.getAspectMode()
        AspectMode.entries.forEach { mode ->
            val btn = TextView(this).apply {
                text = (if (mode == current) "● " else "○ ") + mode.label
                setTextColor(if (mode == current) 0xFF7CB2FF.toInt() else Color.WHITE)
                textSize = 13f
                setPadding(16, 12, 16, 12)
                background = panelBg(if (mode == current) 0xFF213458.toInt() else 0xFF1D2330.toInt(), 10f)
                setOnClickListener {
                    aspectSurface.setAspectMode(mode)
                    refreshAspectButtons()
                }
            }
            aspectListContainer.addView(btn, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 6 })
        }
    }

    private fun refreshResolutionButtons() {
        resListContainer.removeAllViews()
        if (pcResolutions.isEmpty()) {
            resListContainer.addView(TextView(this).apply {
                text = "Conecta por USB (AOA) para cargar resoluciones..."
                setTextColor(0xFF8896AE.toInt())
                textSize = 12f
                setPadding(4, 8, 4, 8)
            })
            return
        }

        pcResolutions.forEach { res ->
            val matchesNative = (res == androidRes)
            val matchesAspect = !matchesNative && matchesAspectRatio(res, androidRes)
            val isCurrent = (res == currentPcRes)
            val prefix = if (isCurrent) "✓ " else ""
            val suffix = when {
                matchesNative -> "  ★"
                matchesAspect -> "  ◆"
                else -> ""
            }
            val btn = TextView(this).apply {
                text = "$prefix$res$suffix"
                setTextColor(
                    when {
                        isCurrent -> 0xFF7CB2FF.toInt()
                        matchesNative -> 0xFFFFD86B.toInt()
                        matchesAspect -> 0xFF8BE9FD.toInt()
                        else -> Color.WHITE
                    }
                )
                textSize = 13f
                setPadding(16, 12, 16, 12)
                background = panelBg(if (isCurrent) 0xFF213458.toInt() else 0xFF1D2330.toInt(), 10f)
                setOnClickListener {
                    panelStatusText.text = "Cambiando a $res..."
                    controlClient?.sendResolution(res)
                }
            }
            resListContainer.addView(btn, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 6 })
        }
    }

    private fun avgPointerX(ev: MotionEvent): Float {
        var sum = 0f
        val count = ev.pointerCount.coerceAtMost(3)
        for (i in 0 until count) sum += ev.getX(i)
        return sum / count.coerceAtLeast(1)
    }

    private fun avgPointerY(ev: MotionEvent): Float {
        var sum = 0f
        val count = ev.pointerCount.coerceAtMost(3)
        for (i in 0 until count) sum += ev.getY(i)
        return sum / count.coerceAtLeast(1)
    }

    private fun handleVideoTouch(v: View, ev: MotionEvent): Boolean {
        val density = resources.displayMetrics.density

        if (ev.pointerCount >= 3 && ev.actionMasked == MotionEvent.ACTION_POINTER_DOWN) {
            threeFingerActive = true
            threeFingerHandled = false
            threeStartX = avgPointerX(ev)
            threeStartY = avgPointerY(ev)
            twoFingerActive = false
            padDragging = false
            controlClient?.sendButton(1, false)
            return true
        }

        if (threeFingerActive) {
            if (!threeFingerHandled && ev.pointerCount >= 3 && ev.actionMasked == MotionEvent.ACTION_MOVE) {
                val dx = avgPointerX(ev) - threeStartX
                val dy = avgPointerY(ev) - threeStartY
                val thresh = 55f * density
                when {
                    dy > thresh -> {
                        threeFingerHandled = true
                        if (quickBar.visibility == View.VISIBLE) quickBar.visibility = View.GONE
                        else showQuickBarTemporarily()
                    }
                    dy < -thresh -> {
                        threeFingerHandled = true
                        floatingKeyboard.visibility =
                            if (floatingKeyboard.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                    }
                    dx < -thresh -> {
                        threeFingerHandled = true
                        settingsDrawer.visibility =
                            if (settingsDrawer.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                        if (settingsDrawer.visibility == View.VISIBLE) {
                            controlClient?.requestResolutions()
                        }
                    }
                }
            } else if (!threeFingerHandled && ev.actionMasked == MotionEvent.ACTION_POINTER_UP && ev.pointerCount == 3) {
                val dx = avgPointerX(ev) - threeStartX
                val dy = avgPointerY(ev) - threeStartY
                if (kotlin.math.abs(dx) < 25f * density && kotlin.math.abs(dy) < 25f * density) {
                    threeFingerHandled = true
                    if (quickBar.visibility == View.VISIBLE) quickBar.visibility = View.GONE
                    else showQuickBarTemporarily()
                }
            }

            if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
                threeFingerActive = false
                threeFingerHandled = false
            }
            return true
        }

        if (!touchEnabled) return true

        // 2-finger gesture: swipe = scroll, quick tap = right click
        if (ev.pointerCount == 2 && ev.actionMasked == MotionEvent.ACTION_POINTER_DOWN) {
            twoFingerActive = true
            twoFingerMoved = false
            twoFingerStartY = (ev.getY(0) + ev.getY(1)) * 0.5f
            twoFingerLastScrollY = twoFingerStartY
            if (padDragging || !touchpadMode) {
                controlClient?.sendButton(1, false)
                padDragging = false
            }
            return true
        }

        if (twoFingerActive) {
            if (ev.pointerCount == 2 && ev.actionMasked == MotionEvent.ACTION_MOVE) {
                val curY = (ev.getY(0) + ev.getY(1)) * 0.5f
                if (kotlin.math.abs(curY - twoFingerStartY) > 14f * density) {
                    twoFingerMoved = true
                }
                val step = 22f * density
                val diff = curY - twoFingerLastScrollY
                if (kotlin.math.abs(diff) >= step) {
                    val dir = if (diff > 0) 1 else -1
                    controlClient?.sendWheel(dir)
                    twoFingerLastScrollY = curY
                }
            } else if (ev.actionMasked == MotionEvent.ACTION_POINTER_UP && ev.pointerCount == 2) {
                if (!twoFingerMoved) {
                    controlClient?.sendButton(3, true)
                    controlClient?.sendButton(3, false)
                }
            } else if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
                twoFingerActive = false
                twoFingerMoved = false
            }
            return true
        }

        if (touchpadMode) {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    padLastX = ev.x
                    padLastY = ev.y
                    padStartX = ev.x
                    padStartY = ev.y
                    padMoved = false
                    padDownTime = System.currentTimeMillis()
                    if (padDownTime - padLastTapTime < 260L) {
                        padDragging = true
                        controlClient?.sendButton(1, true)
                    } else {
                        padDragging = false
                    }
                }
                MotionEvent.ACTION_MOVE -> {
                    if (kotlin.math.hypot((ev.x - padStartX).toDouble(), (ev.y - padStartY).toDouble()) > 6f * density) {
                        padMoved = true
                    }
                    val dx = ((ev.x - padLastX) * 1.4f).toInt()
                    val dy = ((ev.y - padLastY) * 1.4f).toInt()
                    if (dx != 0 || dy != 0) {
                        controlClient?.sendRelativeMove(dx, dy)
                        padLastX = ev.x
                        padLastY = ev.y
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (padDragging) {
                        controlClient?.sendButton(1, false)
                        padDragging = false
                    } else if (!padMoved && (System.currentTimeMillis() - padDownTime) < 250L) {
                        controlClient?.sendButton(1, true)
                        controlClient?.sendButton(1, false)
                        padLastTapTime = System.currentTimeMillis()
                    }
                }
            }
            return true
        }

        val w = v.width.toFloat().coerceAtLeast(1f)
        val h = v.height.toFloat().coerceAtLeast(1f)
        val nx = (ev.x / w).coerceIn(0f, 1f)
        val ny = (ev.y / h).coerceIn(0f, 1f)

        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                controlClient?.sendMove(nx, ny)
                controlClient?.sendButton(1, true)
            }
            MotionEvent.ACTION_MOVE -> {
                controlClient?.sendMove(nx, ny)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                controlClient?.sendButton(1, false)
            }
        }
        return true
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (surfaceReady) {
            getAccessoryExtra(intent)?.let { requestAndStartAoa(it) }
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        surfaceReady = true
        getAccessoryExtra(intent)?.let {
            requestAndStartAoa(it)
            return
        }
        usbManager.accessoryList?.firstOrNull()?.let {
            requestAndStartAoa(it)
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surfaceReady = false
        stopStream()
    }

    override fun onDestroy() {
        stopStream()
        try {
            unregisterReceiver(usbReceiver)
        } catch (_: Throwable) {
        }
        super.onDestroy()
    }

    private fun connectAoa() {
        val acc = usbManager.accessoryList?.firstOrNull()
        if (acc == null) {
            setStatus("No se detecta accesorio USB.\nEjecuta ./stream.sh --aoa en Linux primero (con permisos udev/sudo).")
            return
        }
        requestAndStartAoa(acc)
    }

    private fun requestAndStartAoa(accessory: UsbAccessory) {
        if (usbManager.hasPermission(accessory)) {
            startAoaStream(accessory)
        } else {
            setStatus("Solicitando permiso USB...")
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            val pi = PendingIntent.getBroadcast(this, 0, Intent(ACTION_USB_PERMISSION), flags)
            usbManager.requestPermission(accessory, pi)
        }
    }

    private fun startAoaStream(accessory: UsbAccessory) {
        if (!surfaceReady) return
        stopStream()
        aoaModeActive = true
        setStatus("Conectado por USB AOA. Esperando video...")

        workerThread = Thread({
            var videoThread: Thread? = null
            var aoaOutThread: Thread? = null
            val videoQueue = LinkedBlockingQueue<ByteArray>(128)
            val videoStream = object : InputStream() {
                private var cur: ByteArray? = null
                private var pos = 0
                @Volatile var closed = false
                override fun read(): Int {
                    val b = ByteArray(1)
                    return if (read(b, 0, 1) <= 0) -1 else (b[0].toInt() and 0xFF)
                }
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    while (!closed) {
                        val c = cur
                        if (c != null && pos < c.size) {
                            val n = minOf(len, c.size - pos)
                            System.arraycopy(c, pos, b, off, n)
                            pos += n
                            if (pos >= c.size) cur = null
                            return n
                        }
                        cur = try {
                            videoQueue.take()
                        } catch (_: InterruptedException) {
                            return -1
                        }
                        if (cur!!.isEmpty()) return -1
                        pos = 0
                    }
                    return -1
                }
                override fun close() {
                    closed = true
                    videoQueue.offer(ByteArray(0))
                }
            }
            val aoaOutQueue = LinkedBlockingQueue<ByteArray>(256)

            try {
                val pfd = usbManager.openAccessory(accessory)
                if (pfd == null) {
                    setStatus("No se pudo abrir el accesorio USB")
                    return@Thread
                }
                activePfd = pfd
                val fos = FileOutputStream(pfd.fileDescriptor)
                val fis = FileInputStream(pfd.fileDescriptor)

                aoaOutThread = Thread({
                    try {
                        while (!Thread.currentThread().isInterrupted && activePfd != null) {
                            val pkt = aoaOutQueue.take()
                            fos.write(pkt)
                        }
                    } catch (_: Throwable) {
                    }
                }, "aoa-writer").also { it.start() }

                val ctrl = ControlClient(
                    androidRes = androidRes,
                    onResolutionsReceived = { list, current ->
                        runOnUiThread {
                            pcResolutions = list
                            currentPcRes = current
                            panelStatusText.text = "Android: $androidRes | PC: $current (AOA OK)"
                            refreshResolutionButtons()
                        }
                    },
                    onStatus = { msg ->
                        runOnUiThread { panelStatusText.text = "Android: $androidRes | $msg" }
                    },
                    customSender = { line ->
                        val payload = (line + "\n").toByteArray(Charsets.UTF_8)
                        val pkt = ByteArray(5 + payload.size)
                        pkt[0] = 0x03
                        pkt[1] = (payload.size and 0xFF).toByte()
                        pkt[2] = ((payload.size shr 8) and 0xFF).toByte()
                        pkt[3] = ((payload.size shr 16) and 0xFF).toByte()
                        pkt[4] = ((payload.size shr 24) and 0xFF).toByte()
                        System.arraycopy(payload, 0, pkt, 5, payload.size)
                        if (!aoaOutQueue.offer(pkt)) {
                            aoaOutQueue.poll()
                            aoaOutQueue.offer(pkt)
                        }
                    }
                )
                controlClient = ctrl
                ctrl.startCustom()
                if (audioEnabled) {
                    audioPlayer = AudioPlayer().also { it.startDirect() }
                    ctrl.sendAudioEnable(true)
                }

                val dec = H264StreamDecoder(
                    surface = aspectSurface.holder.surface,
                    onFirstFrame = { runOnUiThread { connectOverlay.visibility = View.GONE } },
                    onVideoSizeChanged = { w, h -> runOnUiThread { aspectSurface.setVideoSize(w, h) } },
                    onError = { msg ->
                        setStatus("Error decodificando: $msg")
                        showConnectOverlay()
                    }
                )
                decoder = dec
                videoThread = Thread({
                    dec.decodeLoop(videoStream)
                }, "aoa-video-dec").also { it.start() }

                val rxBuf = ByteArray(65536)
                var acc = ByteArray(256 * 1024)
                var accLen = 0

                while (activePfd != null) {
                    val n = fis.read(rxBuf)
                    if (n <= 0) break
                    if (accLen + n > acc.size) {
                        acc = acc.copyOf(maxOf(acc.size * 2, accLen + n))
                    }
                    System.arraycopy(rxBuf, 0, acc, accLen, n)
                    accLen += n

                    var off = 0
                    while (accLen - off >= 5) {
                        val type = acc[off].toInt() and 0xFF
                        val plen = (acc[off + 1].toInt() and 0xFF) or
                            ((acc[off + 2].toInt() and 0xFF) shl 8) or
                            ((acc[off + 3].toInt() and 0xFF) shl 16) or
                            ((acc[off + 4].toInt() and 0xFF) shl 24)
                        if (plen < 0 || plen > 16 * 1024 * 1024) {
                            accLen = 0
                            off = 0
                            break
                        }
                        if (accLen - off < 5 + plen) break

                        val pStart = off + 5
                        when (type) {
                            0x01 -> {
                                val chunk = acc.copyOfRange(pStart, pStart + plen)
                                if (!videoQueue.offer(chunk)) {
                                    videoQueue.poll()
                                    videoQueue.offer(chunk)
                                }
                            }
                            0x02 -> {
                                val pcm = acc.copyOfRange(pStart, pStart + plen)
                                audioPlayer?.feedPcm(pcm, plen)
                            }
                            0x03 -> {
                                val text = String(acc, pStart, plen, Charsets.UTF_8)
                                text.split("\n").forEach { line ->
                                    val trimmed = line.trim()
                                    if (trimmed.isNotEmpty()) ctrl.feedIncomingLine(trimmed)
                                }
                            }
                        }
                        off += 5 + plen
                    }
                    if (off > 0) {
                        val rem = accLen - off
                        if (rem > 0) System.arraycopy(acc, off, acc, 0, rem)
                        accLen = rem
                    }
                }
            } catch (t: Throwable) {
                setStatus("Desconectado AOA: ${t.message}")
            } finally {
                try { videoStream.close() } catch (_: Throwable) {}
                aoaOutThread?.interrupt()
                videoThread?.interrupt()
                stopStream()
                showConnectOverlay()
            }
        }, "aoa-reader").also { it.start() }
    }

    private fun matchesAspectRatio(resA: String, resB: String): Boolean {
        val a = resA.split("x").mapNotNull { it.toFloatOrNull() }
        val b = resB.split("x").mapNotNull { it.toFloatOrNull() }
        if (a.size != 2 || b.size != 2 || a[1] <= 0f || b[1] <= 0f) return false
        val rA = a[0] / a[1]
        val rB = b[0] / b[1]
        return kotlin.math.abs(rA - rB) < 0.03f
    }

    private fun stopStream() {
        aoaModeActive = false
        audioPlayer?.stop()
        audioPlayer = null
        controlClient?.disconnect()
        controlClient = null
        decoder?.stop()
        decoder = null
        try {
            activePfd?.close()
        } catch (_: Throwable) {
        }
        activePfd = null
    }

    private fun queryAndroidLandscapeResolution(): String {
        val p = Point()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val b = windowManager.maximumWindowMetrics.bounds
            p.x = b.width()
            p.y = b.height()
        } else {
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealSize(p)
        }
        val w = maxOf(p.x, p.y)
        val h = minOf(p.x, p.y)
        return "${w}x${h}"
    }

    private fun sectionLabel(title: String): TextView {
        return TextView(this).apply {
            text = title
            setTextColor(0xFF9FB0CC.toInt())
            textSize = 12f
            setPadding(0, 18, 0, 8)
        }
    }

    private fun panelBg(color: Int, radius: Float): GradientDrawable {
        return GradientDrawable().apply {
            setColor(color)
            cornerRadius = radius
            setStroke(1, 0xFF344056.toInt())
        }
    }

    private fun setStatus(msg: String) {
        runOnUiThread { statusText.text = msg }
    }

    private fun showConnectOverlay() {
        runOnUiThread { connectOverlay.visibility = View.VISIBLE }
    }

    @Suppress("DEPRECATION")
    private fun getAccessoryExtra(intent: Intent): UsbAccessory? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(UsbManager.EXTRA_ACCESSORY, UsbAccessory::class.java)
        } else {
            intent.getParcelableExtra(UsbManager.EXTRA_ACCESSORY)
        }
    }

    @Suppress("DEPRECATION")
    private fun hideSystemUi() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.insetsController?.let { ctrl ->
                ctrl.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                ctrl.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    or View.SYSTEM_UI_FLAG_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                )
        }
    }
}
