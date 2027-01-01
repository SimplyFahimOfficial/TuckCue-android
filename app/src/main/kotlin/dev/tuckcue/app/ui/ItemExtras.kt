package dev.tuckcue.app.ui

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import dev.tuckcue.app.storage.EntryFields
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.Repository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

private const val COVER_EDGE = 720

/** A small JPEG of the chosen picture: upright, and without the location and camera data of the original. */
fun coverPicture(resolver: ContentResolver, uri: Uri): ByteArray {
    val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(resolver, uri)) { decoder, info, _ ->
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        val scale = minOf(1f, COVER_EDGE.toFloat() / maxOf(info.size.width, info.size.height))
        decoder.setTargetSize(
            (info.size.width * scale).toInt().coerceAtLeast(1), (info.size.height * scale).toInt().coerceAtLeast(1),
        )
    }
    return ByteArrayOutputStream().also { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 80, it)) }.toByteArray()
}

/**
 * Shows the cover of an item or collection and lets the owner change it. [save] returns false if that is gone.
 * [picture] is false where the screen already shows it.
 */
@Composable
fun CoverEditor(
    viewModel: MainViewModel,
    cover: String?,
    picture: Boolean = true,
    save: suspend (Repository, ByteArray?) -> Boolean,
) {
    val resolver = LocalContext.current.applicationContext.contentResolver
    fun gone(saved: Boolean) = if (saved) null else "This no longer exists, so the cover was not saved."
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) {
            viewModel.change { repository ->
                val picture = withContext(Dispatchers.IO) { runCatching { coverPicture(resolver, uri) }.getOrNull() }
                if (picture == null) "That picture could not be read." else gone(save(repository, picture))
            }
        }
    }
    if (picture) cover?.let { Preview(it, "image/jpeg", Kind.IMAGE, 0, "the cover") }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
        TextButton(onClick = { pick.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }) {
            Text(if (cover == null) "Add a cover" else "Change cover")
        }
        if (cover != null) TextButton(onClick = { viewModel.change { gone(save(it, null)) } }) { Text("Remove cover") }
    }
}

/** The owner's own name and value pairs. */
@Composable
fun CustomFields(viewModel: MainViewModel, item: Item) {
    /** The field being edited, or an empty name for a new one. */
    var editing by rememberSaveable(item.id) { mutableStateOf<String?>(null) }
    val fields = EntryFields.read(item.custom)
    Section(
        "Custom fields",
        summary = if (fields.isEmpty()) "None" else fields.keys.joinToString(", "),
        initiallyOpen = fields.isNotEmpty(),
        action = { TextButton(onClick = { editing = "" }) { Text("Add field") } },
    ) {
        fields.forEach { (name, value) ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(name, style = MaterialTheme.typography.labelMedium)
                    Text(value, style = MaterialTheme.typography.bodyLarge)
                }
                TextButton(
                    onClick = { editing = name },
                    modifier = Modifier.semantics { contentDescription = "Edit $name" },
                ) { Text("Edit") }
                TextButton(
                    onClick = { viewModel.change { it.setCustom(item.id, name, "") } },
                    modifier = Modifier.semantics { contentDescription = "Remove $name" },
                ) { Text("Remove") }
            }
        }
    }
    editing?.let { original ->
        var name by rememberSaveable(original) { mutableStateOf(original) }
        var value by rememberSaveable(original) { mutableStateOf(fields[original].orEmpty()) }
        FormDialog(
            if (original.isEmpty()) "New field" else "Edit $original",
            "Save",
            // A name already in use would silently replace that field.
            enabled = name.isNotBlank() && value.isNotBlank() && (original.isNotEmpty() || name.trim() !in fields),
            onDismiss = { editing = null },
            onConfirm = { viewModel.change { it.setCustom(item.id, name, value) } },
        ) {
            if (original.isEmpty()) {
                OutlinedTextField(name, { name = it.take(80) }, Modifier.fillMaxWidth(), label = { Text("Name") }, singleLine = true)
            }
            OutlinedTextField(value, { value = it.take(2_000) }, Modifier.fillMaxWidth(), label = { Text("Value") })
        }
    }
}
