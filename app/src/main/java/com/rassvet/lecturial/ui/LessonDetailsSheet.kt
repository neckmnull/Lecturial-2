package com.rassvet.lecturial.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.List
import androidx.compose.material.icons.outlined.AccountBox
import androidx.compose.material.icons.outlined.Create
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.Place
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.time.format.DateTimeFormatter
import java.util.Locale

private val dayFormatter = DateTimeFormatter.ofPattern("EEEE, d MMMM", Locale.forLanguageTag("ru"))

/**
 * Everything about a pair, opened by tapping it: when and where, how to get there with the navigator, who teaches,
 * the personal account's grade, topic and homework, notes on Сириус Wiki and the link of an online pair.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
internal fun LessonDetailsSheet(lesson: ScheduleRow.Lesson, onDismiss: () -> Unit) {
    val uriHandler = LocalUriHandler.current
    val campusRoute = LocalCampusRoute.current
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp)
                .padding(bottom = 24.dp)
                .navigationBarsPadding(),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            val chips = listOfNotNull(lesson.typeLabel.takeIf { it.isNotBlank() }, lesson.liveLabel)
            if (chips.isNotEmpty()) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    chips.forEach { LessonChip(it, MaterialTheme.colorScheme.secondaryContainer, MaterialTheme.colorScheme.onSecondaryContainer) }
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(lesson.discipline, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
                Text(
                    listOfNotNull(lesson.date?.format(dayFormatter)?.replaceFirstChar { it.uppercase() }, "${lesson.startTime}–${lesson.endTime}")
                        .joinToString(" · "),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            lesson.liveProgress?.let { progress ->
                LinearWavyProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
            }

            if (!lesson.location.isNullOrBlank()) {
                DetailRow(Icons.Outlined.Place, "Аудитория", lesson.location)
                if (campusRoute != null && lesson.route != null) {
                    Button(
                        onClick = { campusRoute(lesson.route); onDismiss() },
                        modifier = Modifier.fillMaxWidth().height(ButtonDefaults.MediumContainerHeight),
                        contentPadding = ButtonDefaults.contentPaddingFor(ButtonDefaults.MediumContainerHeight),
                    ) {
                        Icon(Icons.Outlined.Place, contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
                        Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                        Text("Как пройти", style = ButtonDefaults.textStyleFor(ButtonDefaults.MediumContainerHeight))
                    }
                }
            }
            lesson.onlineUrl?.let { url ->
                OutlinedButton(onClick = { runCatching { uriHandler.openUri(url) } }, modifier = Modifier.fillMaxWidth()) {
                    Text("Подключиться онлайн")
                }
            }
            if (!lesson.teachers.isNullOrBlank()) {
                DetailRow(
                    if (lesson.teachersIsGroup) Icons.Outlined.AccountBox else Icons.Outlined.Person,
                    if (lesson.teachersIsGroup) "Группа" else "Преподаватель",
                    lesson.teachers,
                )
            }
            if (!lesson.comment.isNullOrBlank()) DetailRow(Icons.Outlined.Info, "Комментарий", lesson.comment)

            lesson.lks?.let { mark ->
                val journal = listOfNotNull(mark.grade?.let { "Оценка $it" }, "Пропуск".takeIf { mark.absent == true })
                if (journal.isNotEmpty()) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        journal.forEach { LessonChip(it, MaterialTheme.colorScheme.primaryContainer, MaterialTheme.colorScheme.onPrimaryContainer) }
                    }
                }
                mark.topic?.let { DetailRow(Icons.AutoMirrored.Outlined.List, "Тема", it) }
                mark.homework?.let { DetailRow(Icons.Outlined.Create, "Домашнее задание", it) }
            }

            if (lesson.notes.isNotEmpty()) {
                Column {
                    Text("Конспекты на Сириус Wiki", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    lesson.notes.forEach { note ->
                        TextButton(onClick = { runCatching { uriHandler.openUri(note.url) } }) { Text(note.title) }
                    }
                }
            }
            val curatorEdit = LocalCuratorEdit.current
            if (curatorEdit != null && lesson.date != null) CuratorLessonActions(lesson, lesson.date, curatorEdit, onDone = onDismiss)
        }
    }
}

@Composable
private fun DetailRow(icon: ImageVector, label: String, value: String) {
    Row(verticalAlignment = Alignment.Top) {
        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(top = 2.dp).size(24.dp))
        Column(Modifier.padding(start = 16.dp)) {
            Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(value, style = MaterialTheme.typography.bodyLarge)
        }
    }
}
