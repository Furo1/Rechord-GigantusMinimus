package com.music.bitchord.playback.audio.bitperfect

/**
 * Looks for another app's music while a DAC is held through a pause. A sink that has let its
 * stream go no longer looks for itself, so without this an app that starts later would play
 * without the DAC.
 */
internal class DacHoldWatch(
    /** Starts telling of every change in what the phone plays; returns how to stop that. */
    private val follow: (onChange: () -> Unit) -> (() -> Unit),
    private val later: (delayMs: Long, task: () -> Unit) -> Unit,
    private val taken: () -> Boolean,
    private val release: () -> Unit,
) {
    private var stopFollowing: (() -> Unit)? = null
    private var epoch = 0

    val watching: Boolean @Synchronized get() = stopFollowing != null

    @Synchronized
    fun start() {
        if (stopFollowing != null) return
        val mine = ++epoch
        stopFollowing = follow { look(mine) }
        // What already plays changes nothing more, so nothing would tell of it.
        look(mine)
    }

    @Synchronized
    fun stop() {
        epoch++
        stopFollowing?.invoke()
        stopFollowing = null
    }

    @Synchronized
    private fun isCurrent(watch: Int) = watch == epoch && stopFollowing != null

    /** Android tells of a player before its sound is known, and a short sound is not worth the DAC. */
    private fun look(watch: Int) {
        for (delay in LOOKS_MS) {
            later(delay) { if (isCurrent(watch) && taken()) release() }
        }
    }

    companion object {
        /** The first is the time an idle DAC is given up after; the second is for an app that starts slowly. */
        val LOOKS_MS = listOf(BitPerfectAudioSink.FOCUS_RELEASE_MS, 2_000L)
    }
}
