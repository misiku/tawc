package me.phie.tawc.compositor

import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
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
    private var positionRestored = false

    private var dragging = false
    private var downRawX = 0f
    private var downRawY = 0f
    private var startTranslationX = 0f
    private var startTranslationY = 0f

    private val modifierListener: () -> Unit = {
        view.post { refreshModifierButtons() }
    }

    private val density = activity.resources.displayMetrics.density

    /** Keep this much space between the toolbar and the window edge so
     *  a drag never starts inside the Android system gesture band. */
    private val edgeMarginPx = (4 * density).roundToInt()

    private val globalLayoutListener = ViewTreeObserver.OnGlobalLayoutListener { restoreOrFit() }

    private val viewLayoutListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        restoreOrFit()
    }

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
            pivotX = 0f
            pivotY = 0f
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            addView(collapsed)
            addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    // The observer only becomes the window's live one on
                    // attach; a listener added at construction can sit on
                    // a floating observer and never fire.
                    val vto = view.viewTreeObserver
                    if (vto.isAlive) vto.addOnGlobalLayoutListener(globalLayoutListener)
                    view.post { fitAndClamp() }
                }

                override fun onViewDetachedFromWindow(v: View) {
                    releaseAllHeldKeys()
                    if (view.viewTreeObserver.isAlive) {
                        view.viewTreeObserver.removeOnGlobalLayoutListener(globalLayoutListener)
                    }
                    (view.parent as? View)?.systemGestureExclusionRects = emptyList()
                }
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
        view.addOnLayoutChangeListener(viewLayoutListener)

        collapsed.setOnTouchListener(dragOrTap { setExpanded(true) })
        header.setOnTouchListener(dragOrTap { setExpanded(false) })

        InputModifiers.addListener(modifierListener)
        refreshModifierButtons()
    }

    fun setVisible(visible: Boolean) {
        if (!visible) releaseAllHeldKeys()
        view.visibility = if (visible) View.VISIBLE else View.GONE
        if (visible) view.post { fitAndClamp() } else updateGestureExclusion()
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
        view.removeOnLayoutChangeListener(viewLayoutListener)
        if (view.viewTreeObserver.isAlive) {
            view.viewTreeObserver.removeOnGlobalLayoutListener(globalLayoutListener)
        }
        (view.parent as? View)?.systemGestureExclusionRects = emptyList()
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

    private fun effectiveWidth(): Float = view.width * view.scaleX
    private fun effectiveHeight(): Float = view.height * view.scaleY

    /**
     * Translation range that keeps the scaled view inside the parent's
     * padded content area. The compositor root is padded by the system
     * insets, and a FrameLayout child's layout top/left already include
     * that padding — ignoring it let the toolbar sit half under the
     * status/navigation bar.
     */
    private data class Bounds(val minX: Float, val maxX: Float, val minY: Float, val maxY: Float)

    private fun translationBounds(): Bounds {
        val parent = view.parent as? View ?: return Bounds(0f, 0f, 0f, 0f)
        val margin = edgeMarginPx.toFloat()
        val minX = parent.paddingLeft - view.left + margin
        val minY = parent.paddingTop - view.top + margin
        val maxX = (parent.width - parent.paddingRight - view.left -
            effectiveWidth() - margin).coerceAtLeast(minX)
        val maxY = (parent.height - parent.paddingBottom - view.top -
            effectiveHeight() - margin).coerceAtLeast(minY)
        return Bounds(minX, maxX, minY, maxY)
    }

    private fun moveTo(x: Float, y: Float) {
        val parent = view.parent as? View
        if (parent == null || parent.width <= 0 || parent.height <= 0) {
            view.translationX = x
            view.translationY = y
            updateGestureExclusion()
            return
        }
        val bounds = translationBounds()
        view.translationX = x.coerceIn(bounds.minX, bounds.maxX)
        view.translationY = y.coerceIn(bounds.minY, bounds.maxY)
        updateGestureExclusion()
    }

    private fun clampPosition() = fitAndClamp()

    /**
     * Keep the complete toolbar inside the compositor surface. The
     * Combo panel is wider than a phone or split-screen window; scale
     * the whole toolbar down rather than let a column fall off-screen,
     * then clamp it with [edgeMarginPx] so a drag cannot start inside
     * the Android system gesture band.
     */
    private fun restoreOrFit() {
        if (!positionRestored) {
            if (view.visibility != View.VISIBLE || view.width <= 0 || view.height <= 0) return
            positionRestored = true
            restorePosition()
        } else {
            fitAndClamp()
        }
    }

    private fun fitAndClamp() {
        val parent = view.parent as? View ?: return
        if (view.visibility != View.VISIBLE) {
            updateGestureExclusion()
            return
        }
        if (parent.width <= 0 || parent.height <= 0 ||
            view.width <= 0 || view.height <= 0
        ) {
            return
        }
        val margin = edgeMarginPx
        val contentW = (parent.width - parent.paddingLeft - parent.paddingRight).coerceAtLeast(1)
        val contentH = (parent.height - parent.paddingTop - parent.paddingBottom).coerceAtLeast(1)
        val availW = (contentW - 2 * margin).coerceAtLeast(1)
        val availH = (contentH - 2 * margin).coerceAtLeast(1)
        val scale = minOf(1f, availW.toFloat() / view.width, availH.toFloat() / view.height)
        if (view.scaleX != scale) view.scaleX = scale
        if (view.scaleY != scale) view.scaleY = scale
        moveTo(view.translationX, view.translationY)
    }

    private fun restorePosition() {
        val bounds = translationBounds()
        view.translationX = bounds.minX + Settings.inputToolbarX * (bounds.maxX - bounds.minX)
        view.translationY = bounds.minY + Settings.inputToolbarY * (bounds.maxY - bounds.minY)
        updateGestureExclusion()
    }

    private fun savePosition() {
        val bounds = translationBounds()
        if (bounds.maxX > bounds.minX) {
            Settings.inputToolbarX =
                ((view.translationX - bounds.minX) / (bounds.maxX - bounds.minX))
                    .coerceIn(0f, 1f)
        }
        if (bounds.maxY > bounds.minY) {
            Settings.inputToolbarY =
                ((view.translationY - bounds.minY) / (bounds.maxY - bounds.minY))
                    .coerceIn(0f, 1f)
        }
    }

    /**
     * Ask the system not to treat touches on the toolbar (including
     * its edge) as back/home gestures. The rect is in the parent's
     * coordinate space, which is what `setSystemGestureExclusionRects`
     * expects when set on that parent.
     */
    private fun updateGestureExclusion() {
        val parent = view.parent as? View ?: return
        if (view.visibility != View.VISIBLE || view.width <= 0 || view.height <= 0) {
            parent.systemGestureExclusionRects = emptyList()
            return
        }
        val left = view.x.roundToInt()
        val top = view.y.roundToInt()
        val right = left + effectiveWidth().roundToInt()
        val bottom = top + effectiveHeight().roundToInt()
        parent.systemGestureExclusionRects =
            if (right > left && bottom > top) listOf(Rect(left, top, right, bottom))
            else emptyList()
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