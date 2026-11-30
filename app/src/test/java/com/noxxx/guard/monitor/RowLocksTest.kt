package com.noxxx.guard.monitor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RowLocksTest {
    @Test fun rowIsWidenedToTheWholeScreenWidth() {
        assertEquals(RowGeometry.Row(0, 900, 1080, 1060), RowGeometry.widen(900, 1060, 1080, 2400))
    }

    @Test fun rowHalfOffScreenIsClipped() {
        assertEquals(RowGeometry.Row(0, 0, 1080, 90), RowGeometry.widen(-70, 90, 1080, 2400))
        assertEquals(RowGeometry.Row(0, 2300, 1080, 2400), RowGeometry.widen(2300, 2460, 1080, 2400))
    }

    @Test fun wholePagesAndOffScreenRowsAreNotCovered() {
        assertNull("a page-sized block is not a row", RowGeometry.widen(200, 2000, 1080, 2400))
        assertNull(RowGeometry.widen(2500, 2660, 1080, 2400))
        assertNull(RowGeometry.widen(-300, -140, 1080, 2400))
    }

    private val mine = "com.noxxx.guard/com.noxxx.guard.monitor.GuardAccessibilityService"
    private fun merged(current: String) = GuardRepair.withService(current, mine) { it == mine }

    @Test fun repairAddsTheGuardBackAndKeepsOtherServices() {
        assertEquals(mine, merged(""))
        assertEquals("a.b/.S:$mine", merged("a.b/.S"))
        assertEquals("a.b/.S:c.d/.T:$mine", merged("a.b/.S:c.d/.T"))
    }

    @Test fun repairLeavesTheListAloneWhenTheGuardIsAlreadyOn() {
        assertEquals("a.b/.S:$mine", merged("a.b/.S:$mine"))
        assertEquals(mine, merged(mine))
    }
}
