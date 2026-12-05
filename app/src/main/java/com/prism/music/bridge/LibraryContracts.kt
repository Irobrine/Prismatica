package com.prism.music.bridge

/*
 * The phone-side contracts the library packages share (docs/pc-library-sync.md, "Work packages"): the sync (package 8)
 * keeps the PC's inventory, render mode (package 10) asks it what it can copy and hears the players' trace. Interfaces
 * only: each package implements its own, and tests use fakes.
 */

/**
 * What the connected PC holds of the library, as its LIB_HAVE pages said (package 8 fills it, package 10 asks it). Any
 * thread. Empty while no PC with [BridgeLink.pcLibrary] is connected, and emptied when its library id changes.
 */
interface PcInventory {
    /** The PC library's id (LIBRARY), or null when none is known. */
    val libraryId: String?

    /** The inventory revision the answers come from (LIBRARY's / LIB_HAVE's); a different one means look again. */
    val revision: Long

    /** The PC holds this form's whole file, checked (LIB_HAVE's audio-complete bit), so a render stream may copy it. */
    fun hasForm(formId: String): Boolean

    /** The PC holds stems for this form (LIB_HAVE's stems bit): Sing can run on the PC for a copy of it. */
    fun stems(formId: String): Boolean

    /** The phone was told (RSTREAM_MISS) it can't copy this form after all: not copied again this session. */
    fun markMissing(formId: String)
}

/**
 * What a player's processor chain tells render mode (docs/pc-library-sync.md, "Render streams"): `RenderTrace` hears
 * this from the last processors that change frame counts (EdgeSilenceProcessor, ShiftProcessor) and the hooks
 * (normalizer, speed and pitch); `BridgeRenderTap` turns it into RSTREAM_PIECE and RSTREAM_FX. Called on the playback
 * thread, in the order the audio flows; frames are pre-Sonic, at the song's rate.
 */
interface RenderSink {
    /** [frames] frames of [mediaId]'s [formId] went on, from [sourceFrame] of the decoded file. */
    fun onRun(mediaId: String, formId: String, sourceFrame: Long, frames: Int)

    /** [frames] frames of silence went on (added by Mix's shift, or nothing to copy). */
    fun onSilence(frames: Int)

    /** An effect changes from the next frame on (positional: the song's gain, speed and pitch). */
    fun onFx(fx: BridgeLibraryProtocol.Fx)

    /** The chain was flushed (a seek, a new output): the frame count starts again from 0. */
    fun onReset()
}
