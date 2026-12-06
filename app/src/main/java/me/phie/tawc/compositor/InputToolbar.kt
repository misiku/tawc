package me.phie.tawc.compositor

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.TextView
import me.phie.tawc.Settings
import kotlin.math.roundToInt

/**
 * Draggable, translucent input toolbar over the compositor surface.
 *
 * Collapsed it is a small pill; tapping expands three actions:
 *  - Keyboard: ask the compositor to show the Android keyboard for this host.
 *  - Right click: arm one-shot "next tap is a right click".
 *  - Combo: reveal a terminal-style key pad whose CTRL/ALT/SHIFT are one-shot
 *    modifiers, shared with the system IME's key events through
 *    [InputModifiers].
 *
 * The toolbar is deliberately non-focusable: tapping it must never take
 * window focus away from the SurfaceView (which would dismiss the IME).
 */
internal class InputToolbar(
    private val activity: CompositorActivity,
    private val activityId: String,
) {
    val view: FrameLayout

    private val collapsed: TextView
    private val panel: LinearLayout
    private val header: LinearLayout
    private val comboPanel: GridLayout
    private val keyboardButton: TextView
    private val rightClickButton: TextView
    private val comboButton: TextView
    private val modifierButtons = LinkedHashMap<InputModifiers.Mod, TextView>()

    private var comboOpen = false
    private var rightClickArmed = false

    private var dragging = false
    private var downRawX = 0f
    private var downRawY = 0f
    private var startTranslationX = 0f
    private var startTranslationY = 0f

    private val modifierListener: () -> Unit = {
        view.post { refreshModifierButtons() }
    }

    private val density = activity.resources.displayMetrics.density

    private fun dp(value: Int): Int = (value * density).roundToInt()

    init {
        collapsed = TextView(activity).apply {
            text = "☰"
            textSize = 18f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = rounded(dp(22))
            contentDescription = "Input toolbar"
            isClickable = true
            isFocusable = false
            isFocusableInTouchMode = false
            layoutParams = FrameLayout.LayoutParams(dp(44), dp(44))
            elevation = dp(6).toFloat()
        }

        view = FrameLayout(activity).apply {
            isFocusable = false
            isFocusableInTouchMode = false
            descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            addView(collapsed)
        }

        header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(2), dp(6), dp(2))
            addView(TextView(activity).apply {
                text = "⋮⋮"
                textSize = 14f
                setTextColor(0xCCFFFFFF.toInt())
                gravity = Gravity.CENTER
                setPadding(dp(6), dp(2), dp(6), dp(2))
            })
        }

        keyboardButton = actionButton("Keyboard") {
            activity.requestSoftKeyboardForToolbar()
        }
        rightClickButton = actionButton("Right click") {
            rightClickArmed = !rightClickArmed
            activity.setRightClickNextForToolbar(rightClickArmed)
            refreshModifierButtons()
        }
        comboButton = actionButton("Combo") {
            comboOpen = !comboOpen
            comboPanel.visibility = if (comboOpen) View.VISIBLE else View.GONE
            refreshModifierButtons()
            view.post { clampPosition() }
        }

        comboPanel = GridLayout(activity).apply {
            columnCount = 8
            visibility = View.GONE
            setPadding(0, dp(4), 0, 0)
        }

        val actions = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(keyboardButton, weightParams())
            addView(rightClickButton, weightParams())
            addView(comboButton, weightParams())
        }

        panel = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(dp(16), dp(1), 0x33FFFFFF)
            elevation = dp(8).toFloat()
            setPadding(dp(6), dp(4), dp(6), dp(6))
            visibility = View.GONE
            addView(header)
            addView(actions)
            addView(comboPanel)
        }
        view.addView(panel)

        buildComboPanel()

        collapsed.setOnTouchListener(dragOrTap { setExpanded(true) })
        header.setOnTouchListener(dragOrTap { setExpanded(false) })

        InputModifiers.addListener(modifierListener)
        refreshModifierButtons()

        view.post {
            restorePosition()
            // The first layout pass may not have a size yet.
            if (view.width == 0) view.post { restorePosition() }
        }
    }

    fun setVisible(visible: Boolean) {
        view.visibility = if (visible) View.VISIBLE else View.GONE
        if (visible) view.post { clampPosition() }
    }

    /** The SurfaceView received a touch-down: the armed right click is
     *  consumed by the compositor now, so drop the highlight. */
    fun onSurfaceTouchDown() {
        if (rightClickArmed) {
            rightClickArmed = false
            refreshModifierButtons()
        }
    }

    /** The Activity lost window focus: do not leave a right click armed
     *  for an indeterminate later tap. */
    fun onWindowFocusLost() {
        if (rightClickArmed) {
            rightClickArmed = false
            activity.setRightClickNextForToolbar(false)
            refreshModifierButtons()
        }
        InputModifiers.clear()
    }

    fun detach() {
        InputModifiers.removeListener(modifierListener)
    }

    // --- Combo key pad -----------------------------------------------------

    private fun buildComboPanel() {
        fun addModifier(mod: InputModifiers.Mod, label: String) {
            val button = keyButton(label)
            button.setOnClickListener { InputModifiers.toggle(mod) }
            modifierButtons[mod] = button
            comboPanel.addView(button)
        }

        fun addKey(label: String, keycode: Int) {
            val button = keyButton(label)
            button.setOnClickListener {
                sendKeyWithModifiers(keycode, InputModifiers.consume())
            }
            comboPanel.addView(button)
        }

        addKey("ESC", KeyEvent.KEYCODE_ESCAPE)
        addKey("TAB", KeyEvent.KEYCODE_TAB)
        addModifier(InputModifiers.Mod.CTRL, "CTRL")
        addModifier(InputModifiers.Mod.ALT, "ALT")
        addModifier(InputModifiers.Mod.SHIFT, "SHIFT")
        addKey("BKSP", KeyEvent.KEYCODE_DEL)
        addKey("ENTER", KeyEvent.KEYCODE_ENTER)
        addKey("DEL", KeyEvent.KEYCODE_FORWARD_DEL)

        addKey("←", KeyEvent.KEYCODE_DPAD_LEFT)
        addKey("↑", KeyEvent.KEYCODE_DPAD_UP)
        addKey("↓", KeyEvent.KEYCODE_DPAD_DOWN)
        addKey("→", KeyEvent.KEYCODE_DPAD_RIGHT)
        addKey("HOME", KeyEvent.KEYCODE_MOVE_HOME)
        addKey("END", KeyEvent.KEYCODE_MOVE_END)
        addKey("PGUP", KeyEvent.KEYCODE_PAGE_UP)
        addKey("PGDN", KeyEvent.KEYCODE_PAGE_DOWN)
    }

    private fun keyButton(label: String): TextView =
        TextView(activity).apply {
            text = label
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = rounded(dp(8))
            isClickable = true
            isFocusable = false
            isFocusableInTouchMode = false
            minWidth = dp(38)
            minHeight = dp(38)
            setPadding(dp(4), dp(6), dp(4), dp(6))
            layoutParams = GridLayout.LayoutParams().apply {
                setMargins(dp(2), dp(2), dp(2), dp(2))
            }
        }

    private fun actionButton(label: String, onClick: () -> Unit): TextView =
        TextView(activity).apply {
            text = label
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = rounded(dp(8))
            isClickable = true
            isFocusable = false
            isFocusableInTouchMode = false
            minHeight = dp(40)
            setPadding(dp(8), dp(6), dp(8), dp(6))
            setOnClickListener { onClick() }
        }

    private fun weightParams(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            val margin = ((6 * activity.resources.displayMetrics.density).roundToInt())
            setMargins(margin, margin, margin, 0)
        }

    private fun refreshModifierButtons() {
        modifierButtons.forEach { (mod, button) ->
            setActive(button, InputModifiers.isActive(mod))
        }
        setActive(rightClickButton, rightClickArmed)
        setActive(comboButton, comboOpen)
    }

    private fun setActive(button: TextView, active: Boolean) {
        val density = activity.resources.displayMetrics.density
        val radius = (8 * density).roundToInt()
        button.background = if (active) {
            rounded(radius, color = ACCENT)
        } else {
            rounded(radius, color = KEY_BG)
        }
        button.setTextColor(if (active) Color.BLACK else Color.WHITE)
    }

    // --- Drag / tap --------------------------------------------------------

    private fun dragOrTap(onTap: () -> Unit): View.OnTouchListener =
        View.OnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startTranslationX = view.translationX
                    startTranslationY = view.translationY
                    dragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!dragging && (dx * dx + dy * dy) > (dp(6) * dp(6))) {
                        dragging = true
                    }
                    if (dragging) {
                        moveTo(startTranslationX + dx, startTranslationY + dy)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (dragging) savePosition() else onTap()
                    dragging = false
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    dragging = false
                    true
                }
                else -> false
            }
        }

    private fun maxTranslation(): Pair<Float, Float> {
        val parent = view.parent as? View
        val maxX = ((parent?.width ?: 0) - view.width).coerceAtLeast(0).toFloat()
        val maxY = ((parent?.height ?: 0) - view.height).coerceAtLeast(0).toFloat()
        return maxX to maxY
    }

    private fun moveTo(x: Float, y: Float) {
        val (maxX, maxY) = maxTranslation()
        view.translationX = x.coerceIn(0f, maxX)
        view.translationY = y.coerceIn(0f, maxY)
    }

    private fun clampPosition() {
        moveTo(view.translationX, view.translationY)
    }

    private fun restorePosition() {
        val (maxX, maxY) = maxTranslation()
        if (maxX <= 0f && maxY <= 0f) return
        view.translationX = Settings.inputToolbarX * maxX
        view.translationY = Settings.inputToolbarY * maxY
    }

    private fun savePosition() {
        val (maxX, maxY) = maxTranslation()
        if (maxX > 0f) Settings.inputToolbarX = view.translationX / maxX
        if (maxY > 0f) Settings.inputToolbarY = view.translationY / maxY
    }

    private fun setExpanded(value: Boolean) {
        collapsed.visibility = if (value) View.GONE else View.VISIBLE
        panel.visibility = if (value) View.VISIBLE else View.GONE
        if (!value) {
            comboOpen = false
            comboPanel.visibility = View.GONE
        }
        refreshModifierButtons()
        view.post { clampPosition() }
    }

    private fun rounded(
        radiusPx: Int,
        strokePx: Int = 0,
        strokeColor: Int = 0,
        color: Int = BG,
    ): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = radiusPx.toFloat()
        setColor(color)
        if (strokePx > 0) setStroke(strokePx, strokeColor)
    }

    private companion object {
        const val BG = 0xB31E1E1E.toInt()
        const val KEY_BG = 0x33FFFFFF
        const val ACCENT = 0xFFFF621F.toInt()
    }
}