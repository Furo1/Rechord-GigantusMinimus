package com.music.bitchord.data

import com.music.bitchord.BuildConfig
import java.util.concurrent.atomic.AtomicBoolean

/**
 * When a run of the app is written to disk. The Preview app saves every step. The production app
 * keeps its steps in memory and saves nothing until something goes wrong; from then on the run is
 * saved, with the steps that led up to it.
 */
internal class LogPolicy(private val savesEverything: Boolean) {
    private val troubled = AtomicBoolean()

    /** Something went wrong. */
    fun trouble() = troubled.set(true)

    fun maySave(): Boolean = savesEverything || troubled.get()

    companion object {
        fun ofThisBuild() = LogPolicy(savesEverything = BuildConfig.FLAVOR == "dev")
    }
}
