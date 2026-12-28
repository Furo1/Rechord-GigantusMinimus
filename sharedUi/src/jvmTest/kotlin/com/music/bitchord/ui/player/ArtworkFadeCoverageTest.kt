package com.music.bitchord.ui.player

import org.junit.Assert.assertTrue
import org.junit.Test

class ArtworkFadeCoverageTest {

    @Test
    fun artworkFadeProvidesSubtleDissolveIntoBackdrop() {
        assertTrue("Fade should gently dissolve the lower 30–45% of the cover", HERO_FADE_FRACTION in 0.30f..0.45f)
        assertTrue("Compact banner fades no more than the standard one", COMPACT_HERO_FADE_FRACTION <= HERO_FADE_FRACTION)
        assertTrue("Compact banner still feathers its foot", COMPACT_HERO_FADE_FRACTION > 0f)
        assertTrue("Portrait 3:4 canvas fade should gently dissolve 35–48%", PORTRAIT_TRIMMED_FADE_FRACTION in 0.35f..0.48f)
        assertTrue("Compact portrait canvas fades no more than standard", COMPACT_PORTRAIT_TRIMMED_FADE_FRACTION <= PORTRAIT_TRIMMED_FADE_FRACTION)
    }

    @Test
    fun artworkMeshLightnessBoundsKeepBrightCoversLuminousAndDarkCoversDark() {
        assertTrue("Mesh ceiling should stay luminous for bright covers", MESH_CEILING in 0.50f..0.65f)
        assertTrue("Mesh floor should keep dark covers dark", MESH_FLOOR in 0.03f..0.08f)
        assertTrue("Mesh ceiling must exceed floor", MESH_CEILING > MESH_FLOOR)
    }
}
