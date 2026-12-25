@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package dev.materialffmpeg.app

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.materialffmpeg.preset.AvOption
import dev.materialffmpeg.preset.EncoderEntry

@Composable
internal fun OptionEditDialog(o: AvOption, current: String?, onDismiss: () -> Unit, onSet: (String) -> Unit) {
    var text by rememberSaveable(o.name) { mutableStateOf(current ?: o.default.orEmpty()) }
    val choices = o.constants.ifEmpty { if (o.type == "boolean") listOf("1" to "true", "0" to "false") else emptyList() }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("-${o.name}", fontFamily = FontFamily.Monospace) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (o.help.isNotEmpty()) Text(o.help, style = MaterialTheme.typography.bodyMedium)
                Text(
                    listOfNotNull(
                        "<${o.type}>",
                        o.min?.let { stringResource(R.string.value_range, it, o.max.orEmpty()) },
                        o.default?.let { stringResource(R.string.default_value, it) },
                    ).joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                choices.forEach { (name, desc) ->
                    Row(Modifier.fillMaxWidth().clickable { text = name }.heightIn(min = 40.dp), verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected = text == name, onClick = { text = name })
                        Text(name, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyMedium)
                        if (desc.isNotEmpty()) Text("  $desc", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                TextField(text, { text = it }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace))
            }
        },
        confirmButton = { TextButton(onClick = { onSet(text.trim()) }, enabled = text.isNotBlank()) { Text(stringResource(R.string.set)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

/** Picks from the ffmpeg -encoders list (mediacodec is left out: HW is handled under "Codec") */
@Composable
internal fun EncoderPickerDialog(vm: MainViewModel, video: Boolean, onDismiss: () -> Unit, onPick: (EncoderEntry) -> Unit) {
    LaunchedEffect(Unit) { vm.loadEncoders() }
    val all by vm.encoders.collectAsStateWithLifecycle()
    val loadError = vm.loadErrors.collectAsStateWithLifecycle().value[MainViewModel.ENCODERS_KEY]
    val list = all.filter { if (video) it.isVideo && !it.isHardware else it.isAudio }
    SearchDialog(
        title = stringResource(if (video) R.string.video_encoders else R.string.audio_encoders, list.size),
        items = list,
        loading = all.isEmpty() && loadError == null,
        error = loadError,
        key = { it.name },
        matches = { e, q -> e.name.contains(q, true) || e.description.contains(q, true) },
        onDismiss = onDismiss,
        onPick = onPick,
    ) { e ->
        Text(e.name + if (e.experimental) "  " + stringResource(R.string.experimental) else "", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyMedium)
        Text(e.description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
internal fun <T> SearchDialog(
    title: String, items: List<T>, key: (T) -> String, matches: (T, String) -> Boolean,
    onDismiss: () -> Unit, onPick: (T) -> Unit,
    loading: Boolean = false, error: String? = null,
    row: @Composable (T) -> Unit,
) {
    var query by rememberSaveable { mutableStateOf("") }
    val shown = if (query.isBlank()) items else items.filter { matches(it, query.trim()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                TextField(query, { query = it }, singleLine = true, placeholder = { Text(stringResource(R.string.search)) }, modifier = Modifier.fillMaxWidth())
                when {
                    error != null -> Text(stringResource(R.string.load_failed, error), color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodyMedium)
                    loading -> Box(Modifier.fillMaxWidth().height(120.dp), contentAlignment = Alignment.Center) { LoadingIndicator() }
                }
                LazyColumn(Modifier.heightIn(max = 420.dp)) {
                    items(shown, key = key) { item ->
                        Column(Modifier.fillMaxWidth().clickable { onPick(item) }.padding(vertical = 8.dp)) { row(item) }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.close)) } },
    )
}
