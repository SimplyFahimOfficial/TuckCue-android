package dev.tuckcue.app.ui

import android.app.TimePickerDialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.provider.CalendarContract
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import dev.tuckcue.app.storage.Fact
import dev.tuckcue.app.storage.FactState
import dev.tuckcue.app.storage.FactType
import java.math.BigDecimal
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

private val clock = DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT)

fun formatMinutes(minutes: Int): String = LocalTime.of(minutes / 60, minutes % 60).format(clock)

private fun label(type: FactType) = when (type) {
    FactType.DATE -> "Date"
    FactType.AMOUNT -> "Amount"
    FactType.TIME -> "Time"
    FactType.EMAIL -> "Email"
    FactType.PHONE -> "Phone"
    FactType.ADDRESS -> "Address"
    FactType.ACTION -> "Suggestion"
}

private fun money(minor: Long) = if (minor == 0L) "0" else BigDecimal.valueOf(minor, 2).stripTrailingZeros().toPlainString()

private fun shown(fact: Fact) = when (fact.type) {
    FactType.DATE -> formatDay(fact.value)
    FactType.AMOUNT -> "${money(fact.value)} ${fact.currency.orEmpty()}"
    FactType.TIME -> formatMinutes(fact.value.toInt())
    else -> fact.text
}

/**
 * Hands an event to the owner's calendar app, which shows it for confirmation. Nothing is written by
 * TuckCue, and it needs no calendar permission.
 */
fun addToCalendar(context: Context, title: String, day: Long, minutes: Int? = null) {
    val date = LocalDate.ofEpochDay(day)
    val intent = Intent(Intent.ACTION_INSERT, CalendarContract.Events.CONTENT_URI).putExtra(CalendarContract.Events.TITLE, title)
    if (minutes == null) {
        // All-day events are stored as midnight UTC.
        intent.putExtra(CalendarContract.EXTRA_EVENT_ALL_DAY, true)
            .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, date.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli())
    } else {
        intent.putExtra(
            CalendarContract.EXTRA_EVENT_BEGIN_TIME,
            date.atTime(minutes / 60, minutes % 60).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli(),
        )
    }
    try {
        context.startActivity(intent)
    } catch (_: ActivityNotFoundException) {
        Toast.makeText(context, "No calendar app is installed.", Toast.LENGTH_LONG).show()
    }
}

/** What was read from the item, each with the words it came from, and ways to correct it. */
@Composable
fun FoundSection(viewModel: MainViewModel, facts: List<Fact>, editable: Boolean) {
    val shownFacts = facts.filter { it.type != FactType.ACTION }
    if (shownFacts.isEmpty()) return
    val context = LocalContext.current
    var editing by rememberSaveable { mutableStateOf<Long?>(null) }
    var all by rememberSaveable { mutableStateOf(false) }
    SectionHeader("Found in this item")
    shownFacts.take(if (all) 200 else 6).forEach { fact ->
        Panel(onClick = null) {
            Column(Modifier.padding(Space.m)) {
                Text(
                    label(fact.type) + when {
                        fact.state == FactState.CORRECTED -> " · corrected by you"
                        fact.low -> " · uncertain, check it"
                        else -> ""
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
                SelectionContainer { Text(shown(fact), style = MaterialTheme.typography.titleMedium) }
                Text("“${fact.quote}”", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 3)
                if (editable) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                        TextButton(onClick = {
                            when (fact.type) {
                                FactType.DATE -> pickDate(context, LocalDate.ofEpochDay(fact.value)) {
                                    viewModel.correct(fact, it.toEpochDay(), fact.text)
                                }
                                FactType.TIME -> TimePickerDialog(
                                    context, { _, hour, minute -> viewModel.correct(fact, (hour * 60 + minute).toLong(), fact.text) },
                                    fact.value.toInt() / 60, fact.value.toInt() % 60, android.text.format.DateFormat.is24HourFormat(context),
                                ).show()
                                else -> editing = fact.id
                            }
                        }) { Text("Correct") }
                        TextButton(onClick = { viewModel.dismiss(fact.id) }) { Text("Not right, remove") }
                    }
                }
            }
        }
    }
    if (shownFacts.size > 6) TextButton(onClick = { all = !all }) { Text(if (all) "Show fewer" else "Show all ${shownFacts.size}") }
    shownFacts.find { it.id == editing }?.let { fact ->
        val amount = fact.type == FactType.AMOUNT
        TextDialog(
            "Correct ${label(fact.type).lowercase()}", if (amount) money(fact.value) else fact.text, onDismiss = { editing = null },
            keyboard = if (amount) KeyboardType.Decimal else KeyboardType.Text,
        ) { text ->
            val minor = if (amount) text.replace(",", "").toBigDecimalOrNull()?.movePointRight(2)?.toLong() else 0L
            if (minor != null) viewModel.correct(fact, minor, if (amount) text else text)
        }
    }
}

@Composable
fun TextDialog(
    title: String,
    initial: String,
    onDismiss: () -> Unit,
    keyboard: KeyboardType = KeyboardType.Text,
    onConfirm: (String) -> Unit,
) {
    var text by rememberSaveable { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { OutlinedTextField(text, { text = it }, Modifier.fillMaxWidth(), keyboardOptions = KeyboardOptions(keyboardType = keyboard)) },
        confirmButton = { TextButton(onClick = { onDismiss(); onConfirm(text) }) { Text("Save") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
