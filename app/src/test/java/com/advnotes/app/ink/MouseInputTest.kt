package com.advnotes.app.ink

import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import com.advnotes.app.model.Page
import com.advnotes.app.model.Stroke
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * A mouse (DeX, trackpad, tablet with a mouse) draws like a pen without pressure,
 * whatever the finger mode, and never flips fingers into navigation.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MouseInputTest {
    private val t0 = SystemClock.uptimeMillis()

    private fun ev(action: Int, t: Long, x: Float, y: Float, buttonState: Int = 0): MotionEvent {
        val props = arrayOf(MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_MOUSE })
        val coords = arrayOf(MotionEvent.PointerCoords().apply { this.x = x; this.y = y; pressure = 1f })
        return MotionEvent.obtain(t0, t0 + t, action, 1, props, coords, 0, buttonState, 1f, 1f, 0, 0, 0, 0)
    }

    private fun view(page: Page = Page()): InkCanvasView {
        val v = InkCanvasView(RuntimeEnvironment.getApplication())
        v.measure(View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(1200, View.MeasureSpec.EXACTLY))
        v.layout(0, 0, 800, 1200)
        v.page = page
        v.stylusSeen = true // fingers navigate; the mouse must still draw
        return v
    }

    @Test fun mouseDrawsEvenWhenFingersNavigate() {
        val v = view()
        v.onTouchEvent(ev(MotionEvent.ACTION_DOWN, 0, 200f, 400f, MotionEvent.BUTTON_PRIMARY))
        for (i in 1..20) v.onTouchEvent(ev(MotionEvent.ACTION_MOVE, i * 8L, 200f + i * 10f, 400f, MotionEvent.BUTTON_PRIMARY))
        v.onTouchEvent(ev(MotionEvent.ACTION_UP, 200, 400f, 400f))
        assertEquals("the mouse line was not written", 1, v.page.strokes.size)
        assertTrue("mouse strokes have no pressure", !v.page.strokes.single().pressure)
    }

    @Test fun rightButtonErases() {
        val stroke = Stroke(color = -16777216, width = 6f, pts = floatArrayOf(100f, 400f, 1f, 400f, 400f, 1f))
        val v = view(Page(strokes = listOf(stroke)))
        // Drag along the stroke itself, converting its page coordinates to view space.
        val y = v.pageToViewY(400f)
        val x0 = v.pageToViewX(100f)
        val x1 = v.pageToViewX(400f)
        v.onTouchEvent(ev(MotionEvent.ACTION_DOWN, 0, x0, y, MotionEvent.BUTTON_SECONDARY))
        for (i in 1..30) {
            val x = x0 + (x1 - x0) * i / 30f
            v.onTouchEvent(ev(MotionEvent.ACTION_MOVE, i * 8L, x, y, MotionEvent.BUTTON_SECONDARY))
        }
        v.onTouchEvent(ev(MotionEvent.ACTION_UP, 300, x1, y))
        assertEquals("right-button drag did not erase", 0, v.page.strokes.size)
    }

    @Test fun mouseHoverDoesNotMarkStylusSeen() {
        val v = view()
        v.stylusSeen = false
        var stylusReports = 0
        v.listener = object : InkCanvasView.Listener {
            override fun onCommit(page: Page) {}
            override fun onSelectionChanged(info: SelectionInfo?) {}
            override fun onTextRequest(x: Float, y: Float, existing: com.advnotes.app.model.TextBox?, width: Float) {}
            override fun onViewport() {}
            override fun onStylusSeen() { stylusReports++ }
        }
        v.onHoverEvent(ev(MotionEvent.ACTION_HOVER_MOVE, 0, 300f, 300f))
        assertEquals(0, stylusReports)
        assertTrue(!v.stylusSeen)
    }
}
