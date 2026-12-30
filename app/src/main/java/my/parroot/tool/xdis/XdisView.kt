package my.parroot.tool.xdis

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.text.InputType
import android.util.AttributeSet
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import my.parroot.tool.ui.AppPrefs
import kotlin.math.max
import kotlin.math.min

/**
 * Renders the XDis VNC framebuffer and turns touch / keyboard input into RFB
 * pointer and key events.
 *
 * Touch drags move the X pointer with the left button held. Two-finger
 * vertical drags send mouse-wheel events. Tapping the display focuses it and
 * asks for the soft keyboard; hardware keys are forwarded with their X11
 * keysyms and modifiers.
 */
class XdisView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    var onPointer: ((mask: Int, x: Int, y: Int) -> Unit)? = null
    var onKeySym: ((keysym: Int, down: Boolean) -> Unit)? = null
    var onRequestKeyboard: (() -> Unit)? = null

    @Volatile
    private var frame: Bitmap? = null

    private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
    private val dest = RectF()
    private var backdropColor = Color.BLACK

    private var activePointerId = -1
    private var multiTouch = false
    private var lastFbX = 0
    private var lastFbY = 0
    private var wheelLastY = 0f
    private var wheelAccum = 0f
    private var composingChars = 0
    private val pressedKeys = HashMap<Int, Int>()

    var scaleMode: String = AppPrefs.XDIS_SCALE_EXACT
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        setBackgroundColor(Color.TRANSPARENT)
    }

    fun setFrameBitmap(bitmap: Bitmap?) {
        frame = bitmap
        invalidate()
    }

    fun clearFrame() {
        frame = null
        pressedKeys.clear()
        composingChars = 0
        invalidate()
    }

    fun notifyFrame() {
        postInvalidate()
    }

    fun setBackdropColor(color: Int) {
        backdropColor = color
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(backdropColor)
        val bmp = frame ?: return
        val rect = destinationFor(bmp)
        synchronized(bmp) {
            canvas.drawBitmap(bmp, null, rect, paint)
        }
    }

    private fun destinationFor(bmp: Bitmap): RectF {
        val fw = bmp.width.toFloat()
        val fh = bmp.height.toFloat()
        val vw = width.toFloat()
        val vh = height.toFloat()
        if (fw <= 0f || fh <= 0f || vw <= 0f || vh <= 0f) {
            dest.setEmpty()
            return dest
        }
        val scale = when (scaleMode) {
            AppPrefs.XDIS_SCALE_FILL -> max(vw / fw, vh / fh)
            AppPrefs.XDIS_SCALE_STRETCH -> -1f
            AppPrefs.XDIS_SCALE_ACTUAL -> 1f
            else -> min(vw / fw, vh / fh)
        }
        if (scale < 0f) {
            dest.set(0f, 0f, vw, vh)
            return dest
        }
        val dw = fw * scale
        val dh = fh * scale
        val left = (vw - dw) / 2f
        val top = (vh - dh) / 2f
        dest.set(left, top, left + dw, top + dh)
        return dest
    }

    private fun mapToFrame(viewX: Float, viewY: Float, bmp: Bitmap): Pair<Int, Int>? {
        val rect = destinationFor(bmp)
        if (rect.width() <= 0f || rect.height() <= 0f) return null
        val fx = ((viewX - rect.left) * bmp.width / rect.width()).toInt()
        val fy = ((viewY - rect.top) * bmp.height / rect.height()).toInt()
        return Pair(
            fx.coerceIn(0, bmp.width - 1),
            fy.coerceIn(0, bmp.height - 1)
        )
    }

    private fun sendPointer(mask: Int, x: Int, y: Int) {
        lastFbX = x
        lastFbY = y
        onPointer?.invoke(mask, x, y)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        requestFocus()
        val bmp = frame ?: return true

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                onRequestKeyboard?.invoke()
                multiTouch = false
                wheelAccum = 0f
                activePointerId = event.getPointerId(0)
                val mapped = mapToFrame(event.x, event.y, bmp) ?: return true
                sendPointer(1, mapped.first, mapped.second)
                return true
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (event.pointerCount >= 2) {
                    multiTouch = true
                    wheelAccum = 0f
                    wheelLastY = (event.getY(0) + event.getY(1)) / 2f
                    sendPointer(0, lastFbX, lastFbY)
                }
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (multiTouch) {
                    if (event.pointerCount >= 2) {
                        val avgY = (event.getY(0) + event.getY(1)) / 2f
                        val delta = avgY - wheelLastY
                        wheelLastY = avgY
                        wheelAccum += delta
                        val threshold = 14f * resources.displayMetrics.density
                        while (wheelAccum <= -threshold) {
                            wheelAccum += threshold
                            sendPointer(16, lastFbX, lastFbY)
                            sendPointer(0, lastFbX, lastFbY)
                        }
                        while (wheelAccum >= threshold) {
                            wheelAccum -= threshold
                            sendPointer(8, lastFbX, lastFbY)
                            sendPointer(0, lastFbX, lastFbY)
                        }
                    }
                    return true
                }
                if (activePointerId == -1) return true
                val index = event.findPointerIndex(activePointerId)
                if (index < 0) return true
                val mapped = mapToFrame(event.getX(index), event.getY(index), bmp)
                if (mapped != null) sendPointer(1, mapped.first, mapped.second)
                return true
            }
            MotionEvent.ACTION_POINTER_UP -> {
                if (multiTouch) {
                    // Finish the whole two-finger gesture before accepting a
                    // new pointer, so the remaining finger cannot jump.
                    activePointerId = -1
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (!multiTouch && activePointerId != -1) {
                    // Release where the last move/down landed. The soft
                    // keyboard may resize the view between down and up.
                    sendPointer(0, lastFbX, lastFbY)
                }
                activePointerId = -1
                multiTouch = false
                wheelAccum = 0f
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                if (!multiTouch && activePointerId != -1) {
                    sendPointer(0, lastFbX, lastFbY)
                }
                activePointerId = -1
                multiTouch = false
                wheelAccum = 0f
                return true
            }
        }
        return true
    }

    override fun onCheckIsTextEditor(): Boolean = true

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT or
            InputType.TYPE_TEXT_FLAG_MULTI_LINE or
            InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        outAttrs.imeOptions = EditorInfo.IME_ACTION_NONE or EditorInfo.IME_FLAG_NO_ENTER_ACTION
        outAttrs.initialCapsMode = 0
        return object : BaseInputConnection(this@XdisView, false) {
            override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                eraseComposing()
                sendText(text)
                return true
            }

            override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean {
                // IME suggestions arrive as a growing composing span. Mirror
                // the current span in the X app so letters show up while typing.
                eraseComposing()
                sendText(text)
                composingChars = if (text == null) 0 else countCodePoints(text)
                return true
            }

            override fun finishComposingText(): Boolean {
                composingChars = 0
                return true
            }

            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                composingChars = 0
                repeat(beforeLength.coerceAtMost(64)) { tapKey(KEY_SYMBOL_BACKSPACE) }
                repeat(afterLength.coerceAtMost(64)) { tapKey(KEY_SYMBOL_DELETE) }
                return true
            }

            override fun sendKeyEvent(event: KeyEvent?): Boolean {
                if (event == null) return false
                return handleHardwareKey(event)
            }

            override fun performEditorAction(actionCode: Int): Boolean {
                tapKey(KEY_SYMBOL_RETURN)
                return true
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (handleHardwareKey(event)) return true
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (handleHardwareKey(event)) return true
        return super.onKeyUp(keyCode, event)
    }

    private fun handleHardwareKey(event: KeyEvent): Boolean {
        val keysym = keysymFor(event)
        if (keysym == 0) return false
        when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                if (event.repeatCount == 0) {
                    pressedKeys[event.keyCode] = keysym
                    onKeySym?.invoke(keysym, true)
                } else {
                    // X autorepeat is a pair of press and release events.
                    onKeySym?.invoke(keysym, true)
                    onKeySym?.invoke(keysym, false)
                }
                return true
            }
            KeyEvent.ACTION_UP -> {
                val held = pressedKeys.remove(event.keyCode)
                onKeySym?.invoke(held ?: keysym, false)
                return true
            }
        }
        return false
    }

    private fun keysymFor(event: KeyEvent): Int {
        val code = event.keyCode
        return when {
            code in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z ->
                0x61 + (code - KeyEvent.KEYCODE_A)
            code in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 ->
                0x30 + (code - KeyEvent.KEYCODE_0)
            code == KeyEvent.KEYCODE_SPACE -> 0x20
            code == KeyEvent.KEYCODE_ENTER || code == KeyEvent.KEYCODE_NUMPAD_ENTER -> KEY_SYMBOL_RETURN
            code == KeyEvent.KEYCODE_DEL -> KEY_SYMBOL_BACKSPACE
            code == KeyEvent.KEYCODE_FORWARD_DEL -> KEY_SYMBOL_DELETE
            code == KeyEvent.KEYCODE_TAB -> 0xFF09
            code == KeyEvent.KEYCODE_ESCAPE -> 0xFF1B
            code == KeyEvent.KEYCODE_DPAD_LEFT -> 0xFF51
            code == KeyEvent.KEYCODE_DPAD_UP -> 0xFF52
            code == KeyEvent.KEYCODE_DPAD_RIGHT -> 0xFF53
            code == KeyEvent.KEYCODE_DPAD_DOWN -> 0xFF54
            code == KeyEvent.KEYCODE_MOVE_HOME -> 0xFF50
            code == KeyEvent.KEYCODE_MOVE_END -> 0xFF57
            code == KeyEvent.KEYCODE_PAGE_UP -> 0xFF55
            code == KeyEvent.KEYCODE_PAGE_DOWN -> 0xFF56
            code == KeyEvent.KEYCODE_INSERT -> 0xFF63
            code == KeyEvent.KEYCODE_SHIFT_LEFT -> 0xFFE1
            code == KeyEvent.KEYCODE_SHIFT_RIGHT -> 0xFFE2
            code == KeyEvent.KEYCODE_CTRL_LEFT -> 0xFFE3
            code == KeyEvent.KEYCODE_CTRL_RIGHT -> 0xFFE4
            code == KeyEvent.KEYCODE_ALT_LEFT -> 0xFFE9
            code == KeyEvent.KEYCODE_ALT_RIGHT -> 0xFFEA
            code == KeyEvent.KEYCODE_META_LEFT -> 0xFFE7
            code == KeyEvent.KEYCODE_META_RIGHT -> 0xFFE8
            code in KeyEvent.KEYCODE_F1..KeyEvent.KEYCODE_F12 ->
                0xFFBE + (code - KeyEvent.KEYCODE_F1)
            code == KeyEvent.KEYCODE_MINUS -> 0x2D
            code == KeyEvent.KEYCODE_EQUALS -> 0x3D
            code == KeyEvent.KEYCODE_LEFT_BRACKET -> 0x5B
            code == KeyEvent.KEYCODE_RIGHT_BRACKET -> 0x5D
            code == KeyEvent.KEYCODE_BACKSLASH -> 0x5C
            code == KeyEvent.KEYCODE_SEMICOLON -> 0x3B
            code == KeyEvent.KEYCODE_APOSTROPHE -> 0x27
            code == KeyEvent.KEYCODE_GRAVE -> 0x60
            code == KeyEvent.KEYCODE_COMMA -> 0x2C
            code == KeyEvent.KEYCODE_PERIOD -> 0x2E
            code == KeyEvent.KEYCODE_SLASH -> 0x2F
            code == KeyEvent.KEYCODE_PLUS -> 0x2B
            code == KeyEvent.KEYCODE_AT -> 0x40
            code == KeyEvent.KEYCODE_POUND -> 0x23
            code == KeyEvent.KEYCODE_STAR -> 0x2A
            else -> {
                val unicode = event.unicodeChar
                if (unicode > 0) keysymForCodePoint(unicode) else 0
            }
        }
    }

    private fun eraseComposing() {
        repeat(composingChars) { tapKey(KEY_SYMBOL_BACKSPACE) }
        composingChars = 0
    }

    private fun countCodePoints(text: CharSequence): Int {
        var count = 0
        var i = 0
        while (i < text.length) {
            i += Character.charCount(Character.codePointAt(text, i))
            count++
        }
        return count
    }

    private fun sendText(text: CharSequence?) {
        if (text == null) return
        var i = 0
        while (i < text.length) {
            val cp = Character.codePointAt(text, i)
            val keysym = keysymForCodePoint(cp)
            if (keysym != 0) tapKey(keysym)
            i += Character.charCount(cp)
        }
    }

    private fun keysymForCodePoint(cp: Int): Int = when {
        cp == '\n'.code || cp == '\r'.code -> KEY_SYMBOL_RETURN
        cp == '\t'.code -> 0xFF09
        cp == 0x08 || cp == 0x7F -> KEY_SYMBOL_BACKSPACE
        cp in 0x20..0x7E -> cp
        cp in 0xA0..0xFF -> cp
        cp > 0xFF -> 0x01000000 or cp
        else -> 0
    }

    private fun tapKey(keysym: Int) {
        onKeySym?.invoke(keysym, true)
        onKeySym?.invoke(keysym, false)
    }

    companion object {
        private const val KEY_SYMBOL_RETURN = 0xFF0D
        private const val KEY_SYMBOL_BACKSPACE = 0xFF08
        private const val KEY_SYMBOL_DELETE = 0xFFFF
    }
}
