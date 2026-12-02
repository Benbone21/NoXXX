package com.noxxx.guard.vision

import kotlin.math.ceil
import kotlin.math.min

/**
 * Square pieces of the screen for a closer second look. The whole-screen pass shrinks a tall phone
 * screen about 7x, which makes a page of small thumbnails too small to recognise; a tile the width
 * of the screen is shrunk only about 3x.
 */
object Tiles {
    data class Tile(val x: Int, val y: Int, val size: Int)

    /**
     * Tiles as wide as the screen's short edge, evenly spaced along the long edge so they overlap and
     * a picture on a boundary is whole in at least one. Empty when the screen is already near square.
     */
    fun squares(w: Int, h: Int): List<Tile> {
        val size = min(w, h)
        val long = maxOf(w, h)
        if (size <= 0 || long < size * MIN_ASPECT) return emptyList()
        val count = ceil(long.toFloat() / size).toInt().coerceIn(2, MAX_TILES)
        val step = (long - size).toFloat() / (count - 1)
        return (0 until count).map { i ->
            val offset = (i * step).toInt().coerceAtMost(long - size)
            if (h >= w) Tile(0, offset, size) else Tile(offset, 0, size)
        }
    }

    /**
     * Half-width squares in two columns down the screen, row by row, for the smallest thumbnails. Too
     * many to check every scan, so the scanner takes [SMALL_PER_SCAN] of them at a time.
     */
    fun small(w: Int, h: Int): List<Tile> {
        val size = min(w, h) / 2
        val long = maxOf(w, h)
        if (size <= 0) return emptyList()
        val rows = ceil(long.toFloat() / size).toInt().coerceIn(2, MAX_SMALL_ROWS)
        val step = (long - size).toFloat() / (rows - 1)
        return (0 until rows).flatMap { r ->
            val along = (r * step).toInt().coerceAtMost(long - size)
            (0 until 2).map { c -> if (h >= w) Tile(c * size, along, size) else Tile(along, c * size, size) }
        }
    }

    const val SMALL_PER_SCAN = 2
    private const val MAX_SMALL_ROWS = 6
    private const val MIN_ASPECT = 1.3f
    private const val MAX_TILES = 4
}
