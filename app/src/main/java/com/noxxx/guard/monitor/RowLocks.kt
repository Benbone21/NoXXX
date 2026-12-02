package com.noxxx.guard.monitor

import android.accessibilityservice.AccessibilityService
import android.graphics.PixelFormat
import android.graphics.Rect
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView
import com.noxxx.guard.R

/**
 * Covers just NoXXX's own row in system lists (Accessibility's installed apps, app lists, autostart
 * and battery lists, Settings search results) so the row can't be tapped at all. The rest of the
 * list stays usable. This is the first line: with the row covered, the page that switches NoXXX off
 * is never opened, so there is no race to win against the full-screen [TamperShield] behind it.
 */
class RowLocks(private val service: AccessibilityService) {
    private val wm = service.getSystemService(WindowManager::class.java)
    private val views = ArrayList<View>()
    private var shown: List<Rect> = emptyList()

    val isShowing get() = views.isNotEmpty()

    /** Shows one cover per rect (screen coordinates), reusing the windows already up. */
    fun show(rects: List<Rect>) {
        if (rects == shown) return
        shown = rects
        while (views.size > rects.size) runCatching { wm.removeViewImmediate(views.removeAt(views.lastIndex)) }
        rects.forEachIndexed { i, r ->
            val params = params(r)
            if (i < views.size) runCatching { wm.updateViewLayout(views[i], params) }
            else {
                val v = cover()
                runCatching { wm.addView(v, params) }.onSuccess { views += v }
            }
        }
    }

    fun clear() {
        if (views.isEmpty() && shown.isEmpty()) return
        views.forEach { runCatching { wm.removeViewImmediate(it) } }
        views.clear()
        shown = emptyList()
    }

    private fun cover() = TextView(service).apply {
        setText(R.string.row_locked)
        setTextColor(service.getColor(R.color.shield_text))
        setBackgroundColor(service.getColor(R.color.window_bg))
        textSize = 14f
        gravity = Gravity.CENTER
        maxLines = 1
        isClickable = true
    }

    private fun params(r: Rect) = WindowManager.LayoutParams(
        r.width(), r.height(),
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        PixelFormat.OPAQUE,
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        x = r.left
        y = r.top
        layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
    }

    companion object {
        private const val MAX_ROWS = 6
        private const val MAX_CLIMB = 5

        /**
         * The rows whose text contains [query] (and passes [accept]) on this screen, widened to the full screen width so a switch at
         * the end of the row is covered too. A row is the nearest tappable ancestor of the text;
         * anything taller than a quarter of the screen is a page, not a row, and is left alone.
         */
        fun find(
            root: AccessibilityNodeInfo, query: String, screenWidth: Int, screenHeight: Int,
            requireTappable: Boolean = false, accept: (String) -> Boolean = { true },
        ): List<Rect> {
            val maxRow = screenHeight / 4
            val out = ArrayList<Rect>()
            val nodes = runCatching { root.findAccessibilityNodeInfosByText(query) }.getOrNull().orEmpty()
            for (node in nodes) {
                if (!node.isVisibleToUser) continue
                val shown = node.text?.toString() ?: node.contentDescription?.toString() ?: continue
                if (!accept(shown)) continue
                val own = Rect().also(node::getBoundsInScreen)
                var best = own
                var parent = node.parent
                var climbed = 0
                var tappable = node.isClickable || node.isCheckable
                while (!tappable && parent != null && climbed++ < MAX_CLIMB) {
                    val b = Rect().also(parent::getBoundsInScreen)
                    if (b.height() > maxRow) break
                    best = b
                    tappable = parent.isClickable || parent.isCheckable
                    parent = parent.parent
                }
                // Text that isn't part of anything tappable (a line in a web page) is left alone.
                if (requireTappable && !tappable) continue
                val row = RowGeometry.widen(best.top, best.bottom, screenWidth, screenHeight) ?: continue
                val rect = Rect(row.left, row.top, row.right, row.bottom)
                if (out.none { Rect.intersects(it, rect) }) out += rect
                if (out.size == MAX_ROWS) break
            }
            return out.sortedBy { it.top }
        }
    }
}

/** The arithmetic behind a row cover, kept free of Android types so it can be unit-tested. */
object RowGeometry {
    data class Row(val left: Int, val top: Int, val right: Int, val bottom: Int)

    /** Full-width band for a row spanning [top]..[bottom], or null if it is off screen or not row-sized. */
    fun widen(top: Int, bottom: Int, screenWidth: Int, screenHeight: Int): Row? {
        val t = top.coerceAtLeast(0)
        val b = bottom.coerceAtMost(screenHeight)
        if (b - t < MIN_HEIGHT_PX || b - t > screenHeight / 4) return null
        return Row(0, t, screenWidth, b)
    }

    private const val MIN_HEIGHT_PX = 8
}
