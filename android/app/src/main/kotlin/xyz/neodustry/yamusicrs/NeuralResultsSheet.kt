package xyz.neodustry.yamusicrs

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import uniffi.yamusic_android.NeuralLyricsKind

internal enum class NeuralResultGroup(val title: String, val hint: String, val kinds: List<NeuralLyricsKind>) {
    Ultra("Parakeet Ultra", "Треки с распознанным текстом или разметкой", listOf(NeuralLyricsKind.ULTRA_RECOGNITION, NeuralLyricsKind.ULTRA_ALIGNMENT)),
    Echora("Echora Kara", "Треки с сохранённой разметкой", listOf(NeuralLyricsKind.ECHORA_ALIGNMENT)),
    Sylla("Sylla", "Треки с сохранённой разметкой", listOf(NeuralLyricsKind.SYLLA)),
    Giga("GigaAM", "Треки с распознанным текстом", listOf(NeuralLyricsKind.GIGA_AM)),
    Portraits("MODNet", "Исполнители с портретами, обработанными на устройстве", emptyList()),
}

@Composable
@OptIn(ExperimentalMaterial3Api::class)
internal fun NeuralResultsSheet(app: YaApp, group: NeuralResultGroup, dismiss: () -> Unit) {
    val version by app.neuralCatalogVersion.collectAsStateWithLifecycle()
    val tracks by app.neuralTrackCatalog.collectAsStateWithLifecycle()
    val preview by app.neuralTrackPreview.collectAsStateWithLifecycle()
    val portraits by app.neuralPortraits.collectAsStateWithLifecycle()
    var request by remember(group) { mutableStateOf<ULong?>(null) }
    var previewId by remember(group) { mutableStateOf<ULong?>(null) }
    var previewTitle by remember(group) { mutableStateOf("") }
    var delete by remember(group) { mutableStateOf<Pair<String, () -> Unit>?>(null) }
    LaunchedEffect(group, version) {
        if (group.kinds.isNotEmpty()) request = app.core.neuralTrackCatalog(group.kinds)
    }
    val rows = tracks?.takeIf { it.first == request }?.second
    ModalBottomSheet(onDismissRequest = dismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().padding(bottom = 16.dp)) {
            Text(group.title, Modifier.padding(horizontal = 24.dp).semantics { heading() },
                style = MaterialTheme.typography.headlineSmall)
            Text(group.hint, Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 520.dp), contentPadding = PaddingValues(vertical = 8.dp)) {
                if (group == NeuralResultGroup.Portraits) {
                    if (portraits.isEmpty()) item {
                        Text("Сохранённых портретов пока нет", Modifier.padding(horizontal = 24.dp, vertical = 12.dp))
                    }
                    items(portraits.sortedBy { it.name.lowercase() }, key = { it.key }) { portrait ->
                        ListItem(
                            headlineContent = { Text(portrait.name) },
                            supportingContent = { Text("${portrait.model.title} · ${portrait.accelerator.title}") },
                            trailingContent = {
                                TextButton(onClick = { delete = portrait.name to { app.deleteNeuralPortrait(portrait.key) } }) {
                                    Text("Удалить")
                                }
                            },
                        )
                    }
                } else {
                    if (rows == null) item { LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 24.dp)) }
                    if (rows?.isEmpty() == true) item {
                        Text("Сохранённых результатов пока нет", Modifier.padding(horizontal = 24.dp, vertical = 12.dp))
                    }
                    items(rows.orEmpty(), key = { "${it.kind}:${it.id}" }) { track ->
                        val mode = when (track.kind) {
                            NeuralLyricsKind.ULTRA_ALIGNMENT, NeuralLyricsKind.SYLLA, NeuralLyricsKind.ECHORA_ALIGNMENT -> "Разметка"
                            else -> "Распознавание"
                        }
                        ListItem(
                            headlineContent = { Text(track.title) },
                            supportingContent = {
                                Text(listOf(track.artists, mode).filter(String::isNotBlank).joinToString(" · "))
                            },
                            trailingContent = {
                                Row {
                                    TextButton(onClick = {
                                        previewTitle = track.title
                                        previewId = app.core.neuralTrackPreview(track.id, track.kind)
                                    }) { Text("Текст") }
                                    TextButton(onClick = {
                                        delete = track.title to { app.core.deleteNeuralLyrics(track.id, track.kind) }
                                    }) { Text("Удалить") }
                                }
                            },
                        )
                    }
                }
            }
        }
    }

    delete?.let { (title, action) ->
        AlertDialog(
            onDismissRequest = { delete = null },
            title = { Text("Удалить результат?") },
            text = { Text(title) },
            confirmButton = {
                TextButton(onClick = { delete = null; action() }) {
                    Text("Удалить", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { delete = null }) { Text("Отмена") } },
        )
    }

    previewId?.let { id ->
        val response = preview?.takeIf { it.first == id }
        AlertDialog(
            onDismissRequest = { previewId = null },
            title = { Text(previewTitle) },
            text = {
                if (response == null) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                } else {
                    val lyrics = response.second
                    if (lyrics == null) Text("Результат недоступен")
                    else LazyColumn(Modifier.heightIn(max = 400.dp)) {
                        items(lyrics.lines) { line -> Text(line.text, Modifier.padding(vertical = 3.dp)) }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { previewId = null }) { Text("Закрыть") } },
        )
    }
}
