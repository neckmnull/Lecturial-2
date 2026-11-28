package com.rassvet.lecturial.ui

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rassvet.lecturial.data.network.SiriusScheduleDataSource
import com.rassvet.lecturial.eventually
import com.rassvet.lecturial.onMain
import com.rassvet.lecturial.testApp
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith

/** Temporary: the real ViewModel and site, a teacher first and then a group; logs every lesson without a room. */
@RunWith(AndroidJUnit4::class)
class TeacherSwitchProbe {
    @Test
    fun roomsAfterSwitchingFromATeacher() {
        val app = testApp
        val previous = runBlocking { app.preferences.selectedGroup.first() }
        lateinit var model: ScheduleViewModel
        onMain {
            model = ScheduleViewModel(app.repository, app.preferences, app.studyPlanRepository, app.updateChecker, app.updatesDirectory)
        }
        fun settled(group: String) = model.state.value.let {
            it.selectedGroup == group && !it.isLoading && !it.isRefreshing && it.week != null
        }
        try {
            eventually("the start", 30_000) { !model.state.value.isStarting }
            report("start", model.state.value)
            val teacher = runBlocking { SiriusScheduleDataSource().fetchTeachers("Карагозян Лиана").first() }
            onMain { model.selectTeacher(teacher) }
            eventually("the teacher's week", 90_000) { settled(com.rassvet.lecturial.model.ScheduleTarget.teacherKey(teacher.id)) }
            report("teacher", model.state.value)
            onMain { model.selectGroup(GROUP) }
            eventually("the group's week", 90_000) { settled(GROUP) }
            report("group", model.state.value)
            Thread.sleep(5_000)
            report("group later", model.state.value)
        } finally {
            previous?.let { runBlocking { app.preferences.setSelectedGroup(it) } }
        }
    }

    private fun report(label: String, state: ScheduleUiState) {
        val events = state.scheduleWeeks.flatMap { it.days }.flatMap { it.events }
        Log.i(TAG, "$label ${state.selectedGroup}: weeks ${state.scheduleWeeks.map { it.weekStart }}, ${events.size} lessons, without room ${events.count { it.classroom.isNullOrBlank() }}")
        events.filter { it.classroom.isNullOrBlank() }.take(8).forEach { Log.i(TAG, "  no room: ${it.date} ${it.startTime} ${it.discipline} / ${it.type}") }
        val rows = buildScheduleRows(
            scheduleWeeks = state.scheduleWeeks,
            week = state.week,
            nextWeek = state.nextWeek,
            currentWeekStart = state.weekStart,
            errorMessage = state.errorMessage,
            lastUpdatedMillis = state.lastUpdatedMillis,
            group = state.scheduleLabel,
            selectedDate = state.selectedDate,
            now = state.now,
            aliases = state.lessonAliases,
            plans = emptyList(),
            teacherMode = state.isTeacherMode,
        ).filterIsInstance<ScheduleRow.Lesson>()
        Log.i(TAG, "$label rows: ${rows.size} lessons, without location ${rows.count { it.location.isNullOrBlank() }}, display showClassroom=${state.appDisplayOptions.showClassroom}")
    }

    private companion object {
        const val TAG = "RoomProbe"
        const val GROUP = "ИОП-ИТ-26/2"
    }
}
