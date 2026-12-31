package com.usbscreen

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView

@SuppressLint("ClickableViewAccessibility")
class FloatingKeyboardView(
    context: Context,
    private val onKeyEvent: (keysym: Int, down: Boolean) -> Unit,
    private val onClose: () -> Unit
) : LinearLayout(context) {

    private data class KeyDef(
        val label: String,
        val keysym: Int,
        val weight: Float = 1f,
        val isModifier: Boolean = false
    )

    private val latchedModifiers = mutableMapOf<Int, Boolean>()
    private val modifierViews = mutableMapOf<Int, TextView>()

    private var dragStartX = 0f
    private var dragStartY = 0f
    private var initialTransX = 0f
    private var initialTransY = 0f

    init {
        orientation = VERTICAL
        setPadding(12, 8, 12, 12)
        background = GradientDrawable().apply {
            setColor(0xD8141820.toInt())
            cornerRadius = 20f
            setStroke(2, 0xFF3A4458.toInt())
        }

        val header = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(8, 2, 8, 8)
            setOnTouchListener { _, ev ->
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        dragStartX = ev.rawX
                        dragStartY = ev.rawY
                        initialTransX = this@FloatingKeyboardView.translationX
                        initialTransY = this@FloatingKeyboardView.translationY
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        this@FloatingKeyboardView.translationX = initialTransX + (ev.rawX - dragStartX)
                        this@FloatingKeyboardView.translationY = initialTransY + (ev.rawY - dragStartY)
                        true
                    }
                    else -> false
                }
            }
        }

        val title = TextView(context).apply {
            text = "⠿ Teclado PC (Arrastrar aquí)"
            setTextColor(0xFFB8C4D8.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
        }
        val closeBtn = TextView(context).apply {
            text = " ✕ "
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(14, 4, 14, 4)
            setOnClickListener { onClose() }
        }
        header.addView(title)
        header.addView(closeBtn)
        addView(header)

        val rows = listOf(
            listOf(
                KeyDef("Esc", 0xff1b, 1.1f),
                KeyDef("F1", 0xffbe), KeyDef("F2", 0xffbf), KeyDef("F3", 0xffc0), KeyDef("F4", 0xffc1),
                KeyDef("F5", 0xffc2), KeyDef("F6", 0xffc3), KeyDef("F7", 0xffc4), KeyDef("F8", 0xffc5),
                KeyDef("F9", 0xffc6), KeyDef("F10", 0xffc7), KeyDef("F11", 0xffc8), KeyDef("F12", 0xffc9),
                KeyDef("Prt", 0xff61), KeyDef("Del", 0xffff, 1.1f)
            ),
            listOf(
                KeyDef("`", 0x0060), KeyDef("1", 0x0031), KeyDef("2", 0x0032), KeyDef("3", 0x0033),
                KeyDef("4", 0x0034), KeyDef("5", 0x0035), KeyDef("6", 0x0036), KeyDef("7", 0x0037),
                KeyDef("8", 0x0038), KeyDef("9", 0x0039), KeyDef("0", 0x0030), KeyDef("-", 0x002d),
                KeyDef("=", 0x003d), KeyDef("⌫", 0xff08, 1.8f)
            ),
            listOf(
                KeyDef("Tab", 0xff09, 1.4f), KeyDef("Q", 0x0071), KeyDef("W", 0x0077), KeyDef("E", 0x0065),
                KeyDef("R", 0x0072), KeyDef("T", 0x0074), KeyDef("Y", 0x0079), KeyDef("U", 0x0075),
                KeyDef("I", 0x0069), KeyDef("O", 0x006f), KeyDef("P", 0x0070), KeyDef("[", 0x005b),
                KeyDef("]", 0x005d), KeyDef("\\", 0x005c, 1.4f)
            ),
            listOf(
                KeyDef("Caps", 0xffe5, 1.6f), KeyDef("A", 0x0061), KeyDef("S", 0x0073), KeyDef("D", 0x0064),
                KeyDef("F", 0x0066), KeyDef("G", 0x0067), KeyDef("H", 0x0068), KeyDef("J", 0x006a),
                KeyDef("K", 0x006b), KeyDef("L", 0x006c), KeyDef(";", 0x003b), KeyDef("'", 0x0027),
                KeyDef("Enter", 0xff0d, 2.2f)
            ),
            listOf(
                KeyDef("Shift", 0xffe1, 2.0f, true), KeyDef("Z", 0x007a), KeyDef("X", 0x0078), KeyDef("C", 0x0063),
                KeyDef("V", 0x0076), KeyDef("B", 0x0062), KeyDef("N", 0x006e), KeyDef("M", 0x006d),
                KeyDef(",", 0x002c), KeyDef(".", 0x002e), KeyDef("/", 0x002f),
                KeyDef("Shift", 0xffe2, 1.8f, true), KeyDef("↑", 0xff52)
            ),
            listOf(
                KeyDef("Ctrl", 0xffe3, 1.3f, true), KeyDef("Win", 0xffeb, 1.2f, true),
                KeyDef("Alt", 0xffe9, 1.2f, true), KeyDef("Espacio", 0x0020, 4.2f),
                KeyDef("AltGr", 0xfe03, 1.2f, true), KeyDef("Ctrl", 0xffe4, 1.3f, true),
                KeyDef("Hm", 0xff50), KeyDef("End", 0xff57), KeyDef("PU", 0xff55), KeyDef("PD", 0xff56),
                KeyDef("←", 0xff51), KeyDef("↓", 0xff54), KeyDef("→", 0xff53)
            )
        )

        rows.forEach { rowKeys ->
            val rowLayout = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER
            }
            rowKeys.forEach { key ->
                rowLayout.addView(createKeyView(key))
            }
            addView(rowLayout, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        }
    }

    private fun createKeyView(key: KeyDef): View {
        val tv = TextView(context).apply {
            text = key.label
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            gravity = Gravity.CENTER
            setPadding(4, 14, 4, 14)
            background = keyDrawable(false)
        }

        if (key.isModifier) {
            modifierViews[key.keysym] = tv
            tv.setOnClickListener {
                val next = !(latchedModifiers[key.keysym] ?: false)
                latchedModifiers[key.keysym] = next
                tv.background = keyDrawable(next)
                onKeyEvent(key.keysym, next)
            }
        } else {
            tv.setOnTouchListener { v, ev ->
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        v.background = keyDrawable(true)
                        onKeyEvent(key.keysym, true)
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        v.background = keyDrawable(false)
                        onKeyEvent(key.keysym, false)
                        true
                    }
                    else -> false
                }
            }
        }

        return tv.apply {
            layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, key.weight).apply {
                setMargins(3, 3, 3, 3)
            }
        }
    }

    private fun keyDrawable(active: Boolean): GradientDrawable {
        return GradientDrawable().apply {
            setColor(if (active) 0xFF2E6CE6.toInt() else 0xFF252B38.toInt())
            cornerRadius = 8f
            setStroke(1, if (active) 0xFF70A4FF.toInt() else 0xFF3E485C.toInt())
        }
    }

    fun releaseAllModifiers() {
        latchedModifiers.entries.toList().forEach { (ks, active) ->
            if (active) {
                latchedModifiers[ks] = false
                modifierViews[ks]?.background = keyDrawable(false)
                onKeyEvent(ks, false)
            }
        }
    }
}
