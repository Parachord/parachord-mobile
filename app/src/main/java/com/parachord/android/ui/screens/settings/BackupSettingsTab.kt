package com.parachord.android.ui.screens.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.parachord.android.backup.AppRestart
import com.parachord.android.ui.components.SettingsGroupLabel
import com.parachord.shared.backup.BackupCopy
import com.parachord.shared.backup.BackupFormat
import org.koin.androidx.compose.koinViewModel

/**
 * Settings › Backup: one button each way, both through the system file picker
 * (`ActivityResultContracts`), with the passphrase and the confirmation in
 * dialogs. All the words and the rules live in shared code
 * ([BackupCopy], [BackupFormat]); this only draws them.
 */
@Composable
internal fun BackupTab() {
    val viewModel: BackupViewModel = koinViewModel()
    val state by viewModel.state.collectAsState()
    val passphraseRequest by viewModel.awaitingPassphrase.collectAsState()
    val pendingRestore by viewModel.pendingRestore.collectAsState()
    val context = LocalContext.current

    // Backup: the person picks where the file goes, after it's been built.
    val createFile = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument(BackupFormat.MIME_TYPE),
    ) { uri ->
        if (uri == null) viewModel.cancelExportFile()
        else viewModel.writeBackup(context.contentResolver, uri)
    }

    // Restore: the person picks the file; the passphrase comes next.
    val openFile = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) viewModel.chooseRestoreFile(context, uri)
    }

    // The built backup asks the picker for a destination as soon as it's ready.
    // The guard survives an activity recreation, so a rotation while the picker
    // is up doesn't open a second one.
    var pickerLaunched by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    androidx.compose.runtime.LaunchedEffect(state.awaitingExportFile) {
        if (state.awaitingExportFile && !pickerLaunched) {
            pickerLaunched = true
            createFile.launch(viewModel.suggestedFileName())
        }
        if (!state.awaitingExportFile) pickerLaunched = false
    }

    LazyColumn(modifier = Modifier.fillMaxSize()) {
        item { SettingsGroupLabel(BackupCopy.SECTION_TITLE) }
        item {
            Text(
                BackupCopy.SECTION_DETAIL,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
        }
        item {
            Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                Button(
                    onClick = { viewModel.requestBackup() },
                    enabled = !state.busy,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(BackupCopy.BACKUP_BUTTON) }
                Spacer(Modifier.height(6.dp))
                Text(
                    BackupCopy.BACKUP_DETAIL,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        item {
            Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                OutlinedButton(
                    onClick = {
                        viewModel.requestRestore()
                        openFile.launch(arrayOf("*/*"))
                    },
                    enabled = !state.busy,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(BackupCopy.RESTORE_BUTTON) }
                Spacer(Modifier.height(6.dp))
                Text(
                    BackupCopy.RESTORE_DETAIL,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        item {
            Text(
                BackupCopy.PASSPHRASE_NOTE,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            )
        }
        if (state.busy) {
            item {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(28.dp))
                    Spacer(Modifier.height(10.dp))
                    Text(
                        state.progress ?: BackupCopy.WORKING_DETAIL,
                        style = MaterialTheme.typography.bodyMedium,
                        textAlign = TextAlign.Center,
                    )
                    Text(
                        BackupCopy.WORKING_DETAIL,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        state.message?.let { message ->
            item {
                Text(
                    message,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                )
            }
        }
        state.error?.let { error ->
            item {
                Text(
                    error,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                )
            }
        }
    }

    passphraseRequest?.let { request ->
        if (request.forRestore) {
            PassphraseDialog(
                title = BackupCopy.PASSPHRASE_OPEN_TITLE,
                detail = BackupCopy.PASSPHRASE_OPEN_DETAIL,
                confirmLabel = BackupCopy.PASSPHRASE_OPEN_BUTTON,
                confirmMismatch = false,
                error = request.error,
                onDismiss = { viewModel.cancelPassphrase() },
                onConfirm = { viewModel.openBackup(it) },
            )
        } else {
            PassphraseDialog(
                title = BackupCopy.PASSPHRASE_TITLE,
                detail = BackupCopy.PASSPHRASE_DETAIL,
                confirmLabel = BackupCopy.PASSPHRASE_CONTINUE,
                confirmMismatch = true,
                error = null,
                onDismiss = { viewModel.cancelPassphrase() },
                onConfirm = { viewModel.buildBackup(it) },
            )
        }
    }

    pendingRestore?.let { contents ->
        RestoreConfirmDialog(
            body = BackupCopy.confirmBody(contents, madeOn = BackupCopy.madeOn(contents.manifest.createdAt)),
            onDismiss = { viewModel.cancelRestore() },
            onConfirm = { viewModel.restore() },
        )
    }

    if (state.restartNeeded) {
        var restartFailed by remember { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { viewModel.restartLater() },
            title = { Text(BackupCopy.RESTORE_SUCCEEDED) },
            text = {
                Text(
                    if (restartFailed) BackupCopy.RESTART_UNAVAILABLE else BackupCopy.RESTORE_RESTARTING,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    if (!AppRestart.restart(context)) restartFailed = true
                }) { Text("Restart now") }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.restartLater() }) { Text("Later") }
            },
        )
    }
}

@Composable
private fun PassphraseDialog(
    title: String,
    detail: String,
    confirmLabel: String,
    confirmMismatch: Boolean,
    /** Why the previous attempt was refused, if this sheet is a retry. */
    error: String?,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var passphrase by remember { mutableStateOf("") }
    var confirmation by remember { mutableStateOf("") }

    val tooShort = passphrase.isNotEmpty() && !BackupCopy.canUsePassphrase(passphrase)
    val mismatch = confirmMismatch && confirmation.isNotEmpty() && confirmation != passphrase
    val canConfirm = BackupCopy.canUsePassphrase(passphrase) &&
        (!confirmMismatch || confirmation == passphrase)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(detail, style = MaterialTheme.typography.bodySmall)
                if (error != null) {
                    Text(
                        error,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                OutlinedTextField(
                    value = passphrase,
                    onValueChange = { passphrase = it },
                    label = { Text(BackupCopy.PASSPHRASE_FIELD) },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Password,
                        imeAction = if (confirmMismatch) ImeAction.Next else ImeAction.Done,
                    ),
                    isError = tooShort || mismatch,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (confirmMismatch) {
                    OutlinedTextField(
                        value = confirmation,
                        onValueChange = { confirmation = it },
                        label = { Text(BackupCopy.PASSPHRASE_CONFIRM_FIELD) },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Password,
                            imeAction = ImeAction.Done,
                        ),
                        isError = mismatch,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (tooShort) {
                    Text(
                        BackupCopy.PASSPHRASE_TOO_SHORT,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                } else if (mismatch) {
                    Text(
                        BackupCopy.PASSPHRASE_MISMATCH,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(enabled = canConfirm, onClick = { onConfirm(passphrase) }) {
                Text(confirmLabel)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(BackupCopy.CANCEL) }
        },
    )
}

/**
 * The "are you sure" screen. Deliberately blunt: the body is
 * [BackupCopy.confirmBody], which names what's deleted and says it can't be
 * undone, and the confirm button is in the error colour.
 */
@Composable
private fun RestoreConfirmDialog(
    body: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(BackupCopy.CONFIRM_TITLE) },
        text = { Text(body) },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(BackupCopy.CONFIRM_RESTORE, color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(BackupCopy.KEEP_EVERYTHING) }
        },
    )
}
