package com.rassvet.lecturial.ui

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AccountBox
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DateRange
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.Place
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import java.time.LocalDate

/** One thing worth knowing about the app, for the guide and the daily micro-guide. */
internal data class GuideTip(val id: String, val icon: ImageVector, val title: String, val text: String)

/** What a newcomer should know, in the order to learn it; teachers and tutors get their own tools instead of the student's. */
internal fun guideTips(teacher: Boolean, tutor: Boolean, navigator: Boolean): List<GuideTip> = buildList {
    add(GuideTip("pair", Icons.Rounded.Info, "Всё о паре",
        "Нажатие на пару открывает её карточку: время, аудитория, преподаватель, комментарий, оценка и ДЗ из личного кабинета, конспекты и ссылка на онлайн-пару."))
    if (navigator) {
        add(GuideTip("route", Icons.Rounded.Place, "Как пройти",
            "В карточке пары кнопка «Как пройти» открывает вкладку «Навигатор» с маршрутом до аудитории. Во вкладке можно и просто смотреть карту здания и искать любое помещение."))
    }
    add(GuideTip("refresh", Icons.Rounded.Refresh, "Свежее расписание",
        "Потянуть список вниз — загрузить расписание с сайта заново. Без интернета видно сохранённое, а сверху написано, когда оно обновлялось."))
    if (tutor) {
        add(GuideTip("tutor-groups", Icons.Rounded.AccountBox, "Свои группы",
            "Над расписанием — ряд групп: нажатие открывает группу, а в виде «Лентой» между группами листается свайпом влево и вправо."))
        add(GuideTip("tutor-stats", Icons.Rounded.Star, "Вкладка «Группы»",
            "В статистике: где сейчас каждая группа, нагрузка по дням и общее окно, когда свободны все."))
        add(GuideTip("tutor-changes", Icons.Rounded.Notifications, "Изменения в расписании",
            "Приходит уведомление, когда у группы появляется, отменяется или переносится пара или меняется аудитория."))
    } else if (teacher) {
        add(GuideTip("stats", Icons.Rounded.Star, "Статистика",
            "Нагрузка преподавателей и групп, общее время для встречи и свободные аудитории на нужную пару."))
    } else {
        add(GuideTip("study", Icons.Rounded.Star, "Учёба",
            "После входа в личный кабинет здесь оценки, посещаемость, сессия и новости, а о новых оценках приходит уведомление."))
        add(GuideTip("plans", Icons.Rounded.CheckCircle, "Планы и план дня",
            "Задачи и дедлайны с напоминаниями. План дня сам раскладывает ДЗ к практикам и дела по окнам между парами."))
        add(GuideTip("language", Icons.Rounded.Person, "Свой преподаватель языка",
            "Настройки → Расписание: пары иностранного языка можно показывать только у своего преподавателя."))
    }
    add(GuideTip("alerts", Icons.Rounded.Notifications, "Напоминания",
        "Перед парой приходит напоминание, а во время пары в шторке видно, сколько осталось. Время напоминаний — в настройках уведомлений."))
    add(GuideTip("widget", Icons.Rounded.Home, "Виджет «Сегодня»",
        "На рабочем столе: пары на сегодня и ближайший план. Нажатие на пару открывает её в приложении."))
    add(GuideTip("layout", Icons.Rounded.DateRange, "Лентой или по дням",
        "Настройки → Оформление: расписание одной лентой или по дням со свайпом, тема, цвета и фон."))
    add(GuideTip("calendars", Icons.Rounded.Settings, "Календари",
        "Настройки → Google Календарь или Outlook: пары и планы появятся в выбранном календаре."))
}

/**
 * Which tip the micro-guide shows today: none on the day the app was set up, then one a day in order, until all are seen
 * or the guide is switched off. [dismissedOn] is the day the last tip was put away.
 */
internal fun microTipIndex(start: LocalDate?, today: LocalDate, dismissedOn: LocalDate?, seen: Int, total: Int, stopped: Boolean): Int? = when {
    stopped || start == null || seen >= total -> null
    !today.isAfter(start) -> null
    dismissedOn == today -> null
    else -> seen
}

/** The micro-guide's progress, kept on the phone. */
internal object MicroGuide {
    private const val PREFERENCES = "micro_guide"
    private const val START = "start"
    private const val SEEN = "seen"
    private const val DISMISSED = "dismissed"
    private const val STOPPED = "stopped"

    private fun prefs(context: Context) = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)

    /** Remembers the day the app was set up, once: the first tip comes the day after. */
    fun start(context: Context, today: LocalDate) {
        val prefs = prefs(context)
        if (!prefs.contains(START)) prefs.edit { putString(START, today.toString()) }
    }

    fun tipIndex(context: Context, today: LocalDate, total: Int): Int? {
        val prefs = prefs(context)
        return microTipIndex(
            start = prefs.getString(START, null)?.let(LocalDate::parse),
            today = today,
            dismissedOn = prefs.getString(DISMISSED, null)?.let(LocalDate::parse),
            seen = prefs.getInt(SEEN, 0),
            total = total,
            stopped = prefs.getBoolean(STOPPED, false),
        )
    }

    /** «Понятно»: the next tip comes tomorrow. */
    fun gotIt(context: Context, today: LocalDate) {
        val prefs = prefs(context)
        prefs.edit { putInt(SEEN, prefs.getInt(SEEN, 0) + 1); putString(DISMISSED, today.toString()) }
    }

    fun stop(context: Context) = prefs(context).edit { putBoolean(STOPPED, true) }
}

/** Today's tip over the schedule: put away for the day, open the whole guide, or switched off. */
@Composable
internal fun MicroGuideCard(tip: GuideTip, number: Int, total: Int, onGotIt: () -> Unit, onOpenGuide: () -> Unit, onStop: () -> Unit) {
    Surface(
        shape = MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Column(Modifier.padding(start = 16.dp, top = 12.dp, end = 4.dp, bottom = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(tip.icon, contentDescription = null, modifier = Modifier.size(20.dp))
                Text(
                    "Совет $number из $total · ${tip.title}",
                    modifier = Modifier.weight(1f).padding(start = 8.dp),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                IconButton(onClick = onStop) { Icon(Icons.Rounded.Close, contentDescription = "Больше не показывать советы") }
            }
            Text(tip.text, modifier = Modifier.padding(end = 12.dp), style = MaterialTheme.typography.bodyMedium)
            Row(Modifier.fillMaxWidth().padding(top = 4.dp, end = 8.dp), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = onOpenGuide) { Text("Вся инструкция") }
                FilledTonalButton(onClick = onGotIt) { Text("Понятно") }
            }
        }
    }
}

/** Settings → «Как пользоваться»: every tip for the user's role at once. */
@Composable
internal fun GuideScreen(tips: List<GuideTip>, modifier: Modifier = Modifier, onBack: () -> Unit) {
    SettingsPage(title = "Как пользоваться", onBack = onBack, modifier = modifier) {
        Text(
            "Главное о Lecturial 2 — коротко. Подробное руководство лежит в docs/USER_GUIDE.md на GitHub.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        tips.forEachIndexed { index, tip ->
            Surface(
                shape = MaterialTheme.shapes.extraLarge,
                color = MaterialTheme.colorScheme.surfaceContainer,
                modifier = Modifier.fillMaxWidth().revealOnAppear(index),
            ) {
                Row(Modifier.padding(16.dp), horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.Top) {
                    Surface(
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.size(44.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) { Icon(tip.icon, contentDescription = null) }
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(tip.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        Text(tip.text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}
