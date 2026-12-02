package com.noxxx.guard.vision

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TilesTest {
    @Test fun tallPhoneScreenGetsOverlappingScreenWideTiles() {
        val tiles = Tiles.squares(1080, 2400)
        assertEquals(3, tiles.size)
        assertTrue(tiles.all { it.size == 1080 && it.x == 0 })
        assertEquals(0, tiles.first().y)
        assertEquals("the last tile ends at the bottom edge", 2400, tiles.last().y + tiles.last().size)
        tiles.zipWithNext { a, b -> assertTrue("tiles overlap", b.y < a.y + a.size) }
    }

    @Test fun landscapeTilesRunAlongTheWidth() {
        val tiles = Tiles.squares(2400, 1080)
        assertEquals(3, tiles.size)
        assertTrue(tiles.all { it.y == 0 && it.size == 1080 })
        assertEquals(2400, tiles.last().x + 1080)
    }

    @Test fun nearSquareScreensAreNotTiled() {
        assertTrue(Tiles.squares(1000, 1100).isEmpty())
        assertTrue(Tiles.squares(0, 0).isEmpty())
    }

    @Test fun tilesNeverLeaveTheScreen() {
        for ((w, h) in listOf(720 to 1600, 1080 to 2640, 1440 to 3120, 1812 to 2176, 1080 to 5000)) {
            val tiles = Tiles.squares(w, h)
            assertTrue(tiles.size <= 4)
            assertTrue(tiles.all { it.x >= 0 && it.y >= 0 && it.x + it.size <= w && it.y + it.size <= h })
        }
    }

    @Test fun smallTilesAreHalfWidthInTwoColumnsAndStayOnScreen() {
        val tiles = Tiles.small(1080, 2400)
        assertTrue(tiles.all { it.size == 540 })
        assertEquals(setOf(0, 540), tiles.map { it.x }.toSet())
        assertEquals(0, tiles.first().y)
        assertEquals(2400, tiles.last().y + 540)
        assertTrue(tiles.all { it.x + it.size <= 1080 && it.y + it.size <= 2400 })
        assertTrue(tiles.size <= 12)
    }
}
