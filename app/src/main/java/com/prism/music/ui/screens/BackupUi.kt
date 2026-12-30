package com.prism.music.ui.screens

import com.prism.music.R
import com.prism.music.tr
import com.prism.music.ui.components.PrismButton
import com.prism.music.ui.components.PrismOutlinedButton
import com.prism.music.ui.components.PrismTextButton
import com.prism.music.ui.components.PrismTextField
import com.prism.music.ui.theme.PrismIcons
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.prism.music.ui.theme.LocalContainer
import com.prism.music.data.BackupJob
import kotlinx.coroutines.launch
import java.io.File

private fun backupName() = tr(R.string.prism_backup) + java.text.SimpleDateFormat(tr(R.string.yyyy_mm_dd), java.util.Locale.US).format(java.util.Date()) + ".zip"

private fun sizeText(bytes: Long) = BackupJob.sizeText(bytes)

/**
 * Backing up: asks whether the downloaded audio goes in too, then where to save the file.
 * [onDone] gets whether the backup was written.
 */
@Composable
fun rememberBackupFlow(onDone: (Boolean) -> Unit = {}): () -> Unit {
    val c = LocalContainer.current
    val context = LocalContext.current
    var asking by remember { mutableStateOf(false) }
    // What goes in (#149): looks, library and history by default; the downloaded audio, Sing full vocals and the
    // sign-in are opt-in (the sign-in because it's a key to the account, not just to Prism).
    var parts by remember {
        mutableStateOf(
            com.prism.music.data.BackupPart.entries.toSet() - setOf(
                com.prism.music.data.BackupPart.DOWNLOADS,
                com.prism.music.data.BackupPart.VOCAL_STEMS,
                com.prism.music.data.BackupPart.ACCOUNTS,
            ),
        )
    }
    var password by remember { mutableStateOf("") }
    var passwordAgain by remember { mutableStateOf("") }
    var askingPassword by remember { mutableStateOf(false) }
    // Closing without backing up goes back to the safe default (no sign-in, no downloads, no vocal stems).
    fun resetChoices() {
        parts = com.prism.music.data.BackupPart.entries.toSet() - setOf(
            com.prism.music.data.BackupPart.DOWNLOADS,
            com.prism.music.data.BackupPart.VOCAL_STEMS,
            com.prism.music.data.BackupPart.ACCOUNTS,
        )
        password = ""
        passwordAgain = ""
        askingPassword = false
    }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri == null) { onDone(false); return@rememberLauncherForActivityResult }
        // In the background, as the scans are: its row and a notification say how far it is, and how it went.
        val started = c.backupJob.backUp(uri, parts, password.toCharArray().takeIf { password.isNotEmpty() }, onDone)
        password = ""
        passwordAgain = ""
        if (!started) {
            Toast.makeText(context, tr(R.string.backup_busy), Toast.LENGTH_SHORT).show()
            onDone(false)
        }
    }
    if (asking) {
        var size by remember { mutableLongStateOf(0L) }
        LaunchedEffect(parts) { size = c.backup.estimate(parts) }
        AlertDialog(
            onDismissRequest = { asking = false; resetChoices() },
            title = { Text(tr(R.string.back_up_prism)) },
            text = {
                Column {
                    Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                        Text(tr(R.string.pick_what_goes_into_the_file), style = MaterialTheme.typography.bodyMedium)
                        Spacer(Modifier.height(6.dp))
                        com.prism.music.data.BackupPart.entries.forEach { part ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                PrismCheck(part in parts, label = part.label) { on -> parts = if (on) parts + part else parts - part }
                                Column(Modifier.weight(1f).padding(vertical = 6.dp)) {
                                    Text(part.label, style = MaterialTheme.typography.bodyLarge)
                                    Text(part.detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                        Text(
                            tr(R.string.about_2, sizeText(size)) + if (com.prism.music.data.BackupPart.ACCOUNTS in parts) tr(R.string.keep_it_private_it_can_sign) else "",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (password.isEmpty()) {
                        PrismTextButton(onClick = { askingPassword = true }, Modifier.padding(top = 4.dp)) { Text(tr(R.string.backup_password)) }
                        if (com.prism.music.data.BackupPart.ACCOUNTS in parts) {
                            Text(
                                tr(R.string.backup_accounts_need_password),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier.padding(top = 2.dp),
                            )
                        }
                    } else {
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(top = 4.dp)) {
                            Column(Modifier.weight(1f)) {
                                Text(tr(R.string.backup_password_set), style = MaterialTheme.typography.bodyMedium)
                                Text(tr(R.string.backup_password_note), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            PrismTextButton(onClick = { password = ""; passwordAgain = "" }) { Text(tr(R.string.remove)) }
                        }
                    }
                }
            },
            confirmButton = { PrismTextButton(onClick = { asking = false; save.launch(backupName()) }, enabled = parts.isNotEmpty() && (password.isEmpty() || password == passwordAgain) && (com.prism.music.data.BackupPart.ACCOUNTS !in parts || password.isNotEmpty())) { Text(tr(R.string.choose_where)) } },
            dismissButton = { PrismTextButton(onClick = { asking = false; resetChoices() }) { Text(tr(R.string.cancel)) } },
        )
        if (askingPassword) {
            AlertDialog(
                onDismissRequest = { askingPassword = false },
                title = { Text(tr(R.string.backup_password)) },
                text = {
                    Column {
                        PrismTextField(
                            value = password,
                            onValueChange = { password = it.take(128) },
                            placeholder = { Text(tr(R.string.backup_password)) },
                            visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Spacer(Modifier.height(8.dp))
                        PrismTextField(
                            value = passwordAgain,
                            onValueChange = { passwordAgain = it.take(128) },
                            placeholder = { Text(tr(R.string.backup_password_again)) },
                            isError = passwordAgain.isNotEmpty() && passwordAgain != password,
                            visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        if (passwordAgain.isNotEmpty() && passwordAgain != password) {
                            Text(
                                tr(R.string.backup_password_mismatch),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier.padding(top = 6.dp),
                            )
                        }
                        Text(
                            tr(R.string.backup_password_note),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 10.dp),
                        )
                    }
                },
                confirmButton = {
                    PrismTextButton(
                        enabled = password.isNotEmpty() && password == passwordAgain,
                        onClick = { askingPassword = false },
                    ) { Text(tr(R.string.done)) }
                },
                dismissButton = { PrismTextButton(onClick = { password = ""; passwordAgain = ""; askingPassword = false }) { Text(tr(R.string.cancel)) } },
            )
        }
    }
    return { asking = true }
}

/** Restoring: pick a backup, confirm, and Prism restarts with it. */
@Composable
fun rememberRestoreFlow(): () -> Unit {
    val c = LocalContainer.current
    val context = LocalContext.current
    var picked by remember { mutableStateOf<android.net.Uri?>(null) }
    var password by remember { mutableStateOf("") }
    var askingPassword by remember { mutableStateOf(false) }
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { picked = it }
    picked?.let { uri ->
        // What the file holds: only those parts are replaced (#149); the rest stays as it is here.
        val parts by androidx.compose.runtime.produceState<Set<com.prism.music.data.BackupPart>?>(null, uri) { value = c.backup.partsOf(uri) }
        val encrypted by androidx.compose.runtime.produceState<Boolean?>(null, uri) { value = c.backup.isEncrypted(uri) }
        AlertDialog(
            onDismissRequest = { picked = null; password = ""; askingPassword = false },
            title = { Text(tr(R.string.restore_this_backup)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(
                        parts?.let { p ->
                            tr(R.string.it_holds_parts, com.prism.music.data.looks.LookLabels.listed(com.prism.music.data.BackupPart.entries.filter { it in p }.map { it.label }))

                        } ?: tr(R.string.prism_s_library_history_and_settings),
                    )
                    // A protected backup can't show what it holds without its password.
                    if (encrypted == true) {
                        Text(
                            tr(R.string.backup_password_open),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                        if (password.isEmpty()) {
                            PrismTextButton(onClick = { askingPassword = true }, Modifier.padding(top = 4.dp)) { Text(tr(R.string.backup_password)) }
                        } else {
                            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(top = 4.dp)) {
                                Text(tr(R.string.backup_password_set), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                                PrismTextButton(onClick = { password = "" }) { Text(tr(R.string.remove)) }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                PrismTextButton(
                    enabled = encrypted == false || (encrypted == true && password.isNotEmpty()),
                    onClick = {
                        picked = null
                        // In the background; on success Prism restarts into it (when in sight: BackupJob).
                        if (!c.backupJob.restore(uri, password.toCharArray().takeIf { password.isNotEmpty() })) {
                            Toast.makeText(context, tr(R.string.backup_busy), Toast.LENGTH_SHORT).show()
                        }
                        password = ""
                    },
                ) { Text(tr(R.string.restore)) }
            },
            dismissButton = { PrismTextButton(onClick = { picked = null; password = ""; askingPassword = false }) { Text(tr(R.string.cancel)) } },
        )
        if (askingPassword) {
            AlertDialog(
                onDismissRequest = { askingPassword = false },
                title = { Text(tr(R.string.backup_password)) },
                text = {
                    PrismTextField(
                        value = password,
                        onValueChange = { password = it.take(128) },
                        placeholder = { Text(tr(R.string.backup_password)) },
                        visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                },
                confirmButton = {
                    PrismTextButton(enabled = password.isNotEmpty(), onClick = { askingPassword = false }) { Text(tr(R.string.done)) }
                },
                dismissButton = { PrismTextButton(onClick = { password = ""; askingPassword = false }) { Text(tr(R.string.cancel)) } },
            )
        }
    }
    return { open.launch(arrayOf("application/zip", "application/octet-stream", "*/*")) }
}

/**
 * What a [kind] says on its row, as a scan's does: how far one under way is ("Backing up 1.2 GB of 15.8 GB…"), that the
 * last one errored ("Backup errored: …"), or null when there's nothing to say.
 */
@Composable
fun backupStatus(kind: BackupJob.Kind): String? {
    val c = LocalContainer.current
    val progress by c.backupJob.progress.collectAsState()
    val failed by c.backupJob.failed.collectAsState()
    val p = progress
    val f = failed
    return when {
        p != null -> if (p.kind == kind) BackupJob.progressText(p) else null
        f != null && f.kind == kind -> if (kind == BackupJob.Kind.BACKUP) tr(R.string.backup_errored_detail, f.message) else tr(R.string.couldn_t_restore, f.message)
        else -> null
    }
}

/** On the welcome screen, for a fresh install coming from a backup. */
@Composable
fun WelcomeRestoreButton() {
    val c = LocalContainer.current
    val restore = rememberRestoreFlow()
    val status = backupStatus(BackupJob.Kind.RESTORE)
    val running by c.backupJob.progress.collectAsState()
    PrismTextButton(onClick = { if (running?.kind == BackupJob.Kind.RESTORE) c.backupJob.stop() else restore() }, Modifier.fillMaxWidth()) {
        Text(status ?: tr(R.string.restore_from_a_backup), color = Color.White.copy(alpha = 0.8f))
    }
}

/**
 * The new Prism is signed with a new key, so Android can't install it over this one. Three steps:
 * back up, keep the new Prism somewhere safe, uninstall this one; then open the saved file and restore.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NewSignatureSheet(version: String, apk: File, onDismiss: () -> Unit) {
    val c = LocalContainer.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var backedUp by remember { mutableStateOf(false) }
    var saved by remember { mutableStateOf(false) }
    val backup = rememberBackupFlow { if (it) backedUp = true }
    val saveApk = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/vnd.android.package-archive")) { uri ->
        if (uri != null) scope.launch {
            runCatching { c.updates.saveApk(apk, uri) }
                .onSuccess { saved = true }
                .onFailure { Toast.makeText(context, tr(R.string.couldn_t_save_it, it.message), Toast.LENGTH_LONG).show() }
        }
    }
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.padding(start = 24.dp, end = 24.dp, bottom = 32.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text(tr(R.string.moving_to_prism, version), style = MaterialTheme.typography.titleLarge)
            Text(
                tr(R.string.from_prism_is_signed_with_its_all, version),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            // How far the backup is (it runs in the background), or that it errored, in place of the step's own words.
            Step(1, tr(R.string.back_up), backupStatus(BackupJob.Kind.BACKUP) ?: tr(R.string.save_a_backup_downloads_is_a), backedUp) {
                if (c.backupJob.progress.value?.kind == BackupJob.Kind.BACKUP) c.backupJob.stop() else backup()
            }
            Step(2, tr(R.string.save_the_new_prism), tr(R.string.keep_prism_apk_next_to_it, version), saved) { saveApk.launch(tr(R.string.prism_apk, version)) }
            Step(3, tr(R.string.uninstall_this_prism), tr(R.string.then_open_prism_apk_from_your, version), false, enabled = backedUp && saved) {
                runCatching { context.startActivity(c.updates.uninstallIntent()) }.onFailure {
                    context.startActivity(android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:${context.packageName}")))
                }
            }
            Text(
                tr(R.string.when_the_new_prism_opens_tap),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun Step(n: Int, title: String, detail: String, done: Boolean, enabled: Boolean = true, onClick: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("$n. $title", style = MaterialTheme.typography.titleSmall)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(12.dp))
        if (done) Icon(PrismIcons.Check, tr(R.string.done), tint = MaterialTheme.colorScheme.primary)
        else if (n == 3) PrismButton(onClick = onClick, enabled = enabled) { Text(tr(R.string.uninstall)) }
        else PrismOutlinedButton(onClick = onClick, enabled = enabled) { Text(if (n == 1) tr(R.string.back_up) else tr(R.string.save)) }
    }
}
