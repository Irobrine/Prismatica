package desktop.ui.settings.pages

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.prism.music.R
import com.prism.music.data.looks.LookLabels
import com.prism.music.tr
import desktop.data.backup.BackupPart
import desktop.data.backup.PhoneTransferOutcome
import desktop.data.backup.PhoneTransferProgress
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * What Settings → Backup & about's Backup rows do (desktop.data.backup), as plain calls so tests can stand in for them.
 * [export], [estimate], [partsOf] and [stage] block (run off the UI thread); [restart] quits Prism so the staged restore
 * goes in place at the next start (and starts it again where it can: [canRelaunch]).
 */
class BackupActions(
    val export: (File, Set<BackupPart>) -> Unit,
    val estimate: (Set<BackupPart>) -> Long,
    val partsOf: (File) -> Set<BackupPart>,
    val stage: (File) -> Unit,
    val restart: () -> Unit,
    val canRelaunch: Boolean,
    val pickSave: (String) -> File? = ::saveBackupFile,
    val pickOpen: () -> File? = ::openBackupFile,
    val io: CoroutineDispatcher = Dispatchers.IO,
    /** Whether the picked backup is password-sealed (a phone backup with Accounts always is). */
    val isEncrypted: (File) -> Boolean = { false },
    /** The phone's backup reader with a password (null: none needed). */
    val partsOfPassword: (File, CharArray?) -> Set<BackupPart> = { f, _ -> partsOf(f) },
    /** The phone's restore with a password (null: none needed). */
    val stagePassword: (File, CharArray?) -> Unit = { f, _ -> stage(f) },
    /** Transfer everything compatible from a USB-connected phone; null hides the row. Blocks (run off the UI thread). */
    val transferFromPhone: (((PhoneTransferProgress) -> Unit) -> PhoneTransferOutcome)? = null,
)

/** The desktop's words for backing up (phone strings where they fit, else `d_` ones). */
object BackupWords {
    /** The parts a computer backs up (downloads stay on the phone), in the phone's order. */
    val PARTS = listOf(
        BackupPart.SETTINGS, BackupPart.LIBRARY, BackupPart.HISTORY, BackupPart.SCANS, BackupPart.ACCOUNTS, BackupPart.VOCAL_STEMS,
    )
    /** The parts a restore can bring: a phone backup's finished downloads are copied into this computer's downloads. */
    val RESTORE_PARTS = listOf(
        BackupPart.SETTINGS, BackupPart.LIBRARY, BackupPart.HISTORY, BackupPart.SCANS, BackupPart.ACCOUNTS,
        BackupPart.DOWNLOADS, BackupPart.VOCAL_STEMS,
    )
    /** Ticked by default: the phone's own defaults (accounts and the large vocal stems are opt-in). */
    val DEFAULT_PARTS = setOf(BackupPart.SETTINGS, BackupPart.LIBRARY, BackupPart.HISTORY, BackupPart.ACCOUNTS)

    fun label(p: BackupPart): String = when (p) {
        BackupPart.SETTINGS -> tr(R.string.settings_looks)
        BackupPart.LIBRARY -> tr(R.string.library)
        BackupPart.HISTORY -> tr(R.string.listening_history_replay)
        BackupPart.SCANS -> tr(R.string.backup_scan_results)
        BackupPart.ACCOUNTS -> tr(R.string.accounts)
        BackupPart.DOWNLOADS -> tr(R.string.downloaded_songs)
        BackupPart.VOCAL_STEMS -> tr(R.string.backup_vocal_stems)
    }

    fun detail(p: BackupPart): String = when (p) {
        BackupPart.SETTINGS -> tr(R.string.everything_you_ve_set_your_looks)
        BackupPart.LIBRARY -> tr(R.string.d_backup_library_detail)
        BackupPart.HISTORY -> tr(R.string.what_you_ve_played_likes_replay)
        BackupPart.SCANS -> tr(R.string.backup_scan_results_detail)
        BackupPart.ACCOUNTS -> tr(R.string.your_youtube_music_sign_in_and)
        BackupPart.DOWNLOADS -> tr(R.string.the_audio_itself_otherwise_they_re)
        BackupPart.VOCAL_STEMS -> tr(R.string.backup_vocal_stems_detail)
    }

    /** Shown at the top after a start where a picked restore couldn't be put in place. */
    val RESTORE_UNDONE: String get() = tr(R.string.d_restore_undone)

    fun sizeText(bytes: Long) = when {
        bytes >= 1_073_741_824L -> tr(R.string.t_1f_gb).format(bytes / 1_073_741_824.0)
        else -> tr(R.string.t_0f_mb).format(maxOf(bytes, 1_048_576L) / 1_048_576.0)
    }

    /** "Prism backup 2026-12-12.zip" (the phone's name). */
    fun fileName(): String =
        tr(R.string.prism_backup) + java.text.SimpleDateFormat(tr(R.string.yyyy_mm_dd), java.util.Locale.US).format(java.util.Date()) + ".zip"
}

/** Tags for tests. */
object BackupTags {
    const val BACK_UP = "backup_back_up"
    const val RESTORE = "backup_restore"
    const val TRANSFER = "backup_transfer_from_phone"
    const val PICK_DIALOG = "backup_pick"
    const val CHOOSE_WHERE = "backup_choose_where"
    const val CONFIRM = "backup_confirm_restore"
    const val TRANSFER_ASK = "backup_transfer_ask"
    const val TRANSFER_CONFIRM = "backup_transfer_confirm"
    const val TRANSFER_PROGRESS = "backup_transfer_progress"
    const val MESSAGE = "backup_message"
    const val OK = "backup_ok"
    const val WORKING = "backup_working"
    const val PASSWORD = "backup_password"
    const val PASSWORD_FIELD = "backup_password_field"
    fun part(p: BackupPart) = "backup_part_${p.name.lowercase()}"
}

private sealed interface BackupStep {
    data object Idle : BackupStep
    data class Picking(val parts: Set<BackupPart>) : BackupStep
    data class Working(val text: String, val transfer: Boolean = false) : BackupStep
    data class AskPassword(val file: File) : BackupStep
    data class ConfirmRestore(val file: File, val parts: Set<BackupPart>, val password: CharArray?) : BackupStep
    data object ConfirmTransfer : BackupStep
    data class Message(val text: String, val then: (() -> Unit)? = null) : BackupStep
}

/** The two flows and their dialogs: [backUp] and [restore] start them; [Dialogs] draws whichever is open. */
class BackupFlows internal constructor(private val actions: BackupActions, private val launch: (suspend () -> Unit) -> Unit) {
    private var step by mutableStateOf<BackupStep>(BackupStep.Idle)
    private val transferProgress = MutableStateFlow<PhoneTransferProgress?>(null)

    /** Whether this build can transfer from a phone over USB. */
    val transferAvailable: Boolean get() = actions.transferFromPhone != null

    /** Back up: pick the parts, then where to save the file. */
    fun backUp() { step = BackupStep.Picking(BackupWords.DEFAULT_PARTS) }

    /** Restore: pick a backup, see what it holds, confirm; Prism then restarts with it. */
    fun restore() {
        val file = actions.pickOpen() ?: return
        if (actions.isEncrypted(file)) { step = BackupStep.AskPassword(file); return }
        readParts(file, null)
    }

    /** Transfer from a USB-connected phone: confirm, sync the changed entries, then restart into them. */
    fun transferFromPhone() {
        if (actions.transferFromPhone == null) return
        step = BackupStep.ConfirmTransfer
    }

    private fun runTransfer() {
        val transfer = actions.transferFromPhone ?: return
        transferProgress.value = null
        step = BackupStep.Working(tr(R.string.d_transfer_working), transfer = true)
        launch {
            val r = runCatching { withContext(actions.io) { transfer { p -> transferProgress.value = p } } }
            transferProgress.value = null
            val e = r.exceptionOrNull()
            step = when {
                e != null -> BackupStep.Message(tr(R.string.d_transfer_failed, e.message ?: tr(R.string.d_transfer_bad_data)))
                r.getOrNull() == PhoneTransferOutcome.UpToDate -> BackupStep.Message(tr(R.string.d_transfer_up_to_date))
                actions.canRelaunch -> { actions.restart(); BackupStep.Working(tr(R.string.restoring)) }
                else -> BackupStep.Message(tr(R.string.d_restore_open_again), then = actions.restart)
            }
        }
    }

    private fun readParts(file: File, password: CharArray?) {
        step = BackupStep.Working(tr(R.string.restoring))
        launch {
            step = runCatching { withContext(actions.io) { actions.partsOfPassword(file, password) } }.fold(
                { parts -> BackupStep.ConfirmRestore(file, parts, password) },
                { e -> BackupStep.Message(tr(R.string.couldn_t_restore, e.message ?: tr(R.string.that_file_isn_t_a_prism_2))) },
            )
        }
    }

    private fun save(parts: Set<BackupPart>) {
        val picked = actions.pickSave(BackupWords.fileName())
        if (picked == null) { step = BackupStep.Idle; return }
        val file = if (picked.name.endsWith(".zip", ignoreCase = true)) picked else File(picked.path + ".zip")
        step = BackupStep.Working(tr(R.string.backing_up))
        launch {
            val r = runCatching { withContext(actions.io) { actions.export(file, parts) } }
            step = BackupStep.Message(r.exceptionOrNull()?.let { tr(R.string.backup_failed, it.message ?: it.toString()) } ?: tr(R.string.backed_up))
        }
    }

    private fun confirmRestore(file: File, password: CharArray?) {
        step = BackupStep.Working(tr(R.string.restoring))
        launch {
            val r = runCatching { withContext(actions.io) { actions.stagePassword(file, password) } }
            step = r.exceptionOrNull()?.let { BackupStep.Message(tr(R.string.couldn_t_restore, it.message ?: it.toString())) }
                ?: if (actions.canRelaunch) { actions.restart(); BackupStep.Working(tr(R.string.restoring)) }
                else BackupStep.Message(tr(R.string.d_restore_open_again), then = actions.restart)
        }
    }

    @Composable
    fun Dialogs() {
        when (val s = step) {
            BackupStep.Idle -> Unit
            is BackupStep.Picking -> PickParts(s.parts)
            is BackupStep.Working -> {
                val progress by transferProgress.collectAsState()
                AlertDialog(
                    onDismissRequest = {}, confirmButton = {}, modifier = Modifier.testTag(BackupTags.WORKING),
                    text = {
                        Column {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.5.dp)
                                Spacer(Modifier.width(16.dp))
                                Text(s.text)
                            }
                            val p = progress
                            if (s.transfer && p != null) {
                                val total = maxOf(p.bytesTotal, p.bytesDone)
                                val fraction = if (total > 0) (p.bytesDone.toFloat() / total).coerceIn(0f, 1f) else 0f
                                Spacer(Modifier.height(14.dp))
                                LinearProgressIndicator(
                                    progress = { fraction },
                                    modifier = Modifier.fillMaxWidth().testTag(BackupTags.TRANSFER_PROGRESS),
                                )
                                Spacer(Modifier.height(6.dp))
                                Text(
                                    transferProgressText(p),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                if (p.resumed) {
                                    Text(
                                        tr(R.string.d_transfer_resuming),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    },
                )
            }
            is BackupStep.AskPassword -> {
                var password by remember { mutableStateOf("") }
                AlertDialog(
                    onDismissRequest = { step = BackupStep.Idle },
                    modifier = Modifier.testTag(BackupTags.PASSWORD),
                    title = { Text(tr(R.string.backup_password)) },
                    text = {
                        Column {
                            Text(tr(R.string.backup_password_open), style = MaterialTheme.typography.bodyMedium)
                            Spacer(Modifier.height(8.dp))
                            OutlinedTextField(
                                value = password,
                                onValueChange = { password = it },
                                singleLine = true,
                                visualTransformation = PasswordVisualTransformation(),
                                modifier = Modifier.testTag(BackupTags.PASSWORD_FIELD),
                            )
                        }
                    },
                    confirmButton = {
                        TextButton(onClick = { readParts(s.file, password.toCharArray()) }, modifier = Modifier.testTag(BackupTags.OK)) {
                            Text(tr(R.string.d_ok))
                        }
                    },
                    dismissButton = { TextButton(onClick = { step = BackupStep.Idle }) { Text(tr(R.string.cancel)) } },
                )
            }
            is BackupStep.ConfirmRestore -> AlertDialog(
                onDismissRequest = { step = BackupStep.Idle },
                modifier = Modifier.testTag(BackupTags.CONFIRM),
                title = { Text(tr(R.string.restore_this_backup)) },
                text = { Text(tr(R.string.d_restore_it_holds, LookLabels.listed(BackupWords.RESTORE_PARTS.filter { it in s.parts }.map(BackupWords::label)))) },
                confirmButton = {
                    TextButton(onClick = { confirmRestore(s.file, s.password) }, enabled = s.parts.isNotEmpty(), modifier = Modifier.testTag(BackupTags.OK)) {
                        Text(tr(R.string.restore))
                    }
                },
                dismissButton = { TextButton(onClick = { step = BackupStep.Idle }) { Text(tr(R.string.cancel)) } },
            )
            is BackupStep.ConfirmTransfer -> AlertDialog(
                onDismissRequest = { step = BackupStep.Idle },
                modifier = Modifier.testTag(BackupTags.TRANSFER_ASK),
                title = { Text(tr(R.string.d_transfer_ask_title)) },
                text = { Text(tr(R.string.d_transfer_ask_text)) },
                confirmButton = {
                    TextButton(onClick = { runTransfer() }, modifier = Modifier.testTag(BackupTags.TRANSFER_CONFIRM)) {
                        Text(tr(R.string.d_transfer_button))
                    }
                },
                dismissButton = { TextButton(onClick = { step = BackupStep.Idle }) { Text(tr(R.string.cancel)) } },
            )
            is BackupStep.Message -> AlertDialog(
                onDismissRequest = { step = BackupStep.Idle; s.then?.invoke() },
                modifier = Modifier.testTag(BackupTags.MESSAGE),
                text = { Text(s.text) },
                confirmButton = {
                    TextButton(onClick = { step = BackupStep.Idle; s.then?.invoke() }, modifier = Modifier.testTag(BackupTags.OK)) { Text(tr(R.string.d_ok)) }
                },
            )
        }
    }

    @Composable
    private fun PickParts(parts: Set<BackupPart>) {
        var size by remember { mutableLongStateOf(0L) }
        LaunchedEffect(parts) { size = withContext(actions.io) { runCatching { actions.estimate(parts) }.getOrDefault(0L) } }
        AlertDialog(
            onDismissRequest = { step = BackupStep.Idle },
            modifier = Modifier.testTag(BackupTags.PICK_DIALOG),
            title = { Text(tr(R.string.back_up_prism)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(tr(R.string.pick_what_goes_into_the_file), style = MaterialTheme.typography.bodyMedium)
                    Spacer(Modifier.height(6.dp))
                    BackupWords.PARTS.forEach { part ->
                        fun flip() { step = BackupStep.Picking(if (part in parts) parts - part else parts + part) }
                        Row(
                            Modifier.clickable { flip() }.padding(vertical = 2.dp).testTag(BackupTags.part(part)),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(part in parts, onCheckedChange = { flip() })
                            Column(Modifier.weight(1f).padding(vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(BackupWords.label(part), style = MaterialTheme.typography.bodyLarge)
                                Text(BackupWords.detail(part), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(
                        tr(R.string.about_2, BackupWords.sizeText(size)) + if (BackupPart.ACCOUNTS in parts) tr(R.string.keep_it_private_it_can_sign) else "",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { save(parts) }, enabled = parts.isNotEmpty(), modifier = Modifier.testTag(BackupTags.CHOOSE_WHERE)) {
                    Text(tr(R.string.choose_where))
                }
            },
            dismissButton = { TextButton(onClick = { step = BackupStep.Idle }) { Text(tr(R.string.cancel)) } },
        )
    }
}

private fun transferSize(bytes: Long): String = when {
    bytes >= 1_073_741_824L -> tr(R.string.t_1f_gb).format(bytes / 1_073_741_824.0)
    bytes >= 1_048_576L -> tr(R.string.t_0f_mb).format(bytes / 1_048_576.0)
    else -> tr(R.string.d_transfer_kb).format(bytes / 1024.0)
}

private fun transferProgressText(p: PhoneTransferProgress): String {
    val total = maxOf(p.bytesTotal, p.bytesDone)
    val percent = if (total > 0) ((p.bytesDone * 100) / total).toInt().coerceIn(0, 100) else 0
    return tr(R.string.d_transfer_progress, transferSize(p.bytesDone), transferSize(total), percent)
}

/** The backup flows for a page: kept at the page, not in a row, so a row scrolled away doesn't take its dialog with it. */
@Composable
fun rememberBackupFlows(actions: BackupActions): BackupFlows {
    val scope = rememberCoroutineScope()
    return remember(actions) { BackupFlows(actions) { block -> scope.launch { block() } } }
}

/** Windows' own Save dialog for a backup. Null when the listener cancels. */
fun saveBackupFile(suggested: String): File? = runCatching {
    val dialog = java.awt.FileDialog(null as java.awt.Frame?, tr(R.string.back_up_prism), java.awt.FileDialog.SAVE)
    dialog.file = suggested
    dialog.isVisible = true
    val name = dialog.file ?: return null
    File(dialog.directory, name)
}.getOrNull()

/** Windows' own Open dialog for a backup (a phone's or this computer's). Null when the listener cancels. */
fun openBackupFile(): File? = runCatching {
    val dialog = java.awt.FileDialog(null as java.awt.Frame?, tr(R.string.restore_from_a_backup), java.awt.FileDialog.LOAD)
    dialog.file = "*.zip"
    dialog.isVisible = true
    val name = dialog.file ?: return null
    File(dialog.directory, name)
}.getOrNull()
