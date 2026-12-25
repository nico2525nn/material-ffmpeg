@file:OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalMaterial3Api::class)

package dev.materialffmpeg.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.DropdownMenuGroup
import androidx.compose.material3.SelectableDropdownMenuItem
import androidx.compose.material3.DropdownMenuPopup
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.ListItemShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.ToggleButton
import androidx.compose.material3.ToggleButtonDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

/** Collects the items of a [Group]. Not composable, so that the number of items, which their shapes depend on, is known first */
class GroupScope {
    val items = mutableListOf<Pair<Any, @Composable (ListItemShapes) -> Unit>>()

    /** [key] keeps the state of the item when others come and go */
    fun item(key: Any, content: @Composable (ListItemShapes) -> Unit) {
        items += key to content
    }
}

/** A titled list whose items are separated by gaps and rounded as one */
@Composable
fun Group(title: String, action: (@Composable () -> Unit)? = null, content: GroupScope.() -> Unit) {
    val items = GroupScope().apply(content).items
    Column {
        Row(Modifier.fillMaxWidth().heightIn(min = 40.dp).padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(title, style = MaterialTheme.typography.titleSmallEmphasized, color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.weight(1f).semantics { heading() })
            action?.invoke()
        }
        Column(verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
            items.forEachIndexed { i, (key, item) -> key(key) { item(ListItemDefaults.segmentedShapes(i, items.size)) } }
        }
    }
}

@Composable
fun ValueText(text: String, maxLines: Int = 1) = Text(text, maxLines = maxLines, overflow = TextOverflow.Ellipsis)

/** Shows the value of a setting, and a menu of choices when tapped. Each list of [groups] is a group of the menu */
@Composable
fun <T> ChoiceItem(shapes: ListItemShapes, label: String, value: String, groups: List<List<Pair<T, String>>>, selected: T, onSelect: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        SegmentedListItem(
            onClick = { open = true }, shapes = shapes, modifier = Modifier.semantics { role = Role.DropdownList },
            supportingContent = { ValueText(value) },
            trailingContent = { Icon(Icons.Default.ArrowDropDown, contentDescription = null) },
        ) { Text(label) }
        DropdownMenuPopup(expanded = open, onDismissRequest = { open = false }) {
            Column(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(MenuDefaults.GroupSpacing)) {
                groups.forEachIndexed { g, options ->
                    DropdownMenuGroup(shapes = MenuDefaults.groupShape(g, groups.size)) {
                        options.forEachIndexed { i, (choice, text) ->
                            SelectableDropdownMenuItem(
                                selected = choice == selected, onClick = { open = false; onSelect(choice) },
                                text = { Text(text) }, shapes = MenuDefaults.itemShape(i, options.size),
                                selectedLeadingIcon = { Icon(Icons.Default.Check, contentDescription = null, Modifier.size(MenuDefaults.LeadingIconSize)) },
                            )
                        }
                    }
                }
            }
        }
    }
}

class Option<T>(val value: T, val label: String, val icon: ImageVector? = null, val description: String = label, val enabled: Boolean = true)

/** Two to four choices side by side. More of them, or long names, belong into a [ChoiceItem] */
@Composable
fun <T> ButtonsItem(
    shapes: ListItemShapes, label: String?, options: List<Option<T>>, selected: T?, onSelect: (T) -> Unit,
    /** Below the label */
    detail: (@Composable () -> Unit)? = null,
) {
    SegmentedListItem(shapes = shapes) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            label?.let { Text(it) }
            detail?.invoke()
            Row(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween)) {
                options.forEachIndexed { i, o ->
                    ToggleButton(
                        checked = o.value == selected, onCheckedChange = { onSelect(o.value) }, enabled = o.enabled,
                        modifier = Modifier.weight(1f).semantics { role = Role.RadioButton },
                        shapes = when (i) {
                            0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                            options.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                            else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
                        },
                        contentPadding = PaddingValues(horizontal = 4.dp),
                    ) {
                        o.icon?.let { Icon(it, contentDescription = null, Modifier.padding(end = 4.dp).size(ToggleButtonDefaults.IconSize)) }
                        // Read out as the description alone, which has the meaning of the icon in it
                        Text(o.label, Modifier.clearAndSetSemantics { contentDescription = o.description }, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}

@Composable
fun SwitchItem(shapes: ListItemShapes, label: String, detail: String?, checked: Boolean, onChange: (Boolean) -> Unit) =
    SegmentedListItem(
        checked = checked, onCheckedChange = onChange, shapes = shapes, modifier = Modifier.semantics { role = Role.Switch },
        supportingContent = detail?.let { { ValueText(it) } }, trailingContent = { Switch(checked = checked, onCheckedChange = null) },
    ) { Text(label) }

@Composable
fun SliderItem(shapes: ListItemShapes, label: String, value: Int, range: IntRange, onChange: (Int) -> Unit) =
    SegmentedListItem(shapes = shapes) {
        Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(label, Modifier.weight(1f))
                Text("$value", style = MaterialTheme.typography.titleMediumEmphasized, color = MaterialTheme.colorScheme.primary)
            }
            Slider(
                value = value.toFloat(), onValueChange = { v -> v.roundToInt().let { if (it != value) onChange(it) } },
                valueRange = range.first.toFloat()..range.last.toFloat(), modifier = Modifier.semantics { contentDescription = label; stateDescription = "$value" },
            )
        }
    }

/**
 * A text field for a value. While it is edited the text is left as typed (rewriting "1:3" to "1:03" would put the next
 * digit in the wrong place); it takes the standard form when the focus leaves. A text that [parse] refuses is marked,
 * and nothing can be run meanwhile.
 */
@Composable
fun <T> ValueField(
    vm: MainViewModel, label: String, value: T, format: (T) -> String, parse: (String) -> Result<T>, modifier: Modifier = Modifier,
    suffix: String = "",
    /** What an empty field stands for */
    placeholder: String = "", keyboard: KeyboardType = KeyboardType.Number, onChange: (T) -> Unit,
) {
    val id = remember(label) { Any() }
    var editing by rememberSaveable(label) { mutableStateOf<String?>(null) }
    var focused by remember(label) { mutableStateOf(false) }
    // Changed elsewhere (another encoder was picked) while the field still has the focus. The value follows the typing a
    // moment later, hence the delay
    LaunchedEffect(value, editing) {
        delay(300)
        editing?.let { t -> parse(t).onSuccess { if (it != value) editing = null } }
    }
    val invalid = editing?.let { parse(it).isFailure } == true
    LaunchedEffect(id, invalid) { vm.setFieldValid(id, !invalid) }
    DisposableEffect(id) { onDispose { vm.setFieldValid(id, true) } }
    val suffixText: (@Composable () -> Unit)? = if (suffix.isEmpty()) null else { { Text(suffix) } }
    val emptyText: (@Composable () -> Unit)? = if (placeholder.isEmpty() || (editing ?: format(value)).isNotEmpty()) null else { { Text(placeholder) } }
    TextField(
        value = editing ?: format(value),
        onValueChange = { t -> editing = t; parse(t).onSuccess(onChange) },
        singleLine = true, isError = invalid, label = { Text(label) }, supportingText = emptyText, suffix = suffixText,
        keyboardOptions = KeyboardOptions(keyboardType = keyboard),
        modifier = modifier.fillMaxWidth().onFocusChanged {
            if (focused && !it.isFocused) editing = null // not when it only appears, as after a rotation
            focused = it.isFocused
        },
    )
}

fun parseNumber(text: String, range: IntRange): Result<Int> =
    asciiNumber(text).trim().toIntOrNull()?.takeIf { it in range }?.let { Result.success(it) } ?: Result.failure(NumberFormatException(text))

@Composable
fun NumberItem(shapes: ListItemShapes, vm: MainViewModel, label: String, value: Int, range: IntRange, suffix: String, onChange: (Int) -> Unit) =
    SegmentedListItem(shapes = shapes) { ValueField(vm, label, value, Int::toString, { parseNumber(it, range) }, suffix = suffix, onChange = onChange) }

/** Empty = not set */
@Composable
fun OptionalNumberItem(shapes: ListItemShapes, vm: MainViewModel, label: String, value: Int?, suffix: String, min: Int = 0, onChange: (Int?) -> Unit) =
    SegmentedListItem(shapes = shapes) {
        ValueField<Int?>(vm, label, value, { it?.toString().orEmpty() }, { if (it.isBlank()) Result.success(null) else parseNumber(it, min..999_999) },
            suffix = suffix, placeholder = stringResource(R.string.choice_auto), onChange = onChange)
    }

/** Empty = not set */
@Composable
fun TimeField(vm: MainViewModel, label: String, valueUs: Long?, placeholder: String, modifier: Modifier, onChange: (Long?) -> Unit) =
    ValueField<Long?>(vm, label, valueUs, { it?.let(::formatTime).orEmpty() },
        { t -> if (t.isBlank()) Result.success(null) else parseTime(t)?.let { Result.success(it) } ?: Result.failure(NumberFormatException(t)) },
        modifier, placeholder = placeholder, keyboard = KeyboardType.Text, onChange = onChange)

@Composable
fun CodeText(text: String, modifier: Modifier = Modifier) =
    Text(text, modifier, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
