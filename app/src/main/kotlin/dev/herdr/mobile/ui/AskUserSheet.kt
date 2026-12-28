// An agent's questions to its user, as the desktop's herdr-ask-user: a step
// per question, its options and your own words, sent back all at once. One
// sheet over whatever the app shows, on the phone and the tablet alike; its
// state and rules are AskViewModel.kt.

package dev.herdr.mobile.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import herdr.core.SurveyOption
import kotlinx.coroutines.flow.Flow

/** The open question's sheet, if there's one, and what's said once it's gone. Mounted once, over the whole app. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AskUserSheet(vm: AskViewModel) {
    val sheet by vm.sheet.collectAsStateWithLifecycle()
    Notices(vm.notices, "ask-notice")
    val form = sheet?.form ?: return
    ModalBottomSheet(
        onDismissRequest = vm::close,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        // The keyboard is the content's to make room for: its buttons ride on it.
        contentWindowInsets = { WindowInsets.systemBars.only(WindowInsetsSides.Vertical) },
        dragHandle = null,
    ) {
        Column(Modifier.fillMaxHeight().imePadding().testTag("ask-sheet")) {
            Header(form.title, vm::close)
            if (form.steps.size > 1) Tabs(form, vm::select)
            val step = form.step
            if (step == null) Unloaded(form, vm)
            else key(sheet?.target?.question, form.tab) { Question(step, enabled = form.work == null, vm) }
            HorizontalDivider()
            Footer(form, vm)
        }
    }
}

/** What a sheet's state has to say once the sheet is gone, over the whole app. */
@Composable
internal fun Notices(said: Flow<String>, tag: String) {
    val notices = remember { SnackbarHostState() }
    LaunchedEffect(said) { said.collect { notices.showSnackbar(it) } }
    // Above the phone's navigation bar.
    Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).padding(bottom = 80.dp), contentAlignment = Alignment.BottomCenter) {
        SnackbarHost(notices, Modifier.testTag(tag))
    }
}

@Composable
private fun Header(title: String, onClose: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(start = 20.dp, top = 8.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(
            title,
            Modifier.weight(1f),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        IconButton(onClose) { Icon(Lucide.X, "Close", Modifier.size(20.dp)) }
    }
}

/** A step per question: a check once it's answered, else its number. */
@Composable
private fun Tabs(form: AskForm, onSelect: (Int) -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp).selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        form.steps.forEachIndexed { i, step ->
            val name = step.question.header.ifBlank { "Question ${i + 1}" }
            // As tall as a finger, drawn as a small pill.
            Box(
                Modifier.weight(1f).heightIn(min = 48.dp).testTag("ask-tab")
                    .selectable(i == form.tab, role = Role.Tab) { onSelect(i) }
                    .semantics { contentDescription = if (step.filled) "$name, answered" else name },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    "${if (step.filled) "✓" else "${i + 1}"}  $name",
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(6.dp))
                        .background(if (i == form.tab) scheme.secondaryContainer else scheme.surfaceContainerHighest)
                        .padding(horizontal = 8.dp, vertical = 7.dp).clearAndSetSemantics {},
                    style = MaterialTheme.typography.labelMedium,
                    color = if (i == form.tab) scheme.onSecondaryContainer else scheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** Before there's anything to answer: on its way, waiting for its host, or it failed. */
@Composable
private fun ColumnScope.Unloaded(form: AskForm, vm: AskViewModel) {
    Column(
        Modifier.weight(1f).fillMaxWidth().padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // The footer has the error.
        if (form.error == null) {
            if (form.online) CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
            Text(
                if (form.online) "Loading question…" else "Waiting for its host…",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else if (form.online) TextButton(vm::load) { Text("Try again") }
    }
}

@Composable
private fun ColumnScope.Question(step: AskStep, enabled: Boolean, vm: AskViewModel) {
    val q = step.question
    Column(
        Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(Modifier.padding(horizontal = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(q.question, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Medium)
            Text(
                if (q.multiSelect) "Select one or more, or add your own reply." else "Choose one or write your own reply.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        val focus = LocalFocusManager.current
        // The field's own copy: typing mustn't wait for the state to come back around.
        var typed by remember { mutableStateOf(step.text) }
        Column(if (q.multiSelect) Modifier else Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            q.options.forEachIndexed { i, option ->
                Option(option, i in step.selected, q.multiSelect, enabled) {
                    // The keyboard was for your own words.
                    focus.clearFocus()
                    vm.choose(i)
                    if (!q.multiSelect) typed = ""
                }
                if (option.preview.isNotBlank()) Surface(
                    Modifier.fillMaxWidth().padding(start = 12.dp),
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                ) { Markdown(option.preview, Modifier.padding(12.dp)) }
            }
        }
        OutlinedTextField(
            typed,
            {
                typed = it
                vm.type(it)
            },
            Modifier.fillMaxWidth().testTag("ask-reply"),
            enabled = enabled,
            label = { Text("Other / custom reply") },
            isError = step.tooLong,
            supportingText = if (step.tooLong) ({ Text("Maximum $REPLY_LIMIT bytes per custom reply.") }) else null,
            minLines = 1,
            maxLines = 8,
        )
    }
}

@Composable
private fun Option(option: SurveyOption, on: Boolean, multi: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(10.dp)
    Surface(
        Modifier.fillMaxWidth().testTag("ask-option"),
        shape = shape,
        color = if (on) scheme.secondaryContainer else scheme.surfaceContainerHigh,
        border = BorderStroke(1.dp, if (on) scheme.primary else scheme.outlineVariant),
    ) {
        Row(
            Modifier.clip(shape)
                .then(
                    if (multi) Modifier.toggleable(on, enabled, Role.Checkbox) { onClick() }
                    else Modifier.selectable(on, enabled, Role.RadioButton, onClick = onClick),
                )
                .heightIn(min = 52.dp).padding(horizontal = 14.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                if (multi) { if (on) "☑" else "☐" } else { if (on) "◉" else "○" },
                Modifier.clearAndSetSemantics {},
                style = MaterialTheme.typography.titleMedium,
                color = if (on) scheme.primary else scheme.onSurfaceVariant,
            )
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(option.label, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
                if (option.description.isNotBlank()) {
                    Text(option.description, style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
                }
            }
        }
    }
}

/** What's wrong, if anything, over the buttons: cancel (which asks once more), back, and on. */
@Composable
private fun Footer(form: AskForm, vm: AskViewModel) {
    val scheme = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        val problem = form.error ?: "Host offline".takeIf { !form.online }
        if (problem != null) {
            Text(
                problem,
                Modifier.padding(horizontal = 4.dp, vertical = 4.dp).testTag("ask-error"),
                style = MaterialTheme.typography.bodySmall,
                color = scheme.error,
                maxLines = 6,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            when {
                form.work == AskWork.Sending || form.work == AskWork.Cancelling -> {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    Text(if (form.work == AskWork.Sending) "Sending…" else "Cancelling…", style = MaterialTheme.typography.bodyMedium)
                }
                form.confirm -> {
                    Text("Cancel this survey?", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                    TextButton(vm::keepAnswering) { Text("Keep answering") }
                    Button(
                        vm::confirmCancel,
                        enabled = form.canCancel,
                        colors = ButtonDefaults.buttonColors(containerColor = scheme.error, contentColor = scheme.onError),
                    ) { Text("Confirm cancel") }
                }
                else -> {
                    TextButton(vm::cancel, enabled = form.canCancel) { Text("Cancel") }
                    Spacer(Modifier.weight(1f))
                    if (form.tab > 0) TextButton(vm::back) { Text("Back") }
                    if (form.steps.isNotEmpty()) {
                        Button(vm::advance, Modifier.testTag("ask-next"), enabled = form.canAdvance) { Text(if (form.last) "Submit" else "Next") }
                    }
                }
            }
        }
    }
}
