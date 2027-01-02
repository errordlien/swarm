package app.swarm.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import app.swarm.core.ChatException
import app.swarm.core.FieldKind
import app.swarm.core.Form
import app.swarm.core.FormField

/** What a tool server asks while one of its tools runs. [onDone] gets what was filled in, or null for no. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun FormView(form: Form, onOpen: (String) -> Unit, onDone: (Map<String, List<String>>?) -> Unit) {
    var filled by remember(form) { mutableStateOf(form.start) }
    var problem by remember(form) { mutableStateOf<String?>(null) }
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    Text("${form.from} asks:", style = MaterialTheme.typography.labelMedium, color = quiet)
    if (form.message.isNotBlank()) SelectionContainer { Text(form.message, style = MaterialTheme.typography.bodyMedium) }
    val page = form.url
    if (page != null) {
        Text("It wants you to go to this page. Check the address first. What you do there is between you and that page.", style = MaterialTheme.typography.bodySmall, color = quiet)
        SelectionContainer { Text(page, fontFamily = Look.code, style = MaterialTheme.typography.bodySmall) }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button({ onOpen(page) }) { Text("Open the page") }
            OutlinedButton({ onDone(emptyMap()) }) { Text("Carry on") }
            TextButton({ onDone(null) }) { Text("No") }
        }
        return
    }
    form.fields.forEach { field -> Field(field, filled[field.name].orEmpty()) { filled = filled + (field.name to it); problem = null } }
    if (form.fields.isNotEmpty()) Text("This goes to ${form.from}. Don't put passwords or card numbers here.", style = MaterialTheme.typography.bodySmall, color = quiet)
    problem?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button({
            try {
                form.content(filled)
                onDone(filled)
            } catch (e: ChatException) {
                problem = e.message
            }
        }) { Text(if (form.fields.isEmpty()) "Yes" else "Send") }
        TextButton({ onDone(null) }) { Text("No") }
    }
}

@Composable
private fun Field(field: FormField, now: List<String>, onChange: (List<String>) -> Unit) {
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    val title = field.title + if (field.needed || field.kind == FieldKind.YES_NO) "" else " (optional)"
    when (field.kind) {
        FieldKind.YES_NO -> SwitchRow(title, now.firstOrNull() == "true", field.about.ifBlank { null }) { onChange(listOf(it.toString())) }
        FieldKind.ONE, FieldKind.MANY -> Column(Modifier.fillMaxWidth()) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            if (field.about.isNotBlank()) Text(field.about, style = MaterialTheme.typography.bodySmall, color = quiet)
            Column(Modifier.fillMaxWidth().heightIn(max = 260.dp).verticalScroll(rememberScrollState())) {
                field.options.forEach { option ->
                    val on = option.value in now
                    val press = if (field.kind == FieldKind.MANY) Modifier.toggleable(on, role = Role.Checkbox) { onChange(if (it) now + option.value else now - option.value) }
                    else Modifier.selectable(on, role = Role.RadioButton) { onChange(if (on && !field.needed) emptyList() else listOf(option.value)) }
                    Row(Modifier.fillMaxWidth().then(press).padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        if (field.kind == FieldKind.MANY) Checkbox(on, null) else RadioButton(on, null)
                        Text(option.title, style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        }
        else -> OutlinedTextField(
            now.firstOrNull().orEmpty(), { onChange(if (it.isEmpty()) emptyList() else listOf(it)) }, Modifier.fillMaxWidth(), label = { Text(title) },
            singleLine = field.kind != FieldKind.TEXT, maxLines = 6,
            placeholder = when (field.kind) { FieldKind.DATE -> "2026-12-31"; FieldKind.TIME -> "2026-12-31T09:00:00+10:00"; FieldKind.LINK -> "https://example.com"; else -> null }?.let { { Text(it) } },
            supportingText = field.about.ifBlank { null }?.let { { Text(it) } },
            keyboardOptions = KeyboardOptions(
                autoCorrectEnabled = field.kind == FieldKind.TEXT,
                keyboardType = when (field.kind) { FieldKind.EMAIL -> KeyboardType.Email; FieldKind.LINK -> KeyboardType.Uri; FieldKind.NUMBER, FieldKind.WHOLE -> KeyboardType.Decimal; else -> KeyboardType.Text },
            ),
        )
    }
}
