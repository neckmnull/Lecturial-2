package com.rassvet.lecturial.ui

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.rassvet.lecturial.model.DayLoad
import com.rassvet.lecturial.model.GroupNow
import com.rassvet.lecturial.model.dayLoads
import com.rassvet.lecturial.model.groupNowOrNext
import com.rassvet.lecturial.model.pairsWord
import com.rassvet.lecturial.model.studyDays
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.delay

private val ru = Locale.forLanguageTag("ru")
private val dayFormatter = DateTimeFormatter.ofPattern("EEEE, d MMMM", ru)
private val shortDayFormatter = DateTimeFormatter.ofPattern("EE, d MMM", ru)
private val timeFormatter = DateTimeFormatter.ofPattern("HH:mm")

/** A tutor's groups: where each one is now, their days side by side and their common window. */
@Composable
internal fun GroupsTab(state: AnalyticsUiState, viewModel: AnalyticsViewModel) {
    TabIntro(
        "Сводка по вашим группам: где они сейчас, как загружены их дни и когда свободны все сразу.",
        listOf(
            "«Сейчас» — текущая пара каждой группы с аудиторией и преподавателем; в перерыв и после пар — следующая.",
            "«По дням» — сколько пар у группы в каждый день, с какого и до какого времени, и окна между парами (перерыв от часа).",
            "«Общее окно» ищет пары, когда свободны все ваши группы, и подсказывает свободную аудиторию для встречи.",
            "Группы меняются в настройках: Расписание → Тьютор → Изменить.",
        ),
    )
    // Loaded on opening the tab, unless another calculation is running.
    LaunchedEffect(state.tutorGroups) {
        if (state.tutorLessons == null && !state.isBusy) viewModel.loadTutorGroups()
    }
    val lessons = state.tutorLessons
    if (lessons == null) {
        if (!state.isBusy) {
            Button(
                onClick = { viewModel.loadTutorGroups() },
                modifier = Modifier.fillMaxWidth().height(ButtonDefaults.MediumContainerHeight),
            ) { Text("Загрузить расписание групп") }
        }
        return
    }
    val now by produceState(viewModel.currentMoment()) {
        while (true) {
            delay(30_000)
            value = viewModel.currentMoment()
        }
    }

    SectionTitle("Сейчас")
    state.tutorGroups.forEach { group -> GroupNowCard(group, groupNowOrNext(lessons[group].orEmpty(), now), now) }

    SectionTitle("По дням")
    ConnectedChoice(listOf(false, true), state.tutorNextWeek, { if (it) "Следующая неделя" else "Эта неделя" }, viewModel::setTutorNextWeek)
    val monday = now.toLocalDate().with(DayOfWeek.MONDAY).plusWeeks(if (state.tutorNextWeek) 1 else 0)
    val days = studyDays(monday..monday.plusDays(5))
    val loads = state.tutorGroups.associateWith { dayLoads(lessons[it].orEmpty(), days) }
    days.forEachIndexed { index, date ->
        DayLoadCard(date, state.tutorGroups.map { it to loads.getValue(it)[index] })
    }

    SectionTitle("Общее окно")
    Text(
        "Пары, когда свободны все ваши группы, — со свободными аудиториями для встречи.",
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    FilledTonalButton(onClick = viewModel::findTutorWindow, enabled = !state.isBusy, modifier = Modifier.fillMaxWidth()) {
        Text("Найти общее окно")
    }
    TextButton(onClick = { viewModel.loadTutorGroups(fromSite = true) }, enabled = !state.isBusy) {
        Text("Обновить с сайта")
    }
}

@Composable
private fun GroupNowCard(group: String, current: GroupNow?, now: LocalDateTime) {
    ResultCard(MaterialTheme.shapes.large) {
        Text(group, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        if (current == null) {
            Text(
                "Пар больше нет на этой и следующей неделе",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            return@ResultCard
        }
        val first = current.lessons.first()
        Text(
            if (current.running) "Сейчас, до ${first.endTime}" else nextPairText(first.date, first.startTime, now.toLocalDate()),
            style = MaterialTheme.typography.labelLarge,
            color = if (current.running) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
        )
        current.lessons.forEach { lesson ->
            Text(lesson.discipline, modifier = Modifier.padding(top = 4.dp), style = MaterialTheme.typography.bodyLarge)
            val details = listOfNotNull(
                lesson.classroom?.takeIf { it.isNotBlank() },
                lesson.teachers.joinToString(", ").takeIf { it.isNotBlank() },
                lesson.type.takeIf { it.isNotBlank() },
            ).joinToString(" · ")
            if (details.isNotEmpty()) {
                Text(details, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

private fun nextPairText(date: LocalDate, start: String, today: LocalDate): String = when (date) {
    today -> "Следующая пара в $start"
    today.plusDays(1) -> "Завтра в $start"
    else -> "${date.format(shortDayFormatter)} в $start"
}

/** One day with every group in a row: their pairs, hours and windows side by side. */
@Composable
private fun DayLoadCard(date: LocalDate, rows: List<Pair<String, DayLoad>>) {
    ResultCard(MaterialTheme.shapes.large) {
        Text(
            date.format(dayFormatter).replaceFirstChar { it.titlecase(ru) },
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
        )
        rows.forEach { (group, load) ->
            Row(Modifier.fillMaxWidth().padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    group,
                    modifier = Modifier.weight(1f).padding(end = 8.dp),
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    dayLoadText(load),
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (load.pairs == 0) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                )
            }
        }
    }
}

internal fun dayLoadText(load: DayLoad): String {
    if (load.pairs == 0 || load.start == null || load.end == null) return "нет пар"
    val hours = "${load.pairs} ${pairsWord(load.pairs)} · ${load.start.format(timeFormatter)}–${load.end.format(timeFormatter)}"
    return if (load.windows == 0) hours else "$hours · ${load.windows} ${windowsWord(load.windows)}"
}

internal fun windowsWord(count: Int): String {
    val n100 = count % 100
    val n10 = count % 10
    return when {
        n100 in 11..14 -> "окон"
        n10 == 1 -> "окно"
        n10 in 2..4 -> "окна"
        else -> "окон"
    }
}
