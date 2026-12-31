package desktop.app

import com.prism.music.R
import com.prism.music.data.PrismLibrary
import com.prism.music.data.SavedAlbum
import com.prism.music.data.innertube.YouTubeMusic
import com.prism.music.data.model.AlbumItem
import com.prism.music.data.model.PlaylistItem
import com.prism.music.data.prefs.SettingsRepository
import com.prism.music.tr
import desktop.data.ArtistPrefs
import desktop.data.FavoriteArtist
import desktop.data.PrismAccount
import desktop.library.OwnLibrary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Wave 5: the Prism Account's "Bring over" (the phone's PrismAccount.bring): copies the signed-in YouTube Music
 * account's playlists into Prism's own playlists, saves its albums in Prism, and reports the followed artists.
 * Mirrors kept by Prism in the YouTube account are left alone, and a playlist copied before is updated in place
 * (not duplicated). Nothing in the account is changed.
 *
 * As on the phone, the account's followed artists are starred in [ArtistPrefs] (only ones not starred already).
 */
internal suspend fun bringYouTubeLibraryOver(
    ytm: YouTubeMusic,
    own: OwnLibrary,
    account: PrismAccount?,
    settings: SettingsRepository,
    mirrorIds: () -> Set<String>,
    progress: (String) -> Unit,
    artistPrefs: ArtistPrefs? = null,
): PrismAccount.Brought = withContext(Dispatchers.IO) {
    if (!settings.current.isLoggedIn) return@withContext PrismAccount.Brought(0, 0, 0, 0)
    val mirrors = runCatching { mirrorIds() }.getOrDefault(emptySet())
    val listsRead = runCatching { ytm.libraryPlaylistsWhole() }
    val lists = listsRead.getOrNull().orEmpty().filterIsInstance<PlaylistItem>()
        .filter {
            !it.isMix && !it.id.startsWith("LM") && !it.id.startsWith("SE") &&
                !PrismLibrary.isPrismList(it.id) && !PrismAccount.isPrismMirror(it.id, null, mirrors)
        }
    var copied = 0
    var failed = 0
    lists.forEachIndexed { i, p ->
        progress(tr(R.string.playlists_of, i + 1, lists.size))
        var whole = true
        val page = runCatching { ytm.playlistAll(p.id, MAX_COPIED) { whole = false } }.getOrNull()
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        if (page == null) {
            failed++
            return@forEachIndexed
        }
        if (PrismAccount.isPrismMirror(p.id, page.description, mirrors)) return@forEachIndexed
        val songs = page.songs.filterNot { it.isLive }
        val existing = account?.profile?.value?.brought?.get(p.id)?.let { own.playlists.list(it) }
        if (existing == null) {
            val id = own.playlists.create(p.title, songs, tr(R.string.from_youtube_music))
            account?.noteBrought(p.id, id)
        } else if (whole || songs.mapTo(HashSet()) { it.id }.containsAll(existing.songs.map { it.id })) {
            own.playlists.rename(existing.id, p.title, existing.description)
            own.playlists.replace(existing.id, songs)
        }
        if (whole) copied++ else failed++
    }
    progress(tr(R.string.albums_and_artists))
    val now = System.currentTimeMillis()
    val albums = runCatching { ytm.libraryAlbums() }.getOrNull().orEmpty().filterIsInstance<AlbumItem>()
        .filterNot { own.playlists.isSaved(it.id) }
    own.playlists.saveAlbums(albums.map { SavedAlbum(it.id, it.title, it.subtitle, it.thumbnail, it.playlistId, now) })
    val followed = runCatching { ytm.librarySubscriptions() }
    kotlinx.coroutines.currentCoroutineContext().ensureActive()
    if (lists.isEmpty() && albums.isEmpty()) followed.getOrThrow()
    val artists = followed.getOrDefault(emptyList())
    val starred = artistPrefs?.favorites?.value?.map { it.id }?.toSet().orEmpty()
    artistPrefs?.star(artists.filter { it.id !in starred }.map { a -> FavoriteArtist(a.id, a.title, a.thumbnail) })
    PrismAccount.Brought(copied, albums.size, artists.size, failed)
}

private const val MAX_COPIED = 10_000

/**
 * Welcome/Set-up's "Restore from a backup": picks a backup file (Windows' Open dialog), asks for the password when the
 * file is sealed, checks it can be read and stages it for the next start; [onStaged] then asks to restart Prism.
 * Runs off the UI thread except the dialogs and callbacks; failures go to [onMessage].
 */
internal fun restoreBackupFromSetup(
    dataDir: java.io.File,
    onStaged: () -> Unit,
    onMessage: (String) -> Unit,
) {
    val file = runCatching { desktop.ui.settings.pages.openBackupFile() }.getOrNull() ?: return
    Thread({
        val result = runCatching {
            val password: CharArray? = if (desktop.data.backup.BackupRestore.isEncrypted(file)) {
                var input: String? = null
                if (!java.awt.GraphicsEnvironment.isHeadless()) {
                    runCatching {
                        javax.swing.SwingUtilities.invokeAndWait {
                            input = javax.swing.JOptionPane.showInputDialog(
                                null,
                                com.prism.music.tr(com.prism.music.R.string.backup_password_open),
                                com.prism.music.tr(com.prism.music.R.string.backup_password),
                                javax.swing.JOptionPane.PLAIN_MESSAGE,
                            )
                        }
                    }
                }
                input?.toCharArray() ?: error(com.prism.music.tr(com.prism.music.R.string.couldn_t_restore, ""))
            } else null
            if (password != null) desktop.data.backup.BackupRestore.partsOf(file, password)
            else desktop.data.backup.BackupRestore.partsOf(file)
            if (password != null) desktop.data.backup.BackupRestore.stage(file, dataDir, password)
            else desktop.data.backup.BackupRestore.stage(file, dataDir)
        }
        result.fold(
            onSuccess = { runCatching { javax.swing.SwingUtilities.invokeLater(onStaged) } },
            onFailure = { e ->
                val words = runCatching {
                    com.prism.music.tr(com.prism.music.R.string.couldn_t_restore, e.message ?: e.javaClass.simpleName)
                }.getOrElse { e.message ?: "Restore failed" }
                runCatching { javax.swing.SwingUtilities.invokeLater { onMessage(words) } }
            },
        )
    }, "prism-setup-restore").apply { isDaemon = true; start() }
}

/** Wave 5 fallback global-hotkey chords used when the optional per-action desktop_hotkey_<id> keys are unset. */
internal val DEFAULT_HOTKEY_CHORDS: Map<String, String?> = mapOf(
    "play_pause" to "Ctrl+Alt+Space",
    "next" to "Ctrl+Alt+Right",
    "previous" to "Ctrl+Alt+Left",
    "like" to "Ctrl+Alt+L",
    "ambient" to "Ctrl+Alt+A",
    "show_hide" to "Ctrl+Alt+Shift+P",
    "mini_player" to "Ctrl+Alt+M",
)

/** Closes the enhancement engine and clears the Sing/Enhance vocal & stem folders under [dataDir]. */
internal fun enhancementClearStems(enhance: desktop.enhance.EnhanceParts, dataDir: java.io.File) {
    runCatching { enhance.engine.close() }
    clearDataFolders(
        dataDir,
        listOf(
            "stems", "stems-quick", "sing/stems", "sing/stems-quick",
            "enhance-vocals", "enhance-instrumentals", "enhance-external",
        ),
    )
}

/**
 * Clears the children of [relative] directories under [dataDir] without following symbolic links and never leaving
 * [dataDir]; missing folders and locked files are skipped. Background helper for storage clears.
 */
internal fun clearDataFolders(dataDir: java.io.File, relative: List<String>) {
    val base = runCatching { dataDir.toPath().toAbsolutePath().normalize().toRealPath() }.getOrNull() ?: return
    for (rel in relative) {
        val dir = runCatching { dataDir.resolve(rel).toPath().toAbsolutePath().normalize() }.getOrNull() ?: continue
        if (!dir.startsWith(base) || !java.nio.file.Files.isDirectory(dir) || java.nio.file.Files.isSymbolicLink(dir)) continue
        runCatching {
            java.nio.file.Files.walkFileTree(dir, object : java.nio.file.SimpleFileVisitor<java.nio.file.Path>() {
                override fun preVisitDirectory(d: java.nio.file.Path, attrs: java.nio.file.attribute.BasicFileAttributes): java.nio.file.FileVisitResult =
                    if (d != dir && (java.nio.file.Files.isSymbolicLink(d) || !java.nio.file.Files.isDirectory(d))) java.nio.file.FileVisitResult.SKIP_SUBTREE else java.nio.file.FileVisitResult.CONTINUE

                override fun visitFile(file: java.nio.file.Path, attrs: java.nio.file.attribute.BasicFileAttributes): java.nio.file.FileVisitResult {
                    if (!java.nio.file.Files.isSymbolicLink(file)) runCatching { java.nio.file.Files.deleteIfExists(file) }
                    return java.nio.file.FileVisitResult.CONTINUE
                }

                override fun postVisitDirectory(d: java.nio.file.Path, exc: java.io.IOException?): java.nio.file.FileVisitResult {
                    if (d != dir && !java.nio.file.Files.isSymbolicLink(d)) runCatching { java.nio.file.Files.deleteIfExists(d) }
                    return java.nio.file.FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(file: java.nio.file.Path, exc: java.io.IOException): java.nio.file.FileVisitResult =
                    java.nio.file.FileVisitResult.CONTINUE
            })
        }
    }
}
