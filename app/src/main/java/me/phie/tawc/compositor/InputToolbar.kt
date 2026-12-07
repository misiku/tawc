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
    private val comboPanel: LinearLayout
    private val keyboardButton: TextView
    private val rightClickButton: TextView
    private val comboButton: TextView
    private val modifierButtons = LinkedHashMap<InputModifiers.Mod, TextView>()
    private val heldKeys =
        KeyHoldTracker<TextView> { keycode, pressed ->
            NativeBridge.nativeSendKeyState(keycode, pressed)
        }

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
            isMotionEventSplittingEnabled = true
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            addView(collapsed)
            addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) = Unit
                override fun onViewDetachedFromWindow(v: View) = releaseAllHeldKeys()
            })
        }

        header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isMotionEventSplittingEnabled = true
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
            if (!comboOpen) releaseAllHeldKeys()
            comboPanel.visibility = if (comboOpen) View.VISIBLE else View.GONE
            refreshModifierButtons()
            view.post { clampPosition() }
        }

        comboPanel = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            // The arrow cluster is physically on the right on a keyboard.
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            visibility = View.GONE
            setPadding(0, dp(4), 0, 0)
            isMotionEventSplittingEnabled = true
        }

        val actions = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            addView(keyboardButton, actionParams())
            addView(rightClickButton, actionParams())
            addView(comboButton, actionParams())
        }

        panel = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            isMotionEventSplittingEnabled = true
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
        if (!visible) releaseAllHeldKeys()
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
        releaseAllHeldKeys()
        if (rightClickArmed) {
            rightClickArmed = false
            activity.setRightClickNextForToolbar(false)
            refreshModifierButtons()
        }
        InputModifiers.clear()
    }

    fun detach() {
        releaseAllHeldKeys()
        InputModifiers.removeListener(modifierListener)
    }

    // --- Combo key pad -----------------------------------------------------

    private fun buildComboPanel() {
        // Two rows: function keys left, an inverted-T arrow cluster right
        // (the physical-keyboard arrangement). Explicit cells keep the
        // arrow block stable regardless of label widths.
        val functionGrid = GridLayout(activity).apply {
            columnCount = 6
            rowCount = 2
            isMotionEventSplittingEnabled = true
        }
        val arrowGrid = GridLayout(activity).apply {
            columnCount = 3
            rowCount = 2
            isMotionEventSplittingEnabled = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = dp(6) }
        }

        fun addModifier(mod: InputModifiers.Mod, label: String, row: Int, col: Int) {
            val button = keyButton(label)
            button.layoutParams = cell(row, col)
            button.setOnClickListener { InputModifiers.toggle(mod) }
            modifierButtons[mod] = button
            functionGrid.addView(button)
        }

        fun addHoldKey(
            grid: GridLayout,
            label: String,
            keycode: Int,
            row: Int,
            col: Int,
            arrow: Boolean = false,
        ) {
            val button = keyButton(label, arrow = arrow)
            button.layoutParams = cell(row, col)
            button.setOnTouchListener(holdListener(button, keycode))
            grid.addView(button)
        }

        addHoldKey(functionGrid, "ESC", KeyEvent.KEYCODE_ESCAPE, 0, 0)
        addHoldKey(functionGrid, "TAB", KeyEvent.KEYCODE_TAB, 0, 1)
        addModifier(InputModifiers.Mod.CTRL, "CTRL", 0, 2)
        addModifier(InputModifiers.Mod.ALT, "ALT", 0, 3)
        addModifier(InputModifiers.Mod.SHIFT, "SHIFT", 0, 4)
        addHoldKey(functionGrid, "BKSP", KeyEvent.KEYCODE_DEL, 0, 5)

        addHoldKey(functionGrid, "ENTER", KeyEvent.KEYCODE_ENTER, 1, 0)
        addHoldKey(functionGrid, "DEL", KeyEvent.KEYCODE_FORWARD_DEL, 1, 1)
        addHoldKey(functionGrid, "HOME", KeyEvent.KEYCODE_MOVE_HOME, 1, 2)
        addHoldKey(functionGrid, "END", KeyEvent.KEYCODE_MOVE_END, 1, 3)
        addHoldKey(functionGrid, "PGUP", KeyEvent.KEYCODE_PAGE_UP, 1, 4)
        addHoldKey(functionGrid, "PGDN", KeyEvent.KEYCODE_PAGE_DOWN, 1, 5)

        addHoldKey(arrowGrid, "↑", KeyEvent.KEYCODE_DPAD_UP, 0, 1, arrow = true)
        addHoldKey(arrowGrid, "←", KeyEvent.KEYCODE_DPAD_LEFT, 1, 0, arrow = true)
        addHoldKey(arrowGrid, "↓", KeyEvent.KEYCODE_DPAD_DOWN, 1, 1, arrow = true)
        addHoldKey(arrowGrid, "→", KeyEvent.KEYCODE_DPAD_RIGHT, 1, 2, arrow = true)

        comboPanel.addView(functionGrid)
        comboPanel.addView(arrowGrid)
    }

    private fun cell(row: Int, col: Int): GridLayout.LayoutParams =
        GridLayout.LayoutParams(GridLayout.spec(row), GridLayout.spec(col)).apply {
            setMargins(dp(2), dp(2), dp(2), dp(2))
        }

    private fun holdListener(button: TextView, keycode: Int): View.OnTouchListener =
        View.OnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (!heldKeys.isHeld(button)) {
                        val mods = InputModifiers.consume().map { it.keycode }
                        if (heldKeys.press(button, keycode, mods)) {
                            setKeyHeld(button, true)
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (heldKeys.release(button)) setKeyHeld(button, false)
                    button.performClick()
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    if (heldKeys.release(button)) setKeyHeld(button, false)
                    true
                }
                else -> true
            }
        }

    private fun releaseAllHeldKeys() {
        heldKeys.releaseAll().forEach { setKeyHeld(it, false) }
    }

    private fun setKeyHeld(button: TextView, held: Boolean) {
        button.background = rounded(dp(8), color = if (held) ACCENT else BG)
        button.setTextColor(if (held) Color.BLACK else Color.WHITE)
    }

    private fun keyButton(label: String, arrow: Boolean = false): TextView =
        TextView(activity).apply {
            text = label
            textSize = if (arrow) 20f else 12f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = rounded(dp(8))
            isClickable = true
            isFocusable = false
            isFocusableInTouchMode = false
            minWidth = dp(if (arrow) 52 else 38)
            minHeight = dp(if (arrow) 52 else 38)
            setPadding(dp(4), dp(6), dp(4), dp(6))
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
            minWidth = dp(96)
            minHeight = dp(40)
            setPadding(dp(8), dp(6), dp(8), dp(6))
            setOnClickListener { onClick() }
        }

    private fun actionParams(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply {
            val margin = dp(6)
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
        if (!value) releaseAllHeldKeys()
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