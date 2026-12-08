@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import bot.charlies.androiddesign.preview.kit.*

val preview = designBoard(
    name = "Настройки нейросетей",
    seed = 0xFFFFCC00L,
    variant = PaletteVariant.TonalSpot,
) {
    direction("По задачам") {
        screen("overview") { NeuralScreen() }
        screen("alignment") { NeuralScreen(Task.Alignment) }
        screen("empty") { NeuralScreen(Task.Portrait) }
    }
}

private enum class Task(
    val title: String,
    val description: String,
    val icon: String,
    val model: String?,
    val build: String,
) {
    Recognition("Распознавание текста", "Получает текст и таймкоды из вокала", "graphic_eq", "GigaAM", "CPU"),
    Alignment("Разметка текста", "Добавляет таймкоды к готовому тексту", "lyrics", "Sylla", "CPU"),
    Portrait("Портреты исполнителей", "Убирает фон с фото на экране волны", "person", null, "CPU и GPU"),
}

@Composable
private fun NeuralScreen(initial: Task? = null) {
    var selected by rememberSaveable { mutableStateOf(initial) }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth >= 840.dp && maxHeight >= 480.dp
        val margin = if (maxWidth >= 600.dp) 24.dp else 16.dp
        val paneWidth = if (maxWidth >= 1200.dp) 412.dp else 360.dp
        val current = selected
        if (wide) {
            Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.Center) {
                Box(Modifier.width(paneWidth).fillMaxHeight()) {
                    TaskList(current, margin, onSelect = { selected = it })
                }
                VerticalDivider()
                Box(Modifier.width(456.dp).fillMaxHeight()) {
                    if (current == null) {
                        Column(Modifier.padding(24.dp).padding(top = 80.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Heading("Выберите задачу")
                            Supporting("Здесь появятся настройки модели и сохранённые результаты")
                        }
                    } else {
                        key(current) { TaskDetail(current, margin) }
                    }
                }
            }
        } else if (current == null) {
            TaskList(null, margin, onSelect = { selected = it })
        } else {
            key(current) { TaskDetail(current, margin, back = { selected = null }) }
        }
    }
}

@Composable
private fun TaskList(selected: Task?, margin: androidx.compose.ui.unit.Dp, onSelect: (Task) -> Unit) {
    Scaffold(topBar = {
        MediumFlexibleTopAppBar(
            title = { Text("Нейросети") },
            subtitle = { Text("Модели для текстов и портретов") },
        )
    }) { insets ->
        Box(Modifier.fillMaxSize().padding(insets), contentAlignment = Alignment.TopCenter) {
            Column(
                Modifier.widthIn(max = 420.dp).fillMaxWidth().verticalScroll(rememberScrollState())
                    .padding(horizontal = margin, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap),
            ) {
                Task.entries.forEachIndexed { index, task ->
                    SegmentedListItem(
                        selected = selected == task,
                        onClick = { onSelect(task) },
                        modifier = Modifier.then(if (index == 0) Modifier.testTag("ad:primary") else Modifier),
                        shapes = ListItemDefaults.segmentedShapes(index = index, count = Task.entries.size),
                        colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                        leadingContent = { SymbolIcon(task.icon) },
                        supportingContent = {
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(task.description)
                                Text(task.model?.let { "$it · ${task.build}" } ?: "Модель не установлена",
                                    style = MaterialTheme.typography.labelMedium)
                            }
                        },
                    ) { Text(task.title) }
                }
            }
        }
    }
}

@Composable
private fun TaskDetail(task: Task, margin: androidx.compose.ui.unit.Dp, back: (() -> Unit)? = null) {
    var showModels by rememberSaveable { mutableStateOf(false) }
    var showResults by rememberSaveable { mutableStateOf(false) }
    var automatic by rememberSaveable { mutableStateOf(task == Task.Alignment) }
    Scaffold(topBar = {
        TopAppBar(
            title = { Text(task.title) },
            navigationIcon = {
                if (back != null) IconButton(onClick = back) { SymbolIcon("arrow_back", "Назад") }
            },
        )
    }) { insets ->
        Box(Modifier.fillMaxSize().padding(insets), contentAlignment = Alignment.TopCenter) {
            Column(
                Modifier.widthIn(max = 420.dp).fillMaxWidth().verticalScroll(rememberScrollState())
                    .padding(horizontal = margin).padding(top = 12.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(24.dp),
            ) {
                Supporting(task.description)
                val model = task.model
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    shape = MaterialTheme.shapes.extraLarge,
                ) {
                    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Heading(if (model == null) "Модель не установлена" else "Активная модель")
                        if (model == null) {
                            Supporting("Установите MODNet, чтобы убирать фон с фото")
                        } else {
                            Text(model, style = MaterialTheme.typography.headlineSmall)
                            Supporting("Установлена · ${task.build}")
                        }
                        Button(
                            onClick = { showModels = true },
                            modifier = Modifier.testTag("ad:primary"),
                            shapes = ButtonDefaults.shapesFor(40.dp),
                        ) { Text(if (model == null) "Выбрать модель" else "Все сборки") }
                    }
                }
                if (model != null && task != Task.Recognition) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        val alignment = task == Task.Alignment
                        Heading(if (alignment) "Автоматическая разметка" else "Обработка портретов")
                        Supporting(if (alignment) "Настройте разметку треков без LRC" else "Настройте портреты на экране волны")
                        SegmentedListItem(
                            checked = automatic,
                            onCheckedChange = { automatic = it },
                            shapes = ListItemDefaults.segmentedShapes(index = 0, count = 1),
                            colors = ListItemDefaults.colors(
                                containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                                selectedContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                            ),
                            trailingContent = { Switch(checked = automatic, onCheckedChange = null) },
                        ) { Text(if (alignment) "Размечать автоматически" else "Убирать фон") }
                    }
                }
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Heading("Результаты")
                    SegmentedListItem(
                        onClick = { showResults = true },
                        shapes = ListItemDefaults.segmentedShapes(index = 0, count = 1),
                        leadingContent = { SymbolIcon("folder_open") },
                        supportingContent = {
                            Text(if (task == Task.Portrait) "Просмотр обработанных фото" else "Просмотр и удаление сохранённых текстов")
                        },
                    ) { Text(if (task == Task.Portrait) "Сохранённые портреты" else "Сохранённые тексты") }
                }
            }
        }
    }
    if (showModels) {
        ModalBottomSheet(onDismissRequest = { showModels = false }) { Builds(task) }
    }
    if (showResults) {
        ModalBottomSheet(onDismissRequest = { showResults = false }) {
            Column(Modifier.padding(horizontal = 24.dp).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Heading("Результаты")
                Supporting(if (task == Task.Portrait) "Сохранённых портретов пока нет" else "Сохранённых текстов пока нет")
            }
        }
    }
}

@Composable
private fun Builds(task: Task) {
    val installed = task.model
    val available = when (task) {
        Task.Recognition -> "GigaAM · TPU"
        Task.Alignment -> "Sylla · GPU"
        Task.Portrait -> "MODNet · CPU и GPU"
    }
    var active by rememberSaveable { mutableStateOf(installed) }
    var feedback by rememberSaveable { mutableStateOf<String?>(null) }
    var confirmDelete by rememberSaveable { mutableStateOf(false) }
    var removed by rememberSaveable { mutableStateOf(false) }
    Column(
        Modifier.widthIn(max = 420.dp).fillMaxWidth().verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp).padding(bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (installed != null && !removed) {
            Heading("На устройстве")
            Supporting("Выберите сборку для этой задачи")
            Column(Modifier.selectableGroup()) {
                SegmentedListItem(
                    selected = active == installed,
                    onClick = { active = installed },
                    shapes = ListItemDefaults.segmentedShapes(index = 0, count = 1),
                    leadingContent = { RadioButton(selected = active == installed, onClick = null) },
                    supportingContent = { Text(task.build) },
                ) { Text(installed) }
                TextButton(onClick = { confirmDelete = true }) { Text("Удалить сборку") }
            }
        }
        Heading("Доступные сборки")
        Supporting("Скачайте модель или установите её из ZIP")
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            shape = MaterialTheme.shapes.large,
        ) {
            Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(available, style = MaterialTheme.typography.titleMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(onClick = { feedback = "Загрузка модели" }) { Text("Скачать") }
                    TextButton(onClick = { feedback = "Выбор ZIP-архива" }) { Text("Импорт ZIP") }
                }
                feedback?.let { Supporting(it) }
            }
        }
    }
    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Удалить сборку?") },
            text = { Text("Сборку можно будет скачать заново.") },
            confirmButton = {
                TextButton(onClick = { removed = true; active = null; confirmDelete = false }) { Text("Удалить") }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Отмена") } },
        )
    }
}

@Composable
private fun Heading(label: String) {
    Text(label, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
}

@Composable
private fun Supporting(label: String) {
    Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}
