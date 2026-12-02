package com.noxxx.guard.vision

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.os.Build
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityWindowInfo
import androidx.annotation.RequiresApi
import com.noxxx.guard.BuildConfig
import com.noxxx.guard.data.DetectionArchive
import com.noxxx.guard.policy.Sensitivity
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * [top] is what the detector found on the screen (whether or not it flagged). [secureCheck] says how a
 * blank/secure screen was detected, for the diagnostics log. [topPixels] (dev builds only, and only for
 * scans worth keeping) is the screen exactly as the model saw it, ARGB at [side] x [side], for
 * [DetectionArchive].
 */
data class ScanResult(
    val flagged: Boolean,
    val blank: Boolean,
    val top: Scores? = null,
    val secureCheck: String? = null,
    val topPixels: IntArray? = null,
    val side: Int = 0,
    /** The detection came from a closer look at one part of the screen (Strict only), not the whole screen. */
    val tiled: Boolean = false,
    /** Android itself said the window is secure (Android 14+), as opposed to a black-screen guess. */
    val secureExact: Boolean = false,
    /** Highest "drawn explicit" score from [DrawingClassifier] (Strict only; 0 when it didn't run). */
    val drawn: Float = 0f,
    /** The block came from the drawing check, not NudeNet. */
    val drawnFlagged: Boolean = false,
)

/**
 * Takes a screenshot through the accessibility service (Android 11+), shrinks the whole screen into the
 * detector's square input (letterboxed, so nothing is distorted or cut in half) and runs it once. On
 * Strict, a clean screen is then checked again in screen-wide tiles to catch small thumbnails.
 * Everything stays on-device.
 */
@RequiresApi(Build.VERSION_CODES.R)
class ScreenScanner(private val service: AccessibilityService) {
    private val executor = Executors.newSingleThreadExecutor()

    /**
     * Where Android delivers screenshot results. A screenshot can still be in flight when the service
     * stops; delivering it to the shut-down [executor] would throw on the main thread and crash the app,
     * so late results are dropped instead.
     */
    private val callbacks = Executor { task -> if (!executor.isShutdown) runCatching { executor.execute(task) } }
    private val busy = AtomicBoolean(false)
    private var detector: NudeDetector? = null
    private var drawings: DrawingClassifier? = null

    fun scan(sensitivity: Sensitivity, onResult: (ScanResult) -> Unit) {
        if (!busy.compareAndSet(false, true)) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            appWindowId()?.let { return scanWindow(it, sensitivity, onResult) }
        }
        try {
            service.takeScreenshot(Display.DEFAULT_DISPLAY, callbacks, object : AccessibilityService.TakeScreenshotCallback {
                override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                    try {
                        analyze(result, sensitivity, guessBlank = true)?.let(onResult)
                    } catch (e: Throwable) {
                        Log.w(TAG, "analysis failed", e)
                    } finally {
                        busy.set(false)
                    }
                }

                override fun onFailure(errorCode: Int) {
                    busy.set(false)
                }
            })
        } catch (e: Throwable) {
            busy.set(false)
        }
    }

    private fun appWindowId(): Int? = runCatching {
        service.windows.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.isFocused }?.id
    }.getOrNull()

    /**
     * Android 14+: screenshots only the app's own window. Android refuses only when that window really
     * is secure (FLAG_SECURE), so dark apps like a black audiobook player are no longer mistaken for one.
     */
    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun scanWindow(windowId: Int, sensitivity: Sensitivity, onResult: (ScanResult) -> Unit) {
        try {
            service.takeScreenshotOfWindow(windowId, callbacks, object : AccessibilityService.TakeScreenshotCallback {
                override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                    try {
                        analyze(result, sensitivity, guessBlank = false)?.let(onResult)
                    } catch (e: Throwable) {
                        Log.w(TAG, "analysis failed", e)
                    } finally {
                        busy.set(false)
                    }
                }

                override fun onFailure(errorCode: Int) {
                    if (errorCode == AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW) {
                        onResult(ScanResult(flagged = false, blank = true, secureCheck = "Android reported a secure window", secureExact = true))
                    }
                    busy.set(false)
                }
            })
        } catch (e: Throwable) {
            busy.set(false)
        }
    }

    /** [guessBlank]: treat an almost all-black screen as secure (before Android 14 there's no direct check). */
    private fun analyze(result: AccessibilityService.ScreenshotResult, sensitivity: Sensitivity, guessBlank: Boolean): ScanResult? {
        val buffer = result.hardwareBuffer
        val software = try {
            val hw = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace) ?: return null
            hw.copy(Bitmap.Config.ARGB_8888, false).also { hw.recycle() }
        } finally {
            buffer.close()
        }
        val model = detector ?: NudeDetector(service).also {
            detector = it
            Log.i(TAG, "image model loaded (${it.side}x${it.side})")
        }
        val side = model.side
        try {
            // One pass over the whole screen first: a detector finds parts anywhere in its input, and
            // bodies aren't split across tile edges. Strict adds a closer look at tiles after it.
            val (w, h) = Letterbox.fit(software.width, software.height, side)
            val small = shrink(software, w, h)
            try {
                if (guessBlank && isBlank(small)) {
                    return ScanResult(flagged = false, blank = true, secureCheck = "Screen was almost all black (pre-Android 14 check)")
                }
                // Top-left on black, like NudeNet's own preprocessing; the rest of the square stays 0 (black).
                val pixels = IntArray(side * side)
                small.getPixels(pixels, 0, side, 0, 0, w, h)
                val whole = model.detect(pixels)
                // Strict only: if the whole screen looks clean, look again at closer range.
                val closer = if (sensitivity == Sensitivity.STRICT && !whole.isFlagged(sensitivity)) {
                    closerLook(software, model, sensitivity, whole) ?: smallLook(software, model, sensitivity, whole)
                } else null
                val s = closer?.first ?: whole
                val seen = closer?.second ?: pixels
                // Strict only, and only when NudeNet found nothing: drawings it can't recognise.
                val drawn = if (sensitivity == Sensitivity.STRICT && !s.isFlagged(sensitivity)) checkDrawings(software) else null
                val drawnFlagged = drawn?.let(DrawnExplicit::isFlagged) == true
                // Only dev builds hand the pixels on; release builds compile this away.
                val keep = BuildConfig.DEBUG && DetectionArchive.worthKeeping(s, sensitivity)
                return ScanResult(s.isFlagged(sensitivity) || drawnFlagged, false, s, topPixels = if (keep) seen else null,
                    side = side, tiled = closer != null, drawn = drawn?.let(DrawnExplicit::score) ?: 0f, drawnFlagged = drawnFlagged)
            } finally {
                if (small !== software) small.recycle()
            }
        } finally {
            software.recycle()
        }
    }

    /**
     * Classifies the whole screen and then each tile with [DrawingClassifier]. Returns the first set of
     * scores that flags, or else the one with the highest "drawn explicit" score, for logs.
     */
    private fun checkDrawings(screen: Bitmap): FloatArray? {
        val model = drawings ?: runCatching { DrawingClassifier(service) }.onFailure { Log.w(TAG, "drawing model failed to load", it) }
            .getOrNull()?.also { drawings = it; Log.i(TAG, "drawing model loaded (${it.side}x${it.side})") } ?: return null
        val side = model.side
        var best: FloatArray? = null
        fun run(src: Bitmap, w: Int, h: Int): Boolean {
            val small = shrink(src, w, h)
            try {
                val pixels = IntArray(side * side)
                small.getPixels(pixels, 0, side, 0, 0, w, h)
                val p = model.classify(pixels)
                if (best == null || DrawnExplicit.score(p) > DrawnExplicit.score(best!!)) best = p
                return DrawnExplicit.isFlagged(p)
            } finally {
                if (small !== src) small.recycle()
            }
        }
        val (w, h) = Letterbox.fit(screen.width, screen.height, side)
        if (run(screen, w, h)) return best
        for (t in Tiles.squares(screen.width, screen.height)) {
            val crop = Bitmap.createBitmap(screen, t.x, t.y, t.size, t.size)
            try {
                if (run(crop, side, side)) return best
            } finally {
                if (crop !== screen) crop.recycle()
            }
        }
        return best
    }

    /** Next small tile to check, and the one that last flagged, to confirm on the next scan. */
    private var smallNext = 0
    private var smallFocus: Tiles.Tile? = null

    /**
     * Checks a few half-width tiles per scan, taking turns down the screen, so small thumbnails are
     * looked at about four times closer than on the whole screen. A tile that flags is checked first on
     * the next scan, so the two hits in a row needed to block come from the same picture.
     */
    private fun smallLook(screen: Bitmap, model: NudeDetector, sensitivity: Sensitivity, whole: Scores): Pair<Scores, IntArray>? {
        val tiles = Tiles.small(screen.width, screen.height)
        if (tiles.isEmpty()) return null
        smallFocus?.takeIf { it in tiles }?.let { t ->
            detectTile(screen, t, model, whole)?.takeIf { it.first.isFlagged(sensitivity) }?.let { return it }
        }
        smallFocus = null
        repeat(Tiles.SMALL_PER_SCAN) {
            val t = tiles[smallNext % tiles.size]
            smallNext = (smallNext + 1) % tiles.size
            val hit = detectTile(screen, t, model, whole)?.takeIf { it.first.isFlagged(sensitivity) }
            if (hit != null) {
                smallFocus = t
                return hit
            }
        }
        return null
    }

    private fun detectTile(screen: Bitmap, t: Tiles.Tile, model: NudeDetector, whole: Scores): Pair<Scores, IntArray>? {
        val side = model.side
        val crop = Bitmap.createBitmap(screen, t.x, t.y, t.size, t.size)
        val small = shrink(crop, side, side)
        try {
            val pixels = IntArray(side * side)
            small.getPixels(pixels, 0, side, 0, 0, side, side)
            return model.detect(pixels).inScene(whole) to pixels
        } finally {
            if (small !== crop) small.recycle()
            if (crop !== screen) crop.recycle()
        }
    }

    /**
     * Runs the detector on each square tile of the screen (see [Tiles]) and returns the first tile that
     * flags, with the pixels the model saw. Null if none does, so the whole-screen result stands.
     */
    private fun closerLook(screen: Bitmap, model: NudeDetector, sensitivity: Sensitivity, whole: Scores): Pair<Scores, IntArray>? {
        val side = model.side
        for (t in Tiles.squares(screen.width, screen.height)) {
            val crop = Bitmap.createBitmap(screen, t.x, t.y, t.size, t.size)
            val small = shrink(crop, side, side)
            try {
                val pixels = IntArray(side * side)
                small.getPixels(pixels, 0, side, 0, 0, side, side)
                val s = model.detect(pixels).inScene(whole)
                if (s.isFlagged(sensitivity)) return s to pixels
            } finally {
                if (small !== crop) small.recycle()
                if (crop !== screen) crop.recycle()
            }
        }
        return null
    }

    /**
     * Halves the screenshot until it's within 2x of the target, then scales the rest of the way. A single
     * bilinear step from a 2400 px screen down to 320 skips most pixels and turns fine detail into noise.
     */
    private fun shrink(src: Bitmap, w: Int, h: Int): Bitmap {
        var cur = src
        while (cur.width > w * 2 && cur.height > h * 2) {
            val next = Bitmap.createScaledBitmap(cur, cur.width / 2, cur.height / 2, true)
            if (cur !== src) cur.recycle()
            cur = next
        }
        if (cur.width == w && cur.height == h) return cur
        return Bitmap.createScaledBitmap(cur, w, h, true).also { if (cur !== src) cur.recycle() }
    }

    /** Secure windows (e.g. private tabs) come back solid black. Ignores the top/bottom bars. */
    private fun isBlank(bmp: Bitmap): Boolean {
        val top = bmp.height / 10
        val bottom = bmp.height - bmp.height / 10
        var dark = 0
        var total = 0
        var y = top
        while (y < bottom) {
            var x = 0
            while (x < bmp.width) {
                val px = bmp.getPixel(x, y)
                if (((px shr 16) and 0xFF) < 10 && ((px shr 8) and 0xFF) < 10 && (px and 0xFF) < 10) dark++
                total++
                x += 4
            }
            y += 4
        }
        return total > 0 && dark >= total * 0.98
    }

    fun close() {
        executor.execute { detector?.close(); detector = null; drawings?.close(); drawings = null }
        executor.shutdown()
    }

    private companion object {
        const val TAG = "ScreenScanner"
    }
}
