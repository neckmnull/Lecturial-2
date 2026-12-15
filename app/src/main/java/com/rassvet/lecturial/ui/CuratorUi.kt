package com.rassvet.lecturial.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.rassvet.lecturial.LecturialApplication
import com.rassvet.lecturial.data.supabase.CuratorAccount
import com.rassvet.lecturial.data.supabase.CuratorException
import com.rassvet.lecturial.data.supabase.PairChange
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.style.TextAlign
import com.rassvet.lecturial.data.network.SiriusScheduleDataSource
import com.rassvet.lecturial.data.supabase.CuratedScheduleSource
import com.rassvet.lecturial.data.supabase.ScheduleOverride
import com.rassvet.lecturial.model.ScheduleEvent
import com.rassvet.lecturial.model.ScheduleWeek
import com.rassvet.lecturial.model.UniversityZone
import kotlinx.coroutines.launch
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

/** The open schedule's group, when the signed-in curator looks after it: its pairs show the curator's editor. */
internal data class CuratorEdit(val group: String, val account: CuratorAccount, val onChanged: () -> Unit)

internal val LocalCuratorEdit = compositionLocalOf<CuratorEdit?> { null }

/** Settings row: the curator's sign-in, or who is signed in and their groups. Hidden in builds without Supabase. */
@Composable
internal fun CuratorSettingsItem(shape: RoundedCornerShape, onOpenPanel: () -> Unit) {
    val account = (LocalContext.current.applicationContext as LecturialApplication).curator
    if (!account.available) return
    val curator by account.curator.collectAsState()
    var open by remember { mutableStateOf(false) }
    SettingsListItem(
        title = "Куратор",
        subtitle = curator?.let { "Расписание ваших групп · ${it.email}" } ?: "Для кураторов: поправить расписание своих групп",
        shape = shape,
        icon = Icons.Rounded.Edit,
        // Signed in: the schedule panel; otherwise the sign-in.
        onClick = { if (curator != null) onOpenPanel() else open = true },
        accessibilityLabel = "Открыть: Куратор",
    )
    if (open) CuratorDialog(account, onDismiss = { open = false })
}

/**
 * The curator's schedule panel: one of their groups, a week of it as everybody sees it (the shared cache with the
 * curators' changes on top), each pair's actions, a new pair on any day, and the week's changes, each removable.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun CuratorPanelScreen(modifier: Modifier = Modifier, onChanged: () -> Unit, onBack: () -> Unit) {
    val app = LocalContext.current.applicationContext as LecturialApplication
    val account = app.curator
    val curator by account.curator.collectAsState()
    val scope = rememberCoroutineScope()
    val source = remember { CuratedScheduleSource(SiriusScheduleDataSource(), app.supabase, app.sharedSchedule) }
    val groups = curator?.groups?.sorted().orEmpty()
    var group by rememberSaveable { mutableStateOf(groups.firstOrNull()) }
    var weekStart by rememberSaveable { mutableStateOf(LocalDate.now(UniversityZone).with(DayOfWeek.MONDAY)) }
    var reload by remember { mutableIntStateOf(0) }
    var week by remember { mutableStateOf<ScheduleWeek?>(null) }
    var changes by remember { mutableStateOf<List<ScheduleOverride>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var opened by remember { mutableStateOf<ScheduleEvent?>(null) }
    var addingOn by remember { mutableStateOf<LocalDate?>(null) }
    val selected = group?.takeIf { it in groups } ?: groups.firstOrNull()
    LaunchedEffect(selected, weekStart, reload) {
        val g = selected ?: return@LaunchedEffect
        loading = true; error = null
        runCatching {
            week = source.fetchWeek(g, weekStart)
            changes = app.supabase.overrides(g, weekStart, weekStart.plusDays(6))
        }.onFailure { error = it.message ?: "Не удалось загрузить неделю" }
        loading = false
    }
    fun changed() { reload++; onChanged() }

    Column(
        modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Назад к настройкам") }
            Column(Modifier.weight(1f)) {
                Text("Мои группы", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                curator?.let { Text(it.email, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
            TextButton(onClick = { account.signOut(); onBack() }) { Text("Выйти") }
        }
        if (selected == null) {
            Text("Пока группы не назначены. Напишите администратору Lecturial.", style = MaterialTheme.typography.bodyLarge)
            TextButton(onClick = { scope.launch { runCatching { account.refreshGroups() } } }) { Text("Обновить группы") }
            return@Column
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            groups.forEach { FilterChip(selected = it == selected, onClick = { group = it }, label = { Text(it) }) }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { weekStart = weekStart.minusWeeks(1) }) {
                Icon(Icons.AutoMirrored.Rounded.KeyboardArrowLeft, contentDescription = "Предыдущая неделя")
            }
            Text(
                "${weekStart.format(panelDay)} – ${weekStart.plusDays(6).format(panelDay)}",
                style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f), textAlign = TextAlign.Center,
            )
            IconButton(onClick = { weekStart = weekStart.plusWeeks(1) }) {
                Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = "Следующая неделя")
            }
        }
        if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        (0L..6L).map { weekStart.plusDays(it) }.forEach { day ->
            val events = week?.eventsFor(day).orEmpty()
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    day.format(panelWeekday).replaceFirstChar { it.uppercase() }, style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f),
                )
                TextButton(onClick = { addingOn = day }) { Text("Добавить пару") }
            }
            if (events.isEmpty()) Text("Свободный день", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            events.forEach { event ->
                Surface(
                    onClick = { opened = event }, shape = MaterialTheme.shapes.large,
                    color = MaterialTheme.colorScheme.surfaceContainer, modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                        Text("${event.startTime}–${event.endTime} · ${event.discipline}", style = MaterialTheme.typography.bodyLarge)
                        Text(
                            listOfNotNull(event.classroom, event.teachers.joinToString(", ").ifEmpty { null }).joinToString(" · "),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
        Text("Что вы поменяли на этой неделе", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        if (changes.isEmpty()) {
            Text("Ничего — всё как в официальном расписании.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        changes.forEach { o ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(describeChange(o), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                TextButton(onClick = {
                    scope.launch {
                        runCatching { account.revert(selected, o.date, o.startTime, "override:${o.id}") }
                            .onSuccess { changed() }.onFailure { error = it.message }
                    }
                }) { Text("Вернуть") }
            }
        }
        Spacer(Modifier.height(24.dp))
    }

    val current = selected ?: return
    opened?.let { event ->
        ModalBottomSheet(onDismissRequest = { opened = null }) {
            Column(Modifier.padding(horizontal = 24.dp).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(event.discipline, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
                Text("${event.date.format(panelWeekday)} · ${event.startTime}–${event.endTime}", color = MaterialTheme.colorScheme.onSurfaceVariant)
                CuratorLessonActions(
                    lesson = ScheduleRow.Lesson(
                        eventId = event.id, typeLabel = event.type, isLecture = false, startTime = event.startTime, endTime = event.endTime,
                        discipline = event.discipline, location = event.classroom,
                        teachers = event.teachers.joinToString(", ").ifEmpty { null }, comment = event.comment, liveLabel = null, date = event.date,
                    ),
                    date = event.date,
                    edit = CuratorEdit(current, account, ::changed),
                    onDone = { opened = null },
                )
            }
        }
    }
    addingOn?.let { day ->
        PairDialog("Новая пара · ${day.format(panelDay)}", PairChange(), onDismiss = { addingOn = null }) { pair ->
            addingOn = null
            scope.launch { runCatching { account.add(current, day, pair) }.onSuccess { changed() }.onFailure { error = it.message } }
        }
    }
}

private val panelDay = DateTimeFormatter.ofPattern("d MMMM", Locale.forLanguageTag("ru"))
private val panelWeekday = DateTimeFormatter.ofPattern("EEEE, d MMMM", Locale.forLanguageTag("ru"))

/** «Пн 14.12, 10:40: перенос на 11:00, ауд. К9» — what a change does, in a line. */
internal fun describeChange(o: ScheduleOverride): String {
    val day = o.date.format(DateTimeFormatter.ofPattern("EE dd.MM", Locale.forLanguageTag("ru"))).replaceFirstChar { it.uppercase() }
    val what = when (o.action) {
        ScheduleOverride.Action.Cancel -> "отмена"
        ScheduleOverride.Action.Add -> "новая пара «${o.discipline.orEmpty()}» до ${o.endTime.orEmpty()}"
        ScheduleOverride.Action.Change -> listOfNotNull(
            o.newStartTime?.let { "перенос на $it" }, o.endTime?.let { "конец $it" }, o.discipline?.let { "предмет «$it»" },
            o.classroom?.let { "ауд. $it" }, o.teachers?.let { "преп. ${it.joinToString(", ")}" },
            o.comment?.let { if (it.isEmpty()) "без комментария" else "комментарий «$it»" },
        ).joinToString(", ").ifEmpty { "изменение" }
    }
    return "$day, ${o.startTime}: $what"
}

@Composable
private fun CuratorDialog(account: CuratorAccount, onDismiss: () -> Unit) {
    val curator by account.curator.collectAsState()
    val scope = rememberCoroutineScope()
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    fun run(action: suspend () -> Unit) {
        busy = true; error = null
        scope.launch {
            try { action() } catch (e: CuratorException) { error = e.message } finally { busy = false }
        }
    }
    val signedIn = curator
    var adding by remember { mutableStateOf(false) }
    if (adding && signedIn != null) {
        AddPairDialog(account, signedIn.groups.sorted(), onDismiss = { adding = false })
        return
    }
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("Куратор") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (signedIn == null) {
                    Text(
                        "Здесь можно поправить расписание своих групп: перенести или отменить пару, сменить аудиторию, " +
                            "добавить занятие. Студенты увидят обычное расписание, уже с вашими изменениями. Логин и пароль выдаёт администратор Lecturial.",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    OutlinedTextField(
                        value = email, onValueChange = { email = it }, label = { Text("Почта") }, singleLine = true, enabled = !busy,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email), modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = password, onValueChange = { password = it }, label = { Text("Пароль") }, singleLine = true, enabled = !busy,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    Text(signedIn.email, style = MaterialTheme.typography.titleMedium)
                    Text(
                        if (signedIn.groups.isEmpty()) "Пока группы не назначены. Напишите администратору Lecturial."
                        else "Группы: ${signedIn.groups.sorted().joinToString(", ")}. Откройте расписание группы и нажмите на пару, чтобы её изменить.",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    // Sign-out lives in the content: an M3 dialog keeps at most two actions.
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (signedIn.groups.isNotEmpty()) OutlinedButton(onClick = { adding = true }, enabled = !busy) { Text("Добавить пару") }
                        TextButton(onClick = { account.signOut() }, enabled = !busy) { Text("Выйти") }
                    }
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
            }
        },
        confirmButton = {
            if (busy) CircularProgressIndicator(Modifier.semantics { contentDescription = "Подождите" })
            else if (signedIn == null) TextButton(onClick = { run { account.signIn(email, password); password = "" } }, enabled = email.isNotBlank() && password.isNotEmpty()) { Text("Войти") }
            else TextButton(onClick = { run { account.refreshGroups() } }) { Text("Обновить группы") }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !busy) { Text("Закрыть") } },
    )
}

/** A new pair on any day, also one the site has nothing on: the group, then the day, then the pair. */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun AddPairDialog(account: CuratorAccount, groups: List<String>, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    var group by remember { mutableStateOf(groups.first()) }
    var date by remember { mutableStateOf<LocalDate?>(null) }
    var picking by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<String?>(null) }
    val day = date
    when {
        result != null -> AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text("Новая пара") },
            text = { Text(result!!) },
            confirmButton = { TextButton(onClick = onDismiss) { Text("Готово") } },
        )
        picking -> {
            val state = rememberDatePickerState()
            DatePickerDialog(
                onDismissRequest = { picking = false },
                confirmButton = {
                    TextButton(enabled = state.selectedDateMillis != null, onClick = {
                        date = state.selectedDateMillis?.let { Instant.ofEpochMilli(it).atZone(ZoneOffset.UTC).toLocalDate() }
                        picking = false
                    }) { Text("Выбрать") }
                },
                dismissButton = { TextButton(onClick = { picking = false }) { Text("Отмена") } },
            ) { DatePicker(state) }
        }
        day == null -> AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text("Новая пара") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Группа", style = MaterialTheme.typography.labelLarge)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        groups.forEach { FilterChip(selected = it == group, onClick = { group = it }, label = { Text(it) }) }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { picking = true }) { Text("Выбрать день") } },
            dismissButton = { TextButton(onClick = onDismiss) { Text("Отмена") } },
        )
        busy -> AlertDialog(onDismissRequest = {}, title = { Text("Новая пара") }, text = { CircularProgressIndicator(Modifier.semantics { contentDescription = "Сохраняем пару" }) }, confirmButton = {})
        else -> PairDialog("Новая пара · $group, ${day.format(addDayFormatter)}", PairChange(), onDismiss = onDismiss) { pair ->
            busy = true
            scope.launch {
                result = try {
                    account.add(group, day, pair)
                    "Пара добавлена в расписание $group. Она появится у всех после обновления расписания."
                } catch (e: CuratorException) {
                    e.message
                }
                busy = false
            }
        }
    }
}

private val addDayFormatter = DateTimeFormatter.ofPattern("d MMMM", Locale.forLanguageTag("ru"))

/** The curator's actions in a pair's card: change, cancel, add another pair that day, or back to the site's version. */
@Composable
internal fun CuratorLessonActions(lesson: ScheduleRow.Lesson, date: LocalDate, edit: CuratorEdit, onDone: () -> Unit) {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var editing by remember { mutableStateOf(false) }
    var adding by remember { mutableStateOf(false) }
    var confirmCancel by remember { mutableStateOf(false) }
    fun run(action: suspend () -> Unit) {
        busy = true; error = null
        scope.launch {
            try { action(); edit.onChanged(); onDone() } catch (e: CuratorException) { error = e.message } finally { busy = false }
        }
    }
    val current = PairChange(lesson.startTime, lesson.endTime, lesson.discipline, lesson.location, lesson.teachers?.let(::splitTeachers), lesson.comment)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Вы куратор группы ${edit.group}", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { editing = true }, enabled = !busy, modifier = Modifier.weight(1f)) { Text("Изменить") }
            OutlinedButton(onClick = { confirmCancel = true }, enabled = !busy, modifier = Modifier.weight(1f)) { Text("Отменить") }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = { adding = true }, enabled = !busy) { Text("Добавить пару в этот день") }
            TextButton(onClick = { run { edit.account.revert(edit.group, date, lesson.startTime, lesson.eventId) } }, enabled = !busy) {
                Text("Вернуть как было")
            }
        }
        if (busy) CircularProgressIndicator(Modifier.semantics { contentDescription = "Подождите" })
        error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
    }
    if (editing) PairDialog("Изменить пару", current, onDismiss = { editing = false }) { new ->
        editing = false
        run { edit.account.change(edit.group, date, lesson.startTime, changedFields(current, new)) }
    }
    if (adding) PairDialog("Новая пара", PairChange(), onDismiss = { adding = false }) { new ->
        adding = false
        run { edit.account.add(edit.group, date, new) }
    }
    if (confirmCancel) AlertDialog(
        onDismissRequest = { confirmCancel = false },
        title = { Text("Отменить эту пару?") },
        text = { Text("«${lesson.discipline}» ${lesson.startTime} пропадёт из расписания группы ${edit.group} у всех. Вернуть можно кнопкой «Вернуть как было».") },
        confirmButton = { TextButton(onClick = { confirmCancel = false; run { edit.account.cancel(edit.group, date, lesson.startTime) } }) { Text("Отменить пару") } },
        dismissButton = { TextButton(onClick = { confirmCancel = false }) { Text("Оставить") } },
    )
}

/** A pair's fields; times are checked (ЧЧ:ММ) and a new pair needs its subject and end. */
@Composable
private fun PairDialog(title: String, initial: PairChange, onDismiss: () -> Unit, onSave: (PairChange) -> Unit) {
    val fields = remember(initial) {
        listOf(
            initial.startTime.orEmpty(), initial.endTime.orEmpty(), initial.discipline.orEmpty(),
            initial.classroom.orEmpty(), initial.teachers.orEmpty().joinToString(", "), initial.comment.orEmpty(),
        )
    }
    // Saveable: a theme, font size or language change recreates the screen and must not wipe the form.
    var start by rememberSaveable(initial) { mutableStateOf(fields[0]) }
    var end by rememberSaveable(initial) { mutableStateOf(fields[1]) }
    var discipline by rememberSaveable(initial) { mutableStateOf(fields[2]) }
    var room by rememberSaveable(initial) { mutableStateOf(fields[3]) }
    var teachers by rememberSaveable(initial) { mutableStateOf(fields[4]) }
    var comment by rememberSaveable(initial) { mutableStateOf(fields[5]) }
    val startOk = normalizeTime(start) != null
    val endOk = normalizeTime(end) != null
    val valid = startOk && endOk && discipline.isNotBlank()
    FullScreenFormDialog(
        title = title,
        confirmLabel = "Сохранить",
        confirmEnabled = valid,
        dirty = listOf(start, end, discipline, room, teachers, comment) != fields,
        onDismiss = onDismiss,
        onConfirm = {
            onSave(PairChange(
                startTime = normalizeTime(start), endTime = normalizeTime(end), discipline = discipline.trim(),
                classroom = room.trim().ifEmpty { null }, teachers = splitTeachers(teachers).ifEmpty { null },
                comment = comment.trim().ifEmpty { null },
            ))
        },
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(start, { start = it }, label = { Text("Начало") }, placeholder = { Text("9:00") }, isError = !startOk, singleLine = true, modifier = Modifier.weight(1f),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
            OutlinedTextField(end, { end = it }, label = { Text("Конец") }, placeholder = { Text("10:20") }, isError = !endOk, singleLine = true, modifier = Modifier.weight(1f),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
        }
        OutlinedTextField(discipline, { discipline = it }, label = { Text("Предмет") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(room, { room = it }, label = { Text("Аудитория") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(teachers, { teachers = it }, label = { Text("Преподаватели через запятую") }, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(comment, { comment = it }, label = { Text("Комментарий") }, modifier = Modifier.fillMaxWidth())
    }
}

/** «9:05», «09.05», «905» or «0905» as «09:05» (the number keyboard has no colon); null for anything else. */
internal fun normalizeTime(text: String): String? {
    val match = Regex("""^\s*(\d{1,2})[:.]?(\d{2})\s*$""").find(text) ?: return null
    val (h, m) = match.destructured.let { (a, b) -> a.toInt() to b.toInt() }
    return if (h in 0..23 && m in 0..59) "%02d:%02d".format(h, m) else null
}

internal fun splitTeachers(text: String): List<String> = text.split(',').map(String::trim).filter(String::isNotEmpty)

/** Only what the curator actually changed goes into the change; the rest keeps the site's value. */
internal fun changedFields(before: PairChange, after: PairChange) = PairChange(
    startTime = after.startTime.takeIf { it != before.startTime },
    endTime = after.endTime.takeIf { it != before.endTime },
    discipline = after.discipline.takeIf { it != before.discipline },
    classroom = after.classroom.takeIf { it != before.classroom },
    teachers = after.teachers.takeIf { it != before.teachers },
    // An emptied comment is sent as "", which clears the site's one (null would keep it).
    comment = when (after.comment) { before.comment -> null; null -> ""; else -> after.comment },
)

/** Who sees the curator entry for now: these teachers in teacher mode (the server still decides what they may change). */
private val CuratorTeachers = listOf("Семенов Михаил Евгеньевич", "Шабунина Ольга Владимировна")

internal fun showsCuratorEntry(teacherMode: Boolean, name: String?): Boolean {
    fun norm(text: String) = text.lowercase().replace('ё', 'е').split(Regex("""\s+""")).filter(String::isNotEmpty).joinToString(" ")
    return teacherMode && name != null && CuratorTeachers.any { norm(it) == norm(name) }
}
