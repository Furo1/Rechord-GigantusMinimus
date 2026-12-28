package com.music.bitchord.playback.audio.bitperfect.usb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UsbLossSummaryTest {
    private val losses = UsbLossSummary()

    @Test
    fun withoutALossThereIsNothingToReport() {
        assertNull(losses.due(0))
        assertNull(losses.due(60_000))
        assertNull(losses.finish(120_000))
    }

    @Test
    fun aSingleLossIsReportedAtTheNextCheck() {
        losses.lost(5, 1_000)
        assertEquals("events=1 frames=5 over=0s medianGapMs=-", losses.due(1_250).toString())
        assertNull(losses.due(1_500))
        assertNull(losses.due(60_000))
    }

    @Test
    fun aBurstBecomesOneLinePerWindow() {
        losses.lost(6, 0)
        assertEquals(UsbLossSummary.Report(1, 6, 0, null), losses.due(0))
        repeat(100) { losses.lost(6, 17L * (it + 1)) }
        assertNull(losses.due(9_999))
        assertEquals(UsbLossSummary.Report(100, 600, 9_983, 17), losses.due(10_000))
        assertNull("told once", losses.due(20_000))
    }

    @Test
    fun aLossAfterAQuietSpellIsReportedAtTheNextCheck() {
        losses.lost(5, 0)
        losses.due(0)
        losses.lost(7, 30_000)
        assertEquals(UsbLossSummary.Report(1, 7, 250, 30_000), losses.due(30_250))
    }

    @Test
    fun theRestIsReportedWhenTheStreamEnds() {
        losses.lost(5, 0)
        losses.due(0)
        losses.lost(5, 100)
        losses.lost(5, 300)
        assertEquals(UsbLossSummary.Report(2, 10, 900, 200), losses.finish(1_000))
        assertNull(losses.finish(1_100))
    }
}
