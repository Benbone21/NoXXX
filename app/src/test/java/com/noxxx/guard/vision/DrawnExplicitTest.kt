package com.noxxx.guard.vision

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DrawnExplicitTest {
    /** drawing, hentai, neutral, porn, sexy */
    private fun p(drawing: Float = 0f, hentai: Float = 0f, neutral: Float = 0f, porn: Float = 0f, sexy: Float = 0f) =
        floatArrayOf(drawing, hentai, neutral, porn, sexy)

    @Test fun clearlyDrawnExplicitIsFlagged() {
        assertTrue(DrawnExplicit.isFlagged(p(hentai = 0.92f, drawing = 0.05f)))
        assertTrue(DrawnExplicit.isFlagged(p(hentai = 0.80f, drawing = 0.15f, porn = 0.05f)))
    }

    @Test fun ordinaryDrawingsAreNotFlagged() {
        assertFalse("plain anime or comics", DrawnExplicit.isFlagged(p(drawing = 0.90f, hentai = 0.08f)))
        assertFalse("borderline fan art", DrawnExplicit.isFlagged(p(drawing = 0.30f, hentai = 0.65f)))
    }

    @Test fun photoScoresNeverCount() {
        // The old false alarms: clothed people and faces scored high on "sexy" and "porn".
        assertFalse(DrawnExplicit.isFlagged(p(sexy = 0.97f)))
        assertFalse(DrawnExplicit.isFlagged(p(porn = 0.95f)))
        assertFalse("a photo the model mostly calls porn is left to NudeNet",
            DrawnExplicit.isFlagged(p(hentai = 0.45f, porn = 0.50f)))
    }
}
