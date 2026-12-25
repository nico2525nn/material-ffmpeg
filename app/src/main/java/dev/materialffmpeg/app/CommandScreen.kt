@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)

package dev.materialffmpeg.app

import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Command mode: runs ffmpeg / ffprobe arguments as they are (the fully compatible entry point).
 * {in} = the chosen file, {out.ext} = an output (saved to Download/MaterialFFmpeg on success)
 */
@Composable
fun CommandScreen(
    command: String,
    onCommandChange: (String) -> Unit,
    input: MainViewModel.Input?,
    jobs: List<JobEntry>,
    alreadyAdded: Boolean,
    log: List<String>,
    onPick: () -> Unit,
    onRun: () -> Unit,
    onCancel: (Long) -> Unit,
    onBack: () -> Unit,
) {
    BackHandler(onBack = onBack)
    val listState = rememberLazyListState()
    LaunchedEffect(log.size) { if (log.isNotEmpty()) listState.scrollToItem(log.lastIndex) }

    val background = MaterialTheme.colorScheme.surfaceContainer
    Scaffold(
        containerColor = background,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.command)) },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.back)) } },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = background),
            )
        },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            TextField(
                value = command,
                onValueChange = onCommandChange,
                modifier = Modifier.fillMaxWidth(),
                textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                minLines = 3,
                supportingText = {
                    Text(input?.let { stringResource(R.string.command_hint_input, it.files.joinToString { f -> f.name }) } ?: stringResource(R.string.command_hint))
                },
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Button(onClick = onRun, enabled = !alreadyAdded, shapes = ButtonDefaults.shapes()) {
                    Text(stringResource(if (jobs.any(JobEntry::isPending)) R.string.add_to_queue else R.string.run))
                }
                TextButton(onClick = onPick) { Text(stringResource(if (input == null) R.string.choose_file else R.string.change_file)) }
            }
            val running = jobs.firstOrNull { it.state is JobState.Running }
            val waiting = jobs.count { it.state == JobState.Waiting }
            if (running != null) RunningCard(running, running.state as JobState.Running) { onCancel(running.id) }
            if (waiting > 0) Text(stringResource(R.string.waiting_n, waiting), style = MaterialTheme.typography.bodyMedium)
            // Results of jobs started on the main screen are shown there only
            if (running == null) when (val state = jobs.lastOrNull { !it.isPending && it.request is CommandJob }?.state) {
                is JobState.Done -> Text(
                    listOfNotNull(
                        stringResource(R.string.done),
                        formatDuration(state.elapsedMs * 1000),
                        state.outputs.size.takeIf { it > 0 }?.let { pluralStringResource(R.plurals.saved_to_downloads, it, it) },
                    ).joinToString(" · "),
                    style = MaterialTheme.typography.titleSmall,
                )
                is JobState.Failed -> Text(state.message, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.titleSmall)
                else -> Unit
            }
            Surface(
                color = MaterialTheme.colorScheme.surface,
                shape = MaterialTheme.shapes.large,
                modifier = Modifier.fillMaxWidth().weight(1f).padding(bottom = 16.dp),
            ) {
                SelectionContainer {
                    LazyColumn(state = listState, modifier = Modifier.padding(12.dp)) {
                        items(log) { line ->
                            Text(line, fontFamily = FontFamily.Monospace, fontSize = 10.sp, lineHeight = 13.sp)
                        }
                    }
                }
            }
        }
    }
}
