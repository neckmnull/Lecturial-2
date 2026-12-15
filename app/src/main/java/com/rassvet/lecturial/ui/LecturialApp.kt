package com.rassvet.lecturial.ui

import androidx.compose.runtime.collectAsState
import com.rassvet.lecturial.LecturialApplication

import com.rassvet.lecturial.model.TeacherInfo
import com.rassvet.lecturial.model.LessonAlertPause
import androidx.compose.animation.core.spring
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Place
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.outlined.Place
import androidx.compose.material.icons.outlined.Star
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.rounded.DateRange
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.DateRange
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import android.provider.Settings
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.rassvet.lecturial.model.ExtracurricularChoice
import com.rassvet.lecturial.model.forLanguageTeacher
import com.rassvet.lecturial.model.AppTheme
import com.rassvet.lecturial.model.AppDisplayOptions
import com.rassvet.lecturial.model.AppUpdateState
import com.rassvet.lecturial.model.CustomAppTheme
import com.rassvet.lecturial.model.ThemePalette
import com.rassvet.lecturial.model.StudyPlan
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import androidx.compose.runtime.mutableIntStateOf

private val ru = Locale.forLanguageTag("ru")
private val fullWeekdayFormatter = DateTimeFormatter.ofPattern("EEEE", ru)
private val dayMonthFormatter = DateTimeFormatter.ofPattern("d MMMM", ru)
private val LessonTimeColumnWidth = 68.dp
private const val RestGapMinutes = 40
// Expressive spatial/effects springs; slightly more damped for full-screen slides.
internal fun <T> screenSlideSpec() = spring<T>(dampingRatio = 0.9f, stiffness = 380f)

internal fun <T> screenFadeSpec() = spring<T>(dampingRatio = 1f, stiffness = 1600f)

/** A lesson to open the schedule on, e.g. one tapped in the widget; [key] tells requests apart. */
data class OpenLessonRequest(val key: Long, val date: LocalDate, val eventId: String) {
    /** The schedule row of this lesson. */
    val rowKey: String get() = "lesson-$date-$eventId"
}

internal enum class SettingsDestination { LanguageTeacher, Appearance, Widget, Names, Extracurricular, Outlook, GoogleCalendar, Testing, About, Privacy, Terms, Guide, Curator }
internal enum class MainSection { Schedule, Study, Plans, Statistics, Navigator, Settings }
internal enum class AppearanceSection { Settings, BuiltInEditor, CustomEditor }

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun LecturialApp(
    state: ScheduleUiState,
    openPlanId: String? = null,
    openPlanRequestKey: Long = 0L,
    openUpdatesKey: Long = 0L,
    openStudyKey: Long = 0L,
    openOutlookKey: Long = 0L,
    onOpenPlanConsumed: (Long) -> Unit = {},
    openLesson: OpenLessonRequest? = null,
    onOpenLessonConsumed: (Long) -> Unit = {},
    onGroupSelected: (String) -> Unit,
    onDateSelected: (LocalDate) -> Unit,
    onMoveWeek: (Long) -> Unit,
    onToday: () -> Unit,
    onRefresh: () -> Unit,
    onRetry: () -> Unit,
    onLectureStripeColorSelected: (Int) -> Unit = {},
    onPracticeStripeColorSelected: (Int) -> Unit = {},
    onWidgetShowTimeChanged: (Boolean) -> Unit = {},
    onWidgetShowStripeChanged: (Boolean) -> Unit = {},
    onWidgetShowClassroomChanged: (Boolean) -> Unit = {},
    onWidgetShowEndTimeChanged: (Boolean) -> Unit = {},
    onWidgetWrapTitleChanged: (Boolean) -> Unit = {},
    onWidgetOuterPaddingChanged: (Int) -> Unit = {},
    onWidgetHorizontalPaddingChanged: (Int) -> Unit = {},
    onWidgetVerticalPaddingChanged: (Int) -> Unit = {},
    onWidgetItemSpacingChanged: (Int) -> Unit = {},
    onWidgetTitleTextSizeChanged: (Int) -> Unit = {},
    onWidgetSecondaryTextSizeChanged: (Int) -> Unit = {},
    onWidgetFontStyleChanged: (String) -> Unit = {},
    onWidgetLetterSpacingChanged: (Int) -> Unit = {},
    onWidgetTitleMaxLinesChanged: (Int) -> Unit = {},
    onWidgetMatchAppChanged: (Boolean) -> Unit = {},
    onWidgetBackgroundOpacityChanged: (Int) -> Unit = {},
    onLessonAliasChanged: (String, String) -> Unit = { _, _ -> },
    onLanguageTeacherSelected: (String?) -> Unit = {},
    onGroupSearchQueryChanged: (String) -> Unit = {},
    onGroupsRetry: () -> Unit = {},
    onAppThemeSelected: (AppTheme) -> Unit = {},
    onDarkThemeChanged: (Boolean) -> Unit = {},
    onBuiltInThemeSaved: (AppTheme, ThemePalette) -> Unit = { _, _ -> },
    onBuiltInThemeReset: (AppTheme) -> Unit = {},
    onCustomThemeSelected: (String) -> Unit = {},
    onCustomThemeSaved: (CustomAppTheme) -> Unit = {},
    onCustomThemeDeleted: (String) -> Unit = {},
    onAppDisplayOptionsChanged: (AppDisplayOptions) -> Unit = {},
    onAppDisplayOptionsReset: () -> Unit = {},
    onStudyPlanSaved: (StudyPlan) -> Unit = {},
    onStudyPlanCompletedChanged: (String, Boolean) -> Unit = { _, _ -> },
    onStudyPlanDeleted: (String) -> Unit = {},
    onDeadlineReminderDaysChanged: (Set<Int>) -> Unit = {},
    onLessonAlertsPause: (LessonAlertPause?) -> Unit = {},
    onScheduleWeeksBackChanged: (Int) -> Unit = {},
    onScheduleWeeksForwardChanged: (Int) -> Unit = {},
    onExtracurricularChoiceChanged: (ExtracurricularChoice) -> Unit = {},
    onCheckForUpdates: () -> Unit = {},
    onDownloadUpdate: () -> Unit = {},
    onInstallUpdate: (AppUpdateState.ReadyToInstall) -> Unit = {},
    onTeacherSelected: (TeacherInfo) -> Unit = {},
    onSearchModeChanged: (ScheduleSearchMode) -> Unit = {},
    tutorActions: TutorActions = TutorActions(),
) {
    var returnToGroups by rememberSaveable { mutableStateOf(false) }
    val context = LocalContext.current
    val contributions = (context.applicationContext as LecturialApplication).radioContributions
    val crowdEnabled by contributions.enabled.collectAsState()
    // Decided once the saved group is known: a fresh install walks through the setup, while
    // anyone who already picked a group before the setup existed goes straight in.
    fun needsSetup() = !FirstRun.isDone(context) && state.selectedGroup == null
    var firstRun by rememberSaveable { mutableStateOf(if (state.isStarting) null else needsSetup()) }
    LaunchedEffect(state.isStarting) {
        if (!state.isStarting && firstRun == null) firstRun = needsSetup()
    }
    LaunchedEffect(firstRun) {
        if (firstRun == false) {
            FirstRun.markDone(context)
            // Not right after setting up: the micro-guide's first tip comes the day after.
            MicroGuide.start(context, LocalDate.now(com.rassvet.lecturial.model.UniversityZone))
        }
    }
    var termsAccepted by rememberSaveable { mutableStateOf(Terms.accepted(context)) }
    var seenReplays by rememberSaveable { mutableIntStateOf(FirstRun.replays) }
    LaunchedEffect(FirstRun.replays) {
        if (FirstRun.replays != seenReplays) {
            seenReplays = FirstRun.replays
            firstRun = true
        }
    }
    val stage = when {
        state.isStarting || firstRun == null -> 0
        firstRun == true -> 1
        state.selectedGroup == null || returnToGroups -> 2
        state.choosingLanguageTeacher -> 3
        else -> 4
    }
    MaterialYouBackground(
        modifier = Modifier.fillMaxSize(),
        options = state.appDisplayOptions,
    ) {
        // A required update closes the app off until it is installed; Back still leaves the app.
        state.requiredUpdateVersion?.let { version ->
            RequiredUpdateScreen(
                version = version,
                updateState = state.appUpdateState,
                onCheck = onCheckForUpdates,
                onDownload = onDownloadUpdate,
                onInstall = onInstallUpdate,
            )
            return@MaterialYouBackground
        }
        // Set up before the agreement existed (or before its current version): accept it once to go on.
        if (firstRun == false && !termsAccepted) {
            TermsGate(context, onAccepted = { termsAccepted = true })
            return@MaterialYouBackground
        }
        AnimatedContent(
            modifier = Modifier.fillMaxSize().clipToBounds(),
            targetState = stage,
            transitionSpec = {
                val direction = if (targetState >= initialState) 1 else -1
                (slideInHorizontally(screenSlideSpec()) { direction * it / 5 } + fadeIn(screenFadeSpec())) togetherWith
                    (slideOutHorizontally(screenSlideSpec()) { -direction * it / 8 } + fadeOut(screenFadeSpec()))
            },
            label = "app-state",
        ) { screen ->
            when (screen) {
                0 -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { LoadingIndicator() }
                1 -> FirstRunSetup(
                    state = state,
                    onGroupSearchQueryChanged = onGroupSearchQueryChanged,
                    onGroupsRetry = onGroupsRetry,
                    onGroupSelected = onGroupSelected,
                    onTeacherSelected = onTeacherSelected,
                    onSearchModeChanged = onSearchModeChanged,
                    tutorActions = tutorActions,
                    onLanguageTeacherSelected = onLanguageTeacherSelected,
                    onRetry = onRetry,
                    onAppThemeSelected = onAppThemeSelected,
                    onDarkThemeChanged = onDarkThemeChanged,
                    onAppDisplayOptionsChanged = onAppDisplayOptionsChanged,
                    onFinished = { firstRun = false },
                )
                2 -> GroupSelectionScreen(
                    state = state,
                    onSearchQueryChanged = onGroupSearchQueryChanged,
                    onRetry = onGroupsRetry,
                    onGroupSelected = { group ->
                        returnToGroups = false
                        onGroupSelected(group)
                    },
                    onTeacherSelected = { teacher ->
                        returnToGroups = false
                        onTeacherSelected(teacher)
                    },
                    onSearchModeChanged = onSearchModeChanged,
                    tutorActions = tutorActions.copy(
                        setGroups = { groups ->
                            returnToGroups = false
                            tutorActions.setGroups(groups)
                        },
                    ),
                )
                3 -> LanguageTeacherSelectionScreen(
                    state = state,
                    onSelected = onLanguageTeacherSelected,
                    onRetry = onRetry,
                    onBack = { returnToGroups = true },
                )
                else -> {
                    // Filtered once per schedule change: settings sliders and the minute tick
                    // copy the state without touching the weeks, so these keys stay the same.
                    val teacher = state.languageTeacher
                    val week = remember(state.week, teacher) { state.week?.forLanguageTeacher(teacher) }
                    val nextWeek = remember(state.nextWeek, teacher) { state.nextWeek?.forLanguageTeacher(teacher) }
                    val scheduleWeeks = remember(state.scheduleWeeks, teacher) {
                        state.scheduleWeeks.map { it.forLanguageTeacher(teacher) }
                    }
                    val events = remember(state.events, teacher) {
                        state.events.filter { com.rassvet.lecturial.model.matchesLanguageTeacher(it.discipline, it.teachers, teacher) }
                    }
                    ScheduleScreen(
                        state.copy(week = week, nextWeek = nextWeek, scheduleWeeks = scheduleWeeks, events = events),
                        openPlanId,
                        openPlanRequestKey,
                        onOpenPlanConsumed,
                        onGroupSelected,
                        onGroupSearchQueryChanged,
                        onGroupsRetry,
                        onDateSelected,
                        onMoveWeek,
                        onToday,
                        onRefresh,
                        onRetry,
                        onLectureStripeColorSelected,
                        onPracticeStripeColorSelected,
                        onWidgetShowTimeChanged,
                        onWidgetShowStripeChanged,
                        onWidgetShowClassroomChanged,
                        onWidgetShowEndTimeChanged,
                        onWidgetWrapTitleChanged,
                        onWidgetOuterPaddingChanged,
                        onWidgetHorizontalPaddingChanged,
                        onWidgetVerticalPaddingChanged,
                        onWidgetItemSpacingChanged,
                        onWidgetTitleTextSizeChanged,
                        onWidgetSecondaryTextSizeChanged,
                        onWidgetFontStyleChanged,
                        onWidgetLetterSpacingChanged,
                        onWidgetTitleMaxLinesChanged,
                        onWidgetMatchAppChanged,
                        onWidgetBackgroundOpacityChanged,
                        onLessonAliasChanged,
                        onLanguageTeacherSelected,
                        onAppThemeSelected,
                        onDarkThemeChanged,
                        onBuiltInThemeSaved,
                        onBuiltInThemeReset,
                        onCustomThemeSelected,
                        onCustomThemeSaved,
                        onCustomThemeDeleted,
                        onAppDisplayOptionsChanged,
                        onAppDisplayOptionsReset,
                        onStudyPlanSaved,
                        onStudyPlanCompletedChanged,
                        onStudyPlanDeleted,
                        onDeadlineReminderDaysChanged,
                        onLessonAlertsPause,
                        onScheduleWeeksBackChanged,
                        onScheduleWeeksForwardChanged,
                        onExtracurricularChoiceChanged,
                        onCheckForUpdates,
                        onDownloadUpdate,
                        onInstallUpdate,
                        onTeacherSelected = onTeacherSelected,
                        onSearchModeChanged = onSearchModeChanged,
                        tutorActions = tutorActions,
                        openUpdatesKey = openUpdatesKey,
                        openStudyKey = openStudyKey,
                        openOutlookKey = openOutlookKey,
                        openLesson = openLesson,
                        onOpenLessonConsumed = onOpenLessonConsumed,
                        crowdAvailable = contributions.available,
                        crowdEnabled = crowdEnabled,
                        onCrowdEnabledChanged = { contributions.setEnabled(it) },
                    )
                }
            }
        }
    }
}

/**
 * The main destinations: an M3 navigation bar at the bottom of a phone, a navigation rail
 * at the side when [rail] (tablets, landscape). At most five, as Material asks: study
 * (students) and statistics (staff) never show together.
 */
@Composable
internal fun LecturialBottomBar(
    selectedSection: MainSection,
    onHome: () -> Unit,
    onPlans: () -> Unit,
    onStatistics: () -> Unit,
    onSettings: () -> Unit,
    showStatistics: Boolean,
    onStudy: () -> Unit = {},
    showStudy: Boolean = false,
    onNavigator: () -> Unit = {},
    showNavigator: Boolean = false,
    rail: Boolean = false,
) {
    val destinations = listOfNotNull(
        NavDestination(MainSection.Schedule, "Расписание", Icons.Filled.DateRange, Icons.Outlined.DateRange, onHome),
        NavDestination(MainSection.Study, "Учёба", Icons.Filled.Star, Icons.Outlined.Star, onStudy).takeIf { showStudy },
        NavDestination(MainSection.Plans, "Планы", Icons.Filled.CheckCircle, Icons.Outlined.CheckCircle, onPlans),
        NavDestination(MainSection.Statistics, "Статистика", StatisticsIconFilled, StatisticsIconOutlined, onStatistics)
            .takeIf { showStatistics },
        NavDestination(MainSection.Navigator, "Навигатор", Icons.Filled.Place, Icons.Outlined.Place, onNavigator)
            .takeIf { showNavigator },
        NavDestination(MainSection.Settings, "Настройки", Icons.Filled.Settings, Icons.Outlined.Settings, onSettings),
    )
    if (rail) {
        NavigationRail(
            modifier = Modifier.fillMaxHeight().testTag("bottom-navigation"),
            containerColor = MaterialTheme.colorScheme.surfaceContainer,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ) {
            Spacer(Modifier.weight(1f))
            destinations.forEach { item ->
                val selected = selectedSection == item.section
                NavigationRailItem(
                    selected = selected,
                    onClick = item.onClick,
                    icon = { Icon(if (selected) item.selectedIcon else item.icon, contentDescription = null) },
                    label = { Text(item.label) },
                )
            }
            Spacer(Modifier.weight(1f))
        }
    } else {
        NavigationBar(
            modifier = Modifier
                .fillMaxWidth()
                .testTag("bottom-navigation"),
            containerColor = MaterialTheme.colorScheme.surfaceContainer,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ) {
            destinations.forEach { item ->
                val selected = selectedSection == item.section
                NavigationBarItem(
                    selected = selected,
                    onClick = item.onClick,
                    icon = { Icon(if (selected) item.selectedIcon else item.icon, contentDescription = null) },
                    label = { Text(item.label) },
                )
            }
        }
    }
}

private class NavDestination(
    val section: MainSection,
    val label: String,
    val selectedIcon: ImageVector,
    val icon: ImageVector,
    val onClick: () -> Unit,
)
