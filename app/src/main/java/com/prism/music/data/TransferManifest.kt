package com.prism.music.data

import kotlinx.serialization.Serializable

/**
 * What a phone offers the desktop over USB (`adb shell content read`): the backup entries it can send and a
 * fingerprint for each. The desktop compares this with what it already has and asks only for entries whose
 * fingerprint changed, so a second transfer is a sync rather than a second copy of everything.
 *
 * Shared with the desktop (desktop/build.gradle.kts copies this file into build/shared-src).
 */
@Serializable
data class TransferEntry(
    /** The entry's name inside a Prism backup (`settings.json`, `files/...`, `databases/...`). */
    val name: String,
    /** Its size in bytes when known; -1 for an entry made while exporting (a database snapshot, tags, settings). */
    val size: Long = -1,
    /** Changes whenever the entry's bytes may have changed: file size and time, or the source database's. */
    val sig: String = "",
)

@Serializable
data class TransferManifest(
    val version: Int = VERSION,
    /** The backup parts the phone is willing to send. Never Accounts: sign-ins stay on the phone. */
    val parts: List<String> = emptyList(),
    val entries: List<TransferEntry> = emptyList(),
) {
    companion object {
        /** 2: uncompressed framed stream with per-entry offsets (resume) instead of a zip. */
        const val VERSION = 2
    }
}

/** The wire format of a USB transfer bundle: raw entries, no zip and no compression. */
object TransferWire {
    /** First bytes of every bundle stream. */
    const val MAGIC = "PRISMTR2"
    /** The backup manifest's name inside a bundle (the phone's `prism-backup.json`). */
    const val MANIFEST_ENTRY = "prism-backup.json"
}
