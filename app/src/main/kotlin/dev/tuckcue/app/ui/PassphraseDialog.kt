package dev.tuckcue.app.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import dev.tuckcue.app.storage.Backup

@Composable
fun PassphraseDialog(exporting: Boolean, onDismiss: () -> Unit, onConfirm: (CharArray) -> Unit) {
    var passphrase by remember { mutableStateOf("") }
    var repeated by remember { mutableStateOf("") }

    @Composable
    fun field(value: String, label: String, onChange: (String) -> Unit) = OutlinedTextField(
        value,
        onChange,
        label = { Text(label) },
        singleLine = true,
        visualTransformation = PasswordVisualTransformation(),
        // Password input keeps the keyboard from learning or suggesting it.
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
    )

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (exporting) "Protect this backup" else "Unlock backup") },
        text = {
            Column {
                if (exporting) Text("A forgotten passphrase cannot be recovered. At least ${Backup.MIN_PASSPHRASE} characters.")
                field(passphrase, "Passphrase") { passphrase = it }
                if (exporting) field(repeated, "Repeat passphrase") { repeated = it }
            }
        },
        confirmButton = {
            TextButton(
                enabled = if (exporting) passphrase.length >= Backup.MIN_PASSPHRASE && passphrase == repeated else passphrase.isNotEmpty(),
                onClick = { onConfirm(passphrase.toCharArray()) },
            ) { Text(if (exporting) "Export" else "Restore") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

