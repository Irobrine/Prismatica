package com.prism.music.data.local

import android.content.Context
import android.os.Build
import android.provider.MediaStore

/**
 * Where Android's media index of shared storage is at, so a scan of the phone's music files can be skipped when nothing
 * in it has changed since the last one. Android tells a watcher only that "something changed" under the music files,
 * and does so for a play count or a cover as much as for a new album: each said so used to mean a whole new scan.
 */
internal object MediaGeneration {
    /**
     * The index's version and generation (each change to it raises the generation; a new version means it was rebuilt)
     * and the storage mounted, which a memory card coming or going changes without new rows. Null below Android 11,
     * which can't say, or when it won't: a scan then always runs.
     */
    fun of(context: Context): String? {
        if (Build.VERSION.SDK_INT < 30) return null
        return runCatching {
            val volume = MediaStore.VOLUME_EXTERNAL
            val volumes = MediaStore.getExternalVolumeNames(context).sorted().joinToString(",")
            "${MediaStore.getVersion(context, volume)}:${MediaStore.getGeneration(context, volume)}:$volumes"
        }.getOrNull()
    }
}
