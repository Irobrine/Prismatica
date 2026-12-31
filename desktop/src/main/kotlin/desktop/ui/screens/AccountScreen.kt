package desktop.ui.screens

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.prism.music.R
import com.prism.music.tr
import com.prism.music.trp
import com.prism.music.ui.components.Eyebrow
import com.prism.music.ui.components.PrismButton
import com.prism.music.ui.components.PrismOutlinedButton
import com.prism.music.ui.components.PrismTextButton
import com.prism.music.ui.components.glassEdge
import com.prism.music.ui.components.glassFill
import com.prism.music.ui.theme.PrismAvatar
import com.prism.music.ui.theme.PrismIcons
import com.prism.music.ui.theme.PrismTokens
import com.prism.music.ui.theme.drawPrismAvatar
import desktop.data.PrismAccount
import desktop.ui.components.CoverArt
import desktop.ui.theme.PrismDesktopTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.FileDialog
import java.awt.Frame
import java.awt.GraphicsEnvironment
import java.io.File
import java.text.DateFormat
import java.util.Date
import org.jetbrains.skia.Image as SkiaImage

/** Tags for tests. */
object AccountTags {
    const val SCREEN = "screen_account"
    const val BACK = "account_back"
    const val PICTURE = "account_picture"
    const val PHOTOS = "account_photos"
    const val USE_INITIAL = "account_use_initial"
    const val NAME = "account_name"
    const val SAVE = "account_save"
    const val SKIP = "account_skip"
    const val STATS = "account_stats"
    const val BRING = "account_bring"
    const val CLEAR_COPIES = "account_clear_copies"
    const val CLEAR_COPIES_CONFIRM = "account_clear_copies_confirm"
    const val REMOVE = "account_remove"
    const val REMOVE_CONFIRM = "account_remove_confirm"
    const val REMOVE_CANCEL = "account_remove_cancel"
    fun avatar(id: String) = "account_avatar_$id"
}

/** The numbers "On this phone" shows, injected by the desktop wiring (liked songs, playlists, saved albums, stars). */
data class AccountStats(val likedSongs: Int, val playlists: Int, val savedAlbums: Int, val starredArtists: Int)

/** What the copy into Prism came to; null when YouTube Music couldn't be reached. */
fun broughtText(r: PrismAccount.Brought?): String =
    if (r == null) tr(R.string.couldn_t_reach_youtube_music_try)
    else tr(
        R.string.copied_playlists_albums_and_artists,
        trp(R.plurals.n_playlists, r.playlists),
        trp(R.plurals.n_albums, r.albums),
        trp(R.plurals.n_artists, r.artists),
    ) + if (r.failed > 0) trp(R.plurals.n_playlists_couldn_t_be_read, r.failed) else ""

/** Windows' photo picker (AWT FileDialog), guarded for headless runs. Null when cancelled. */
fun pickAccountPicture(): File? {
    if (runCatching { GraphicsEnvironment.isHeadless() }.getOrDefault(true)) return null
    return runCatching {
        val dialog = FileDialog(null as Frame?, tr(R.string.pick_a_picture), FileDialog.LOAD)
        dialog.setFilenameFilter { _, name ->
            name.lowercase().let { n ->
                n.endsWith(".jpg") || n.endsWith(".jpeg") || n.endsWith(".png") || n.endsWith(".webp") ||
                    n.endsWith(".gif") || n.endsWith(".bmp")
            }
        }
        dialog.isVisible = true
        val many = dialog.files
        val picked = if (many != null && many.isNotEmpty()) many.first()
        else dialog.file?.let { if (dialog.directory != null) File(dialog.directory, it) else File(it) }
        picked?.takeIf { it.isFile }
    }.getOrNull()
}

@Composable
private fun FilePicture(file: File, version: Long, modifier: Modifier, description: String?) {
    val bitmap by produceState<ImageBitmap?>(null, file, version) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                if (!file.isFile) return@runCatching null
                SkiaImage.makeFromEncoded(file.readBytes()).use { it.toComposeImageBitmap() }
            }.getOrNull()
        }
    }
    bitmap?.let { Image(it, description, modifier, contentScale = ContentScale.Crop) }
}

/**
 * The listener's picture, wherever Prism shows who they are: their Prism Account's picture, else (signed in) their
 * Google picture, else their initial on glass ringed in split light (with a Prism Account), else a person.
 */
@Composable
fun ProfilePicture(
    account: PrismAccount,
    modifier: Modifier = Modifier,
    description: String = tr(R.string.your_account),
    accountAvatarUrl: String? = null,
    loggedIn: Boolean = false,
) {
    val profile by account.profile.collectAsState()
    ProfilePicture(
        profile = profile,
        pictureFile = account.pictureFile.takeIf { it.isFile },
        modifier = modifier,
        description = description,
        accountAvatarUrl = accountAvatarUrl,
        loggedIn = loggedIn,
    )
}

@Composable
fun ProfilePicture(
    profile: PrismAccount.Profile?,
    pictureFile: File?,
    modifier: Modifier = Modifier,
    description: String = tr(R.string.your_account),
    accountAvatarUrl: String? = null,
    loggedIn: Boolean = false,
) {
    BoxWithConstraints(
        modifier.clip(CircleShape).background(glassFill(1.4f))
            .border(
                if (profile != null) 1.5.dp else 1.dp,
                if (profile != null) PrismTokens.spectrumRing() else glassEdge(),
                CircleShape,
            ),
        contentAlignment = Alignment.Center,
    ) {
        val side = maxWidth
        when {
            profile != null && profile.picture > 0 && pictureFile != null && pictureFile.isFile ->
                FilePicture(pictureFile, profile.picture, Modifier.fillMaxSize(), description)
            profile != null && PrismAvatar.of(profile.avatar) != null -> {
                val a = PrismAvatar.of(profile.avatar)!!
                AvatarArt(a, Modifier.fillMaxSize().clearAndSetSemantics { contentDescription = description })
            }
            profile != null -> Text(
                profile.name.trim().take(1).uppercase(),
                Modifier.clearAndSetSemantics { contentDescription = description },
                color = MaterialTheme.colorScheme.onSurface,
                style = MaterialTheme.typography.titleMedium.copy(fontSize = (side.value * 0.42f).sp, fontWeight = FontWeight.Light),
            )
            loggedIn && !accountAvatarUrl.isNullOrBlank() -> CoverArt(
                thumbnail = accountAvatarUrl, seedKey = accountAvatarUrl, shape = CircleShape,
                modifier = Modifier.fillMaxSize(), contentDescription = description,
            )
            else -> Icon(PrismIcons.Person, description, Modifier.size(side * 0.52f), tint = MaterialTheme.colorScheme.onSurface)
        }
    }
}

/** One of Prism's own profile pictures, drawn at any size (clip it to a circle). */
@Composable
fun AvatarArt(avatar: PrismAvatar, modifier: Modifier = Modifier) {
    Canvas(modifier) { drawPrismAvatar(avatar) }
}

/**
 * Prism's own pictures to pick from, after "Your photos": a row of small discs, the chosen one ringed in split light.
 */
@Composable
fun AvatarPicker(
    selected: String?,
    photoChosen: Boolean,
    onPhotos: () -> Unit,
    onPick: (PrismAvatar) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 20.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.width(64.dp)) {
            Box(
                Modifier.size(56.dp).clip(CircleShape).background(glassFill(1.6f))
                    .border(
                        if (photoChosen) 2.dp else 1.dp,
                        if (photoChosen) PrismTokens.spectrumRing() else glassEdge(),
                        CircleShape,
                    )
                    .clickable(onClickLabel = tr(R.string.pick_a_photo)) { onPhotos() }
                    .testTag(AccountTags.PHOTOS),
                contentAlignment = Alignment.Center,
            ) { Icon(PrismIcons.named("Photo"), null, Modifier.size(24.dp), tint = MaterialTheme.colorScheme.onSurface) }
            Text(
                tr(R.string.photos), style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, modifier = Modifier.padding(top = 4.dp),
            )
        }
        PrismAvatar.entries.forEach { a ->
            val on = a.id == selected
            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.width(64.dp)) {
                Box(
                    Modifier.size(56.dp)
                        .then(if (on) Modifier.border(2.dp, PrismTokens.spectrumRing(), CircleShape).padding(4.dp) else Modifier)
                        .clip(CircleShape).clickable(onClickLabel = a.label) { onPick(a) }
                        .testTag(AccountTags.avatar(a.id)),
                ) { AvatarArt(a, Modifier.fillMaxSize()) }
                Text(
                    a.label, style = MaterialTheme.typography.labelSmall, maxLines = 1,
                    color = if (on) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, modifier = Modifier.padding(top = 4.dp),
                )
            }
        }
    }
}

/**
 * Making or changing the Prism Account (the phone's PrismAccountScreen): a picture and a name, kept on this computer.
 * With [onboarding] it's a step of setting up, with "Skip for now" beside "Make my account". Otherwise it's the
 * account's own page: change it, copy a YouTube Music library into Prism, or remove it (the music stays). Everything
 * outside the account store (stats, bringing the library over, clearing kept copies, removing) is injected.
 */
@Composable
fun PrismAccountScreen(
    account: PrismAccount,
    onboarding: Boolean,
    onDone: () -> Unit,
    modifier: Modifier = Modifier,
    bottomPadding: Dp = 0.dp,
    loggedIn: Boolean = false,
    accountName: String = "",
    accountAvatar: String = "",
    stats: AccountStats? = null,
    keptCopies: Int = 0,
    onBringOver: (suspend (progress: (String) -> Unit) -> PrismAccount.Brought?)? = null,
    onClearKeptCopies: (() -> Int)? = null,
    onDelete: () -> Unit = { account.delete() },
    pickPicture: () -> File? = { pickAccountPicture() },
    onMessage: (String) -> Unit = { android.widget.ToastSink.post(it) },
) {
    val colors = PrismDesktopTheme.colors
    val profile by account.profile.collectAsState()
    val scope = rememberCoroutineScope()
    var name by remember { mutableStateOf(profile?.name ?: accountName.trim()) }
    var removing by remember { mutableStateOf(false) }
    var bringing by remember { mutableStateOf<String?>(null) }
    // A picture picked before the account exists waits until it's made.
    var pendingPicture by remember { mutableStateOf<File?>(null) }
    var pendingAvatar by remember { mutableStateOf<PrismAvatar?>(null) }
    var clearingCopies by remember { mutableStateOf(false) }

    fun choosePicture() {
        val file = pickPicture() ?: return
        if (profile == null) {
            pendingPicture = file
            pendingAvatar = null
        } else scope.launch {
            val ok = withContext(Dispatchers.IO) { account.setPicture(file) }
            if (!ok) onMessage(tr(R.string.couldn_t_use_that_picture))
        }
    }

    fun save() {
        if (name.isBlank()) {
            onMessage(tr(R.string.type_a_name_first))
            return
        }
        val made = account.profile.value == null
        val pending = pendingPicture
        val pendingArt = pendingAvatar
        account.create(name)
        pendingPicture = null
        pendingAvatar = null
        scope.launch {
            if (pending != null) {
                val ok = withContext(Dispatchers.IO) { account.setPicture(pending) }
                if (!ok) onMessage(tr(R.string.couldn_t_use_that_picture))
            }
            if (pendingArt != null) account.setAvatar(pendingArt.id)
            if (made) onMessage(tr(R.string.your_prism_account_is_ready))
            if (made || onboarding) onDone()
        }
    }

    if (removing) AlertDialog(
        onDismissRequest = { removing = false },
        title = { Text(tr(R.string.remove_your_prism_account)) },
        text = { Text(tr(R.string.only_your_name_and_picture_go)) },
        confirmButton = {
            PrismTextButton(
                onClick = { removing = false; onDelete(); onDone() },
                modifier = Modifier.testTag(AccountTags.REMOVE_CONFIRM),
            ) { Text(tr(R.string.remove)) }
        },
        dismissButton = {
            PrismTextButton(
                onClick = { removing = false },
                modifier = Modifier.testTag(AccountTags.REMOVE_CANCEL),
            ) { Text(tr(R.string.keep_it)) }
        },
    )

    if (clearingCopies) AlertDialog(
        onDismissRequest = { clearingCopies = false },
        title = { Text(tr(R.string.clear_kept_copies_title)) },
        text = { Text(tr(R.string.clear_kept_copies_body, trp(R.plurals.n_playlists, keptCopies))) },
        confirmButton = {
            PrismTextButton(
                onClick = {
                    clearingCopies = false
                    val removed = (onClearKeptCopies ?: { account.clearBroughtCopies() })()
                    onMessage(tr(R.string.cleared_kept_copies, trp(R.plurals.n_playlists, removed)))
                },
                modifier = Modifier.testTag(AccountTags.CLEAR_COPIES_CONFIRM),
            ) { Text(tr(R.string.clear_kept_copies), color = MaterialTheme.colorScheme.error) }
        },
        dismissButton = {
            PrismTextButton(onClick = { clearingCopies = false }) { Text(tr(R.string.cancel)) }
        },
    )

    Box(modifier.fillMaxSize().testTag(AccountTags.SCREEN), contentAlignment = Alignment.TopCenter) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = bottomPadding + 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (!onboarding) Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onDone, modifier = Modifier.testTag(AccountTags.BACK)) {
                    Icon(PrismIcons.ArrowBack, tr(R.string.back), Modifier.size(20.dp))
                }
            }
            Column(
                Modifier.widthIn(max = 480.dp).fillMaxWidth().padding(horizontal = 28.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Spacer(Modifier.height(if (onboarding) 48.dp else 8.dp))
                Text(
                    if (profile == null) tr(R.string.your_prism_account) else profile!!.name,
                    style = MaterialTheme.typography.headlineMedium, color = colors.material.onSurface,
                    textAlign = TextAlign.Center,
                )
                Text(
                    tr(R.string.who_you_are_in_prism_kept),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center, modifier = Modifier.padding(top = 8.dp),
                )
                Spacer(Modifier.height(28.dp))
                // The picture: click to pick one.
                Box(
                    Modifier.size(132.dp).clip(CircleShape)
                        .clickable(onClickLabel = tr(R.string.pick_a_picture)) { choosePicture() }
                        .testTag(AccountTags.PICTURE),
                    contentAlignment = Alignment.Center,
                ) {
                    val pending = pendingPicture
                    val pendingArt = pendingAvatar
                    if (pending != null) FilePicture(
                        pending, 0,
                        Modifier.fillMaxSize().clip(CircleShape).border(1.5.dp, PrismTokens.spectrumRing(), CircleShape),
                        tr(R.string.your_picture),
                    )
                    else if (pendingArt != null) AvatarArt(pendingArt, Modifier.fillMaxSize().clip(CircleShape))
                    else if (profile != null) ProfilePicture(
                        profile, account.pictureFile.takeIf { it.isFile }, Modifier.fillMaxSize(),
                        accountAvatarUrl = accountAvatar, loggedIn = loggedIn,
                    )
                    else Box(
                        Modifier.fillMaxSize().clip(CircleShape).background(glassFill(1.4f))
                            .border(1.5.dp, PrismTokens.spectrumRing(), CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (name.isNotBlank()) Text(
                            name.trim().take(1).uppercase(),
                            style = MaterialTheme.typography.displayMedium.copy(fontWeight = FontWeight.Light),
                        ) else Icon(PrismIcons.named("Photo"), null, Modifier.size(40.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                val hasPicture = (profile?.picture ?: 0) > 0 || profile?.avatar != null || pendingPicture != null || pendingAvatar != null
                Row(
                    horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(top = 10.dp, bottom = 8.dp),
                ) {
                    Text(tr(R.string.pick_a_picture), style = MaterialTheme.typography.titleSmall)
                    if (hasPicture) PrismTextButton(
                        onClick = { pendingPicture = null; pendingAvatar = null; if (profile != null) account.clearPicture() },
                        modifier = Modifier.testTag(AccountTags.USE_INITIAL),
                    ) { Text(tr(R.string.use_my_initial)) }
                }
            }
            // Full width, so the row of pictures runs to the screen's edges.
            AvatarPicker(
                selected = pendingAvatar?.id ?: profile?.avatar?.takeIf { pendingPicture == null },
                photoChosen = pendingPicture != null || (pendingAvatar == null && (profile?.picture ?: 0) > 0),
                onPhotos = { choosePicture() },
                onPick = { a ->
                    if (profile == null) {
                        pendingAvatar = a
                        pendingPicture = null
                    } else account.setAvatar(a.id)
                },
            )
            Column(
                Modifier.widthIn(max = 480.dp).fillMaxWidth().padding(horizontal = 28.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Spacer(Modifier.height(18.dp))
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it.take(PrismAccount.MAX_NAME) },
                    modifier = Modifier.fillMaxWidth().testTag(AccountTags.NAME),
                    singleLine = true,
                    label = { Text(tr(R.string.your_name)) },
                )
                Text(
                    tr(R.string.home_greets_you_by_it_blend),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.fillMaxWidth().padding(top = 6.dp, start = 4.dp),
                )
                Spacer(Modifier.height(22.dp))
                val changed = profile == null || name.trim() != profile?.name
                PrismButton(
                    onClick = { save() },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp).testTag(AccountTags.SAVE),
                    enabled = changed || pendingPicture != null || pendingAvatar != null,
                ) { Text(if (profile == null) tr(R.string.make_my_account) else tr(R.string.save)) }
                if (onboarding) PrismTextButton(
                    onClick = onDone,
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp).testTag(AccountTags.SKIP),
                ) { Text(tr(R.string.skip_for_now)) }

                if (profile != null && !onboarding) {
                    Spacer(Modifier.height(32.dp))
                    Column(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(glassFill(1.2f))
                            .padding(18.dp).testTag(AccountTags.STATS),
                    ) {
                        Eyebrow(tr(R.string.on_this_phone))
                        Spacer(Modifier.height(8.dp))
                        if (stats != null) Text(
                            listOf(
                                trp(R.plurals.n_liked_songs, stats.likedSongs),
                                trp(R.plurals.n_playlists, stats.playlists),
                                trp(R.plurals.n_saved_albums, stats.savedAlbums),
                                trp(R.plurals.n_starred_artists, stats.starredArtists),
                            ).joinToString(" · "),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        val bring = onBringOver
                        if (bring != null) {
                            Spacer(Modifier.height(14.dp))
                            Text(tr(R.string.your_youtube_music_library), style = MaterialTheme.typography.titleSmall)
                            Text(
                                tr(R.string.copy_its_playlists_saved_albums_and_all),
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(top = 4.dp, bottom = 10.dp),
                            )
                            val at = profile?.broughtAt ?: 0
                            PrismOutlinedButton(
                                onClick = {
                                    if (bringing != null) return@PrismOutlinedButton
                                    bringing = tr(R.string.starting)
                                    scope.launch {
                                        val r = try {
                                            bring { bringing = it }
                                        } catch (e: CancellationException) {
                                            throw e
                                        } catch (_: Throwable) {
                                            null
                                        }
                                        bringing = null
                                        onMessage(broughtText(r))
                                    }
                                },
                                modifier = Modifier.fillMaxWidth().testTag(AccountTags.BRING),
                                enabled = bringing == null,
                            ) {
                                val now = bringing
                                if (now != null) {
                                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                                    Spacer(Modifier.width(10.dp))
                                    Text(now)
                                } else Text(if (at > 0) tr(R.string.copy_again) else tr(R.string.copy_into_prism))
                            }
                            if (at > 0) Text(
                                tr(R.string.last_copied, DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(at))),
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(top = 6.dp),
                            )
                        }
                        if (keptCopies > 0) PrismTextButton(
                            onClick = { clearingCopies = true },
                            modifier = Modifier.padding(top = 6.dp).testTag(AccountTags.CLEAR_COPIES),
                            enabled = bringing == null,
                        ) { Text(tr(R.string.clear_kept_copies), color = MaterialTheme.colorScheme.error) }
                    }
                    Spacer(Modifier.height(18.dp))
                    PrismTextButton(
                        onClick = { removing = true },
                        modifier = Modifier.testTag(AccountTags.REMOVE),
                    ) { Text(tr(R.string.remove_prism_account), color = MaterialTheme.colorScheme.error) }
                }
            }
        }
    }
}
