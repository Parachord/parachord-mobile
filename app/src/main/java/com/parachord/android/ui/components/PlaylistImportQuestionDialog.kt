package com.parachord.android.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.parachord.android.ui.theme.FillAccent
import com.parachord.shared.playlist.PlaylistImportQuestion
import com.parachord.shared.playlist.PlaylistUpdateMode

/**
 * The question asked before a playlist link is imported (#689, desktop's
 * `PlaylistUpdateDialog`): keep it updated from the link, or a snapshot. The
 * words and choices are the shared [PlaylistImportQuestion]; with no choices
 * it's a plain confirmation (a `parachord://import` link to a playlist already
 * imported). [onImport] gets the picked mode, null for a confirmation;
 * [onCancel] imports nothing. iOS asks the same question in `RootView`'s import alert.
 */
@Composable
fun PlaylistImportQuestionDialog(
    question: PlaylistImportQuestion,
    onImport: (PlaylistUpdateMode?) -> Unit,
    onCancel: () -> Unit,
) {
    var mode by remember(question) { mutableStateOf(question.options.firstOrNull()?.mode) }
    AlertDialog(
        onDismissRequest = onCancel,
        containerColor = ModalBg,
        titleContentColor = ModalTextActive,
        textContentColor = ModalTextPrimary,
        title = { Text(question.title) },
        text = {
            Column {
                Text(question.description)
                if (question.options.isNotEmpty()) {
                    Spacer(Modifier.height(12.dp))
                    Column(Modifier.selectableGroup()) {
                        question.options.forEach { option ->
                            Row(
                                verticalAlignment = Alignment.Top,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .selectable(
                                        selected = mode == option.mode,
                                        onClick = { mode = option.mode },
                                        role = Role.RadioButton,
                                    )
                                    .padding(vertical = 4.dp),
                            ) {
                                RadioButton(
                                    selected = mode == option.mode,
                                    onClick = null,
                                    colors = RadioButtonDefaults.colors(selectedColor = FillAccent),
                                    modifier = Modifier.padding(top = 2.dp, end = 8.dp),
                                )
                                Column {
                                    Text(option.label, color = ModalTextPrimary, style = MaterialTheme.typography.bodyLarge)
                                    Text(option.hint, color = ModalTextSecondary, style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onImport(mode) }) { Text(question.confirmLabel, color = ModalTextActive) }
        },
        dismissButton = {
            TextButton(onClick = onCancel) { Text(question.cancelLabel, color = ModalTextPrimary) }
        },
    )
}
